using System;
using System.Collections.Generic;
using System.Drawing;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Win32;

namespace TowerShareWindows
{
    public partial class MainForm : Form
    {
        private const string RunRegistryKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
        private const string AppRegistryName = "TowerShare";

        private readonly BluetoothClient _btClient = new();
        private readonly FirebaseCloudClient _cloudClient = new();
        private readonly System.Windows.Forms.Timer _reconnectTimer = new();
        private readonly bool _startMinimized;

        private PortableSettingsData _settings = new();
        private ClipboardMonitor? _clipboardMonitor;
        private GlobalHotkeyListener? _hotkeyListener;
        private bool _isExiting;
        private bool _isLoadingSettings;
        private bool _logExpanded;
        private int _reconnectIntervalMs = 1500;
        private List<BluetoothDeviceInfo> _pairedDevices = new();

        public MainForm(bool startMinimized = false)
        {
            InitializeComponent();
            _startMinimized = startMinimized;

            try
            {
                Icon appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;
                notifyIcon.Icon = appIcon;
                Icon = appIcon;
            }
            catch
            {
                notifyIcon.Icon = SystemIcons.Application;
                Icon = SystemIcons.Application;
            }

            _reconnectTimer.Interval = _reconnectIntervalMs;
            _reconnectTimer.Tick += ReconnectTimer_Tick;

            if (_startMinimized)
            {
                WindowState = FormWindowState.Minimized;
                ShowInTaskbar = false;
            }
        }

        protected override void WndProc(ref Message m)
        {
            if (Program.ShowUiMessage != 0 && m.Msg == Program.ShowUiMessage)
            {
                RestoreWindow();
            }
            base.WndProc(ref m);
        }

        private async void MainForm_Load(object sender, EventArgs e)
        {
            LoadAllSettings();

            _hotkeyListener = new GlobalHotkeyListener();
            _hotkeyListener.HotkeyPressed += ToggleWindowVisibility;
            _hotkeyListener.ForceSendPressed += ForceSendCurrentClipboard;

            _clipboardMonitor = new ClipboardMonitor();
            _clipboardMonitor.ClipboardChanged += OnLocalClipboardChanged;

            _btClient.StateChanged += (state, detail) => OnTransportStateChanged("bluetooth", state, detail);
            _btClient.MessageReceived += OnRemoteMessageReceived;
            _btClient.LogMessage += AppendLog;

            _cloudClient.StateChanged += (state, detail) => OnTransportStateChanged("cloud", state, detail);
            _cloudClient.MessageReceived += OnRemoteMessageReceived;
            _cloudClient.SessionUpdated += OnCloudSessionUpdated;
            _cloudClient.LogMessage += AppendLog;

            SystemEvents.PowerModeChanged += OnSystemPowerModeChanged;
            SystemEvents.SessionSwitch += OnSystemSessionSwitch;

            if (_startMinimized)
            {
                BeginInvoke(new Action(() =>
                {
                    Hide();
                    ShowInTaskbar = false;
                    notifyIcon.Visible = !chkStealthMode.Checked;
                }));
            }
            else
            {
                notifyIcon.Visible = true;
            }

            ApplyActiveModeLayout();

            if (_settings.Mode == "cloud")
            {
                await TryAutoConnectCloudAsync();
            }
            else
            {
                await LoadPairedDevicesAsync();
                if (!string.IsNullOrEmpty(_settings.LastDeviceId))
                {
                    _ = ConnectBluetoothDeviceAsync(_settings.LastDeviceId, _settings.LastDeviceName ?? "Android");
                }
            }
        }

        private void LoadAllSettings()
        {
            _isLoadingSettings = true;
            try
            {
                _settings = PortableSettings.Load();
                chkAutoReconnect.Checked = _settings.AutoReconnect;
                chkStartMinimized.Checked = _settings.StartMinimized;
                chkStealthMode.Checked = _settings.StealthMode;

                txtSupabaseUrl.Text = _settings.FirebaseDbUrl;
                txtSupabaseKey.Text = _settings.FirebaseApiKey;
                txtCloudUser.Text = _settings.CloudUsername;

                if (string.IsNullOrEmpty(_settings.FirebaseDbUrl) || string.IsNullOrEmpty(_settings.FirebaseApiKey))
                {
                    pnlCloudCfg.Visible = true;
                }

                using var runKey = Registry.CurrentUser.OpenSubKey(RunRegistryKey, false);
                chkStartWithWindows.Checked = runKey?.GetValue(AppRegistryName) != null;

                _cloudClient.Configure(
                    _settings.FirebaseDbUrl,
                    _settings.FirebaseApiKey,
                    string.IsNullOrEmpty(_settings.AccessToken)
                        ? null
                        : new CloudAuthSession
                        {
                            IdToken = _settings.AccessToken,
                            RefreshToken = _settings.RefreshToken,
                            LocalId = _settings.UserId,
                            ExpiresAtUnix = _settings.TokenExpiresAtUnix
                        }
                );
            }
            finally
            {
                _isLoadingSettings = false;
            }
        }

        private void SaveAllSettings()
        {
            if (_isLoadingSettings) return;
            _settings.AutoReconnect = chkAutoReconnect.Checked;
            _settings.StartMinimized = chkStartMinimized.Checked;
            _settings.StealthMode = chkStealthMode.Checked;
            PortableSettings.Save(_settings);
        }

        private void ApplyActiveModeLayout()
        {
            bool isCloud = _settings.Mode == "cloud";

            btnModeBluetooth.BackColor = isCloud ? Color.FromArgb(27, 31, 39) : Color.FromArgb(37, 99, 235);
            btnModeBluetooth.ForeColor = isCloud ? Color.FromArgb(148, 163, 184) : Color.White;
            btnModeBluetooth.FlatAppearance.BorderColor = isCloud ? Color.FromArgb(55, 65, 81) : Color.FromArgb(37, 99, 235);

            btnModeCloud.BackColor = isCloud ? Color.FromArgb(37, 99, 235) : Color.FromArgb(27, 31, 39);
            btnModeCloud.ForeColor = isCloud ? Color.White : Color.FromArgb(148, 163, 184);
            btnModeCloud.FlatAppearance.BorderColor = isCloud ? Color.FromArgb(37, 99, 235) : Color.FromArgb(55, 65, 81);

            pnlBluetooth.Visible = !isCloud;
            pnlCloud.Visible = isCloud;

            int topAfterPanel = isCloud ? 248 : 198;
            pnlOptions.Location = new Point(14, topAfterPanel);
            pnlLog.Location = new Point(14, topAfterPanel + pnlOptions.Height + 8);
            UpdateFormHeight();

            var activeState = isCloud ? _cloudClient.State : _btClient.State;
            string? detail = isCloud ? "Firebase" : _btClient.ConnectedDeviceName;
            RenderConnectionState(activeState, detail);
        }

        private void UpdateFormHeight()
        {
            int contentBottom = _logExpanded
                ? pnlLog.Bottom + 14
                : pnlOptions.Bottom + 14;
            ClientSize = new Size(452, contentBottom);
        }

        private void BtnModeBluetooth_Click(object? sender, EventArgs e)
        {
            if (_settings.Mode == "bluetooth") return;
            _reconnectTimer.Stop();
            _cloudClient.Disconnect();
            _settings.Mode = "bluetooth";
            SaveAllSettings();
            ApplyActiveModeLayout();
            _ = LoadPairedDevicesAsync();
        }

        private void BtnModeCloud_Click(object? sender, EventArgs e)
        {
            if (_settings.Mode == "cloud") return;
            _reconnectTimer.Stop();
            _btClient.Disconnect();
            _settings.Mode = "cloud";
            SaveAllSettings();
            ApplyActiveModeLayout();
            _ = TryAutoConnectCloudAsync();
        }

        // -------------------- Bluetooth Mode --------------------

        private async Task LoadPairedDevicesAsync()
        {
            cmbDevices.Items.Clear();
            try
            {
                _pairedDevices = await BluetoothClient.GetPairedDevicesAsync();
                int selectedIndex = -1;
                for (int i = 0; i < _pairedDevices.Count; i++)
                {
                    cmbDevices.Items.Add(_pairedDevices[i]);
                    if (!string.IsNullOrEmpty(_settings.LastDeviceId) && _pairedDevices[i].Id == _settings.LastDeviceId)
                    {
                        selectedIndex = i;
                    }
                }
                if (selectedIndex >= 0) cmbDevices.SelectedIndex = selectedIndex;
                else if (cmbDevices.Items.Count > 0) cmbDevices.SelectedIndex = 0;

                AppendLog($"Dispositivos vinculados encontrados: {_pairedDevices.Count}");
            }
            catch (Exception ex)
            {
                AppendLog($"Error buscando dispositivos: {ex.Message}");
            }
        }

        private async void BtnRefresh_Click(object? sender, EventArgs e)
        {
            await LoadPairedDevicesAsync();
        }

        private async void BtnAutoDetect_Click(object? sender, EventArgs e)
        {
            if (_btClient.State != ConnectionState.Disconnected)
            {
                _btClient.Disconnect();
            }

            btnAutoDetect.Enabled = false;
            btnConnect.Enabled = false;
            btnRefresh.Enabled = false;
            RenderConnectionState(ConnectionState.Connecting, "buscando celular");
            AppendLog("Escaneando dispositivos emparejados buscando TowerShare...");

            try
            {
                if (_pairedDevices.Count == 0)
                {
                    await LoadPairedDevicesAsync();
                }

                var found = await BluetoothClient.FindCompatibleDeviceAsync(_pairedDevices);
                if (found == null)
                {
                    AppendLog("No se detectó TowerShare activo. Enciende 'BT Windows' en el celular.");
                    RenderConnectionState(ConnectionState.Disconnected, null);
                    return;
                }

                for (int i = 0; i < cmbDevices.Items.Count; i++)
                {
                    if (cmbDevices.Items[i] is BluetoothDeviceInfo item && item.Id == found.Id)
                    {
                        cmbDevices.SelectedIndex = i;
                        break;
                    }
                }

                _settings.LastDeviceId = found.Id;
                _settings.LastDeviceName = found.Name;
                SaveAllSettings();

                await ConnectBluetoothDeviceAsync(found.Id, found.Name);
            }
            finally
            {
                btnAutoDetect.Enabled = true;
                btnConnect.Enabled = true;
                btnRefresh.Enabled = _btClient.State == ConnectionState.Disconnected;
            }
        }

        private async void BtnConnect_Click(object? sender, EventArgs e)
        {
            if (_btClient.State != ConnectionState.Disconnected)
            {
                _reconnectTimer.Stop();
                _btClient.Disconnect();
                return;
            }

            if (cmbDevices.SelectedItem is not BluetoothDeviceInfo selected)
            {
                MessageBox.Show("Selecciona tu teléfono o pulsa 'Auto'.", "TowerShare", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            _settings.LastDeviceId = selected.Id;
            _settings.LastDeviceName = selected.Name;
            SaveAllSettings();

            await ConnectBluetoothDeviceAsync(selected.Id, selected.Name);
        }

        private async Task ConnectBluetoothDeviceAsync(string deviceId, string deviceName)
        {
            btnConnect.Enabled = false;
            btnRefresh.Enabled = false;
            btnAutoDetect.Enabled = false;
            cmbDevices.Enabled = false;
            try
            {
                await _btClient.ConnectAsync(deviceId, deviceName);
            }
            catch
            {
            }
            finally
            {
                btnConnect.Enabled = true;
                btnRefresh.Enabled = _btClient.State == ConnectionState.Disconnected;
                btnAutoDetect.Enabled = true;
                cmbDevices.Enabled = _btClient.State == ConnectionState.Disconnected;
            }
        }

        // -------------------- Cloud (Firebase) Mode --------------------

        private void BtnToggleCloudCfg_Click(object? sender, EventArgs e)
        {
            pnlCloudCfg.Visible = !pnlCloudCfg.Visible;
        }

        private async Task TryAutoConnectCloudAsync()
        {
            if (string.IsNullOrEmpty(_settings.FirebaseDbUrl) ||
                string.IsNullOrEmpty(_settings.FirebaseApiKey) ||
                string.IsNullOrEmpty(_settings.AccessToken))
            {
                RenderConnectionState(ConnectionState.Disconnected, null);
                return;
            }

            try
            {
                await _cloudClient.ConnectAsync();
            }
            catch
            {
            }
        }

        private async void BtnCloudConnect_Click(object? sender, EventArgs e)
        {
            if (_cloudClient.State != ConnectionState.Disconnected)
            {
                _reconnectTimer.Stop();
                _cloudClient.Disconnect();
                return;
            }

            string url = FirebaseCloudClient.NormalizeDbUrl(txtSupabaseUrl.Text);
            string key = txtSupabaseKey.Text.Trim();
            string user = txtCloudUser.Text.Trim();
            string pass = txtCloudPass.Text;

            if (string.IsNullOrEmpty(url) || string.IsNullOrEmpty(key))
            {
                pnlCloudCfg.Visible = true;
                MessageBox.Show("Completa Firebase DB URL y Web API Key en ⚙ Config.", "TowerShare Nube", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            btnCloudConnect.Enabled = false;
            try
            {
                bool hasSession = !string.IsNullOrEmpty(_settings.AccessToken) &&
                                  _settings.FirebaseDbUrl == url &&
                                  (string.IsNullOrEmpty(pass) && _settings.CloudUsername == user);

                if (!hasSession)
                {
                    if (string.IsNullOrEmpty(user) || string.IsNullOrEmpty(pass))
                    {
                        MessageBox.Show("Ingresa usuario y contraseña.", "TowerShare Nube", MessageBoxButtons.OK, MessageBoxIcon.Information);
                        return;
                    }

                    _settings.FirebaseDbUrl = url;
                    _settings.FirebaseApiKey = key;
                    _settings.CloudUsername = user;
                    await _cloudClient.LoginAsync(url, key, user, pass);
                    txtCloudPass.Clear();
                    pnlCloudCfg.Visible = false;
                }
                else
                {
                    _cloudClient.Configure(url, key, _cloudClient.Session);
                }

                await _cloudClient.ConnectAsync();
            }
            catch (Exception ex)
            {
                AppendLog($"Error Nube: {ex.Message}");
                MessageBox.Show(ex.Message, "Error Firebase", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            finally
            {
                btnCloudConnect.Enabled = true;
            }
        }

        private void BtnCloudLogout_Click(object? sender, EventArgs e)
        {
            _reconnectTimer.Stop();
            _cloudClient.Disconnect();
            _settings.AccessToken = string.Empty;
            _settings.RefreshToken = string.Empty;
            _settings.UserId = string.Empty;
            _settings.TokenExpiresAtUnix = 0;
            SaveAllSettings();
            AppendLog("Sesión Nube cerrada.");
            RenderConnectionState(ConnectionState.Disconnected, null);
        }

        private void OnCloudSessionUpdated(CloudAuthSession session)
        {
            if (InvokeRequired)
            {
                Invoke(new Action(() => OnCloudSessionUpdated(session)));
                return;
            }
            _settings.AccessToken = session.IdToken;
            _settings.RefreshToken = session.RefreshToken;
            _settings.UserId = session.LocalId;
            _settings.TokenExpiresAtUnix = session.ExpiresAtUnix;
            SaveAllSettings();
        }

        // -------------------- Clipboard Dispatch & State --------------------

        private async void OnLocalClipboardChanged(string newText)
        {
            if (_settings.Mode == "cloud")
            {
                if (_cloudClient.State == ConnectionState.Connected)
                {
                    await _cloudClient.SendClipboardAsync(newText);
                }
            }
            else if (_btClient.State == ConnectionState.Connected)
            {
                await _btClient.SendTextAsync(newText);
            }
        }

        private async void ForceSendCurrentClipboard()
        {
            if (InvokeRequired)
            {
                Invoke(new Action(ForceSendCurrentClipboard));
                return;
            }
            if (_clipboardMonitor == null) return;

            string? text = await _clipboardMonitor.ForceReadClipboardAsync();
            if (string.IsNullOrEmpty(text)) return;

            if (_settings.Mode == "cloud")
            {
                await _cloudClient.SendClipboardAsync(text);
            }
            else
            {
                await _btClient.SendTextAsync(text);
            }
        }

        private void OnRemoteMessageReceived(string receivedText)
        {
            if (InvokeRequired)
            {
                Invoke(new Action(() => OnRemoteMessageReceived(receivedText)));
                return;
            }
            _clipboardMonitor?.SetClipboardTextFromRemote(receivedText);
        }

        private void OnTransportStateChanged(string sourceMode, ConnectionState state, string? detail)
        {
            if (InvokeRequired)
            {
                Invoke(new Action(() => OnTransportStateChanged(sourceMode, state, detail)));
                return;
            }
            if (_settings.Mode != sourceMode) return;

            RenderConnectionState(state, detail);

            if (state == ConnectionState.Connected)
            {
                _reconnectTimer.Stop();
                _reconnectIntervalMs = 1500;
            }
            else if (state == ConnectionState.Disconnected && !_isExiting && chkAutoReconnect.Checked)
            {
                bool canReconnect = _settings.Mode == "cloud"
                    ? !string.IsNullOrEmpty(_settings.AccessToken)
                    : !string.IsNullOrEmpty(_settings.LastDeviceId);

                if (canReconnect)
                {
                    _reconnectTimer.Interval = _reconnectIntervalMs;
                    _reconnectTimer.Start();
                }
            }
        }

        private void RenderConnectionState(ConnectionState state, string? detail)
        {
            switch (state)
            {
                case ConnectionState.Connected:
                    lblStatusDot.ForeColor = Color.FromArgb(34, 197, 94);
                    lblStatus.Text = $"Conectado ({detail ?? "OK"})";
                    notifyIcon.Text = $"TowerShare: Conectado ({detail})";
                    btnConnect.Text = "Desconectar";
                    btnConnect.BackColor = Color.FromArgb(127, 29, 29);
                    btnCloudConnect.Text = "Desconectar Nube";
                    btnCloudConnect.BackColor = Color.FromArgb(127, 29, 29);
                    break;

                case ConnectionState.Connecting:
                    lblStatusDot.ForeColor = Color.FromArgb(245, 158, 11);
                    lblStatus.Text = $"Conectando ({detail ?? "..."})";
                    notifyIcon.Text = "TowerShare: Conectando...";
                    btnConnect.Text = "Cancelar";
                    btnCloudConnect.Text = "Conectando...";
                    break;

                default:
                    lblStatusDot.ForeColor = Color.FromArgb(239, 68, 68);
                    lblStatus.Text = "Desconectado";
                    notifyIcon.Text = "TowerShare (Desconectado)";
                    btnConnect.Text = "Conectar";
                    btnConnect.BackColor = Color.FromArgb(37, 99, 235);
                    btnCloudConnect.Text = "Conectar Nube";
                    btnCloudConnect.BackColor = Color.FromArgb(37, 99, 235);
                    btnRefresh.Enabled = true;
                    cmbDevices.Enabled = true;
                    break;
            }
        }

        private async void ReconnectTimer_Tick(object? sender, EventArgs e)
        {
            _reconnectTimer.Stop();
            if (_isExiting || !chkAutoReconnect.Checked) return;

            _reconnectIntervalMs = Math.Min(_reconnectIntervalMs + 1500, 8000);

            if (_settings.Mode == "cloud")
            {
                if (_cloudClient.State == ConnectionState.Disconnected && !string.IsNullOrEmpty(_settings.AccessToken))
                {
                    AppendLog("Reconectando Nube...");
                    await TryAutoConnectCloudAsync();
                }
            }
            else
            {
                if (_btClient.State == ConnectionState.Disconnected && !string.IsNullOrEmpty(_settings.LastDeviceId))
                {
                    AppendLog("Reconectando Bluetooth...");
                    await ConnectBluetoothDeviceAsync(_settings.LastDeviceId, _settings.LastDeviceName ?? "Android");
                }
            }
        }

        // -------------------- Recuperación al desbloquear / despertar Windows --------------------

        private void OnSystemSessionSwitch(object sender, SessionSwitchEventArgs e)
        {
            if (e.Reason == SessionSwitchReason.SessionUnlock && !_isExiting)
            {
                BeginInvoke(new Action(() => TriggerImmediateReconnect("Desbloqueo de Windows")));
            }
        }

        private void OnSystemPowerModeChanged(object sender, PowerModeChangedEventArgs e)
        {
            if (e.Mode == PowerModes.Resume && !_isExiting)
            {
                BeginInvoke(new Action(() => TriggerImmediateReconnect("Reanudación de sistema")));
            }
        }

        private async void TriggerImmediateReconnect(string reason)
        {
            if (!chkAutoReconnect.Checked) return;
            _reconnectIntervalMs = 1500;

            if (_settings.Mode == "cloud" && _cloudClient.State == ConnectionState.Disconnected && !string.IsNullOrEmpty(_settings.AccessToken))
            {
                AppendLog($"Reconexión ({reason})...");
                await TryAutoConnectCloudAsync();
            }
            else if (_settings.Mode == "bluetooth" && _btClient.State == ConnectionState.Disconnected && !string.IsNullOrEmpty(_settings.LastDeviceId))
            {
                AppendLog($"Reconexión ({reason})...");
                await ConnectBluetoothDeviceAsync(_settings.LastDeviceId, _settings.LastDeviceName ?? "Android");
            }
        }

        // -------------------- Stealth / Log / Lifecycle --------------------

        private void ToggleWindowVisibility()
        {
            if (InvokeRequired)
            {
                Invoke(new Action(ToggleWindowVisibility));
                return;
            }

            if (Visible && WindowState != FormWindowState.Minimized)
            {
                Hide();
                ShowInTaskbar = false;
                notifyIcon.Visible = !chkStealthMode.Checked;
            }
            else
            {
                RestoreWindow();
            }
        }

        private void RestoreWindow()
        {
            Show();
            WindowState = FormWindowState.Normal;
            ShowInTaskbar = true;
            notifyIcon.Visible = true;
            BringToFront();
            Activate();
        }

        private void ChkStartWithWindows_CheckedChanged(object? sender, EventArgs e)
        {
            if (_isLoadingSettings) return;
            try
            {
                using var key = Registry.CurrentUser.OpenSubKey(RunRegistryKey, true);
                if (key == null) return;
                if (chkStartWithWindows.Checked)
                {
                    key.SetValue(AppRegistryName, $"\"{Application.ExecutablePath}\" --minimized");
                }
                else
                {
                    key.DeleteValue(AppRegistryName, false);
                }
            }
            catch (Exception ex)
            {
                AppendLog($"Error autoinicio: {ex.Message}");
            }
        }

        private void ChkStealthMode_CheckedChanged(object? sender, EventArgs e)
        {
            SaveAllSettings();
            if (!Visible || WindowState == FormWindowState.Minimized)
            {
                notifyIcon.Visible = !chkStealthMode.Checked;
            }
        }

        private void ChkAutoReconnect_CheckedChanged(object? sender, EventArgs e) => SaveAllSettings();
        private void ChkStartMinimized_CheckedChanged(object? sender, EventArgs e) => SaveAllSettings();

        private void BtnSendNow_Click(object? sender, EventArgs e) => ForceSendCurrentClipboard();
        private void TrayMenuSendNow_Click(object? sender, EventArgs e) => ForceSendCurrentClipboard();

        private void BtnToggleLog_Click(object? sender, EventArgs e)
        {
            _logExpanded = !_logExpanded;
            pnlLog.Visible = _logExpanded;
            btnToggleLog.Text = _logExpanded ? "▴ Ocultar" : "▾ Registro";
            UpdateFormHeight();
        }

        private void BtnClearLog_Click(object? sender, EventArgs e) => txtLog.Clear();

        private void AppendLog(string message)
        {
            if (IsDisposed) return;
            if (InvokeRequired)
            {
                try { Invoke(new Action(() => AppendLog(message))); } catch { }
                return;
            }
            txtLog.AppendText(message + Environment.NewLine);
        }

        private void BtnExitApp_Click(object? sender, EventArgs e)
        {
            _isExiting = true;
            ShutdownCleanly();
            Application.Exit();
        }

        private void MainForm_Resize(object? sender, EventArgs e)
        {
            if (WindowState == FormWindowState.Minimized && chkStartMinimized.Checked)
            {
                Hide();
                ShowInTaskbar = false;
                notifyIcon.Visible = !chkStealthMode.Checked;
            }
        }

        private void MainForm_FormClosing(object? sender, FormClosingEventArgs e)
        {
            if (!_isExiting && chkStartMinimized.Checked && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
                ShowInTaskbar = false;
                notifyIcon.Visible = !chkStealthMode.Checked;
                return;
            }
            _isExiting = true;
            ShutdownCleanly();
        }

        private void ShutdownCleanly()
        {
            SystemEvents.PowerModeChanged -= OnSystemPowerModeChanged;
            SystemEvents.SessionSwitch -= OnSystemSessionSwitch;
            _reconnectTimer.Stop();
            _hotkeyListener?.Dispose();
            _clipboardMonitor?.Dispose();
            _btClient.Dispose();
            _cloudClient.Dispose();
            notifyIcon.Visible = false;
        }

        private void NotifyIcon_DoubleClick(object? sender, EventArgs e) => RestoreWindow();
        private void TrayMenuOpen_Click(object? sender, EventArgs e) => RestoreWindow();

        private async void TrayMenuReconnect_Click(object? sender, EventArgs e)
        {
            if (_settings.Mode == "cloud")
            {
                await TryAutoConnectCloudAsync();
            }
            else if (!string.IsNullOrEmpty(_settings.LastDeviceId))
            {
                await ConnectBluetoothDeviceAsync(_settings.LastDeviceId, _settings.LastDeviceName ?? "Android");
            }
            else
            {
                RestoreWindow();
            }
        }

        private void TrayMenuExit_Click(object? sender, EventArgs e)
        {
            _isExiting = true;
            ShutdownCleanly();
            Application.Exit();
        }
    }
}
