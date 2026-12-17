using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Enumeration;
using Windows.Networking.Sockets;

namespace TowerShareWindows
{
    public class BluetoothDeviceInfo
    {
        public string Id { get; set; } = string.Empty;
        public string Name { get; set; } = string.Empty;

        public override string ToString() => Name;
    }

    public enum ConnectionState
    {
        Disconnected,
        Connecting,
        Connected
    }

    public class BluetoothClient : IDisposable
    {
        private StreamSocket? _socket;
        private Stream? _readStream;
        private Stream? _writeStream;
        private CancellationTokenSource? _connectionCts;
        private readonly SemaphoreSlim _sendLock = new(1, 1);
        private bool _isDisposed;

        public ConnectionState State { get; private set; } = ConnectionState.Disconnected;
        public string? ConnectedDeviceName { get; private set; }

        public event Action<ConnectionState, string?>? StateChanged;
        public event Action<string>? MessageReceived;
        public event Action<string>? LogMessage;

        public static async Task<List<BluetoothDeviceInfo>> GetPairedDevicesAsync()
        {
            var list = new List<BluetoothDeviceInfo>();
            string selector = BluetoothDevice.GetDeviceSelectorFromPairingState(true);
            var devices = await DeviceInformation.FindAllAsync(selector);

            foreach (var dev in devices)
            {
                if (!string.IsNullOrWhiteSpace(dev.Name))
                {
                    list.Add(new BluetoothDeviceInfo
                    {
                        Id = dev.Id,
                        Name = dev.Name
                    });
                }
            }

            // Ordenar poniendo primero posibles teléfonos antes que audífonos comunes
            return list
                .OrderBy(d => IsLikelyAudioDevice(d.Name) ? 1 : 0)
                .ThenBy(d => d.Name, StringComparer.OrdinalIgnoreCase)
                .ToList();
        }

        private static bool IsLikelyAudioDevice(string name)
        {
            string lower = name.ToLowerInvariant();
            return lower.Contains("buds") ||
                   lower.Contains("airdots") ||
                   lower.Contains("earbuds") ||
                   lower.Contains("tws") ||
                   lower.Contains("headset") ||
                   lower.Contains("shb") ||
                   lower.Contains("speaker") ||
                   lower.Contains("wireless ebs");
        }

        /// <summary>
        /// Busca automáticamente entre los dispositivos emparejados cuál tiene activo TowerShare RFCOMM.
        /// Ideal al llevar el ejecutable portable a una computadora nueva.
        /// </summary>
        public static async Task<BluetoothDeviceInfo?> FindCompatibleDeviceAsync(
            IEnumerable<BluetoothDeviceInfo> candidates,
            CancellationToken ct = default)
        {
            var serviceId = RfcommServiceId.FromUuid(Protocol.ServiceUuid);

            foreach (var candidate in candidates)
            {
                ct.ThrowIfCancellationRequested();
                try
                {
                    using var dev = await BluetoothDevice.FromIdAsync(candidate.Id).AsTask(ct);
                    if (dev == null) continue;

                    using var probeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    probeCts.CancelAfter(TimeSpan.FromSeconds(4));

                    var res = await dev.GetRfcommServicesForIdAsync(serviceId, BluetoothCacheMode.Uncached)
                        .AsTask(probeCts.Token);
                    if (res.Services.Count > 0)
                    {
                        return candidate;
                    }
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    // Timeout individual de este dispositivo, seguir con el siguiente
                }
                catch
                {
                }
            }

            return null;
        }

        public async Task ConnectAsync(string deviceId, string deviceName)
        {
            Disconnect();

            SetState(ConnectionState.Connecting, deviceName);
            Log($"Conectando a {deviceName}...");

            var cts = new CancellationTokenSource();
            _connectionCts = cts;
            var ct = cts.Token;

            try
            {
                using var bluetoothDevice = await BluetoothDevice.FromIdAsync(deviceId).AsTask(ct);
                if (bluetoothDevice == null)
                {
                    throw new InvalidOperationException($"No se pudo acceder a '{deviceName}'.");
                }

                var serviceId = RfcommServiceId.FromUuid(Protocol.ServiceUuid);

                var rfcommResult = await bluetoothDevice.GetRfcommServicesForIdAsync(serviceId, BluetoothCacheMode.Uncached).AsTask(ct);
                if (rfcommResult.Services.Count == 0)
                {
                    rfcommResult = await bluetoothDevice.GetRfcommServicesForIdAsync(serviceId, BluetoothCacheMode.Cached).AsTask(ct);
                }

                if (rfcommResult.Services.Count == 0)
                {
                    throw new InvalidOperationException(
                        "No se encontró el servicio BT Windows en el celular.");
                }

                var service = rfcommResult.Services[0];
                var socket = new StreamSocket();
                _socket = socket;

                await socket.ConnectAsync(service.ConnectionHostName, service.ConnectionServiceName).AsTask(ct);

                _readStream = socket.InputStream.AsStreamForRead();
                _writeStream = socket.OutputStream.AsStreamForWrite();

                SetState(ConnectionState.Connected, deviceName);
                Log($"Conectado por Bluetooth con {deviceName}.");

                _ = Task.Run(() => ReadLoopAsync(ct), ct);
            }
            catch (Exception ex)
            {
                Log($"Error Bluetooth: {ex.Message}");
                Disconnect();
                throw;
            }
        }

        private async Task ReadLoopAsync(CancellationToken ct)
        {
            try
            {
                while (!ct.IsCancellationRequested && _readStream != null)
                {
                    string? message = await Protocol.ReadMessageAsync(_readStream, ct);
                    if (message == null)
                    {
                        Log("El teléfono cerró la conexión.");
                        break;
                    }

                    Log($"[BT <- Celular] ({message.Length} chars)");
                    MessageReceived?.Invoke(message);
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                Log($"Enlace Bluetooth perdido: {ex.Message}");
            }
            finally
            {
                if (!ct.IsCancellationRequested)
                {
                    Disconnect();
                }
            }
        }

        public async Task<bool> SendTextAsync(string text)
        {
            if (State != ConnectionState.Connected || _writeStream == null)
                return false;

            await _sendLock.WaitAsync();
            try
            {
                var stream = _writeStream;
                if (State != ConnectionState.Connected || stream == null)
                    return false;

                using var timeoutCts = new CancellationTokenSource(TimeSpan.FromSeconds(8));
                await Protocol.SendMessageAsync(stream, text, timeoutCts.Token);
                Log($"[BT -> Celular] ({text.Length} chars)");
                return true;
            }
            catch (Exception ex)
            {
                Log($"Error enviando por Bluetooth: {ex.Message}");
                Disconnect();
                return false;
            }
            finally
            {
                _sendLock.Release();
            }
        }

        public void Disconnect()
        {
            var cts = Interlocked.Exchange(ref _connectionCts, null);
            try { cts?.Cancel(); } catch { }
            try { cts?.Dispose(); } catch { }

            try { _readStream?.Dispose(); } catch { }
            try { _writeStream?.Dispose(); } catch { }
            try { _socket?.Dispose(); } catch { }

            _readStream = null;
            _writeStream = null;
            _socket = null;

            if (State != ConnectionState.Disconnected || ConnectedDeviceName != null)
            {
                SetState(ConnectionState.Disconnected, null);
            }
        }

        private void SetState(ConnectionState state, string? deviceName)
        {
            State = state;
            ConnectedDeviceName = deviceName;
            StateChanged?.Invoke(state, deviceName);
        }

        private void Log(string message)
        {
            LogMessage?.Invoke($"[{DateTime.Now:HH:mm:ss}] {message}");
        }

        public void Dispose()
        {
            if (!_isDisposed)
            {
                Disconnect();
                _sendLock.Dispose();
                _isDisposed = true;
            }
            GC.SuppressFinalize(this);
        }
    }
}
