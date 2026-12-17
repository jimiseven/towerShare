using System;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace TowerShareWindows
{
    public class ClipboardMonitor : NativeWindow, IDisposable
    {
        private const int WM_CLIPBOARDUPDATE = 0x031D;
        private const int EchoGuardMs = 1500;

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool AddClipboardFormatListener(IntPtr hwnd);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);

        public event Action<string>? ClipboardChanged;

        private string? _lastReceivedText;
        private long _lastReceivedTickMs;
        private string? _lastSentText;
        private long _lastSentTickMs;
        private bool _isWritingRemote;
        private bool _isDisposed;

        public ClipboardMonitor()
        {
            CreateHandle(new CreateParams());
            AddClipboardFormatListener(Handle);
        }

        protected override void WndProc(ref Message m)
        {
            if (m.Msg == WM_CLIPBOARDUPDATE)
            {
                _ = HandleClipboardUpdatedAsync();
            }
            base.WndProc(ref m);
        }

        private async Task<string?> TryReadClipboardTextAsync()
        {
            for (int i = 0; i < 6; i++)
            {
                if (_isDisposed) return null;
                try
                {
                    if (Clipboard.ContainsText())
                    {
                        return Clipboard.GetText();
                    }
                    return null;
                }
                catch (ExternalException)
                {
                    // Portapapeles temporalmente bloqueado por otra app: espera sin bloquear el hilo UI
                    await Task.Delay(12);
                }
                catch
                {
                    return null;
                }
            }
            return null;
        }

        private async Task HandleClipboardUpdatedAsync()
        {
            if (_isWritingRemote || _isDisposed)
                return;

            string? currentText = await TryReadClipboardTextAsync();
            if (string.IsNullOrEmpty(currentText) || _isWritingRemote)
                return;

            long now = Environment.TickCount64;

            // Anti-eco con expiración breve (1.5s) para permitir reenvíos intencionales posteriores
            if (currentText == _lastReceivedText && (now - _lastReceivedTickMs) < EchoGuardMs)
            {
                return;
            }

            if (currentText == _lastSentText && (now - _lastSentTickMs) < EchoGuardMs)
            {
                return;
            }

            _lastSentText = currentText;
            _lastSentTickMs = now;
            ClipboardChanged?.Invoke(currentText);
        }

        /// <summary>
        /// Lee el portapapeles actual bajo demanda (atajo global / botón Enviar Ahora)
        /// sin filtrar repeticiones recientes.
        /// </summary>
        public async Task<string?> ForceReadClipboardAsync()
        {
            string? currentText = await TryReadClipboardTextAsync();
            if (string.IsNullOrWhiteSpace(currentText))
                return null;

            _lastSentText = currentText;
            _lastSentTickMs = Environment.TickCount64;
            return currentText;
        }

        /// <summary>
        /// Escribe texto recibido desde Android evitando bucle eco.
        /// </summary>
        public async void SetClipboardTextFromRemote(string text)
        {
            if (string.IsNullOrEmpty(text) || _isDisposed)
                return;

            _lastReceivedText = text;
            _lastReceivedTickMs = Environment.TickCount64;
            _isWritingRemote = true;

            try
            {
                for (int i = 0; i < 6; i++)
                {
                    if (_isDisposed) break;
                    try
                    {
                        Clipboard.SetDataObject(text, true);
                        break;
                    }
                    catch (ExternalException)
                    {
                        await Task.Delay(15);
                    }
                }
            }
            finally
            {
                _lastReceivedTickMs = Environment.TickCount64;
                _isWritingRemote = false;
            }
        }

        public void Dispose()
        {
            if (!_isDisposed)
            {
                RemoveClipboardFormatListener(Handle);
                DestroyHandle();
                _isDisposed = true;
            }
            GC.SuppressFinalize(this);
        }
    }
}
