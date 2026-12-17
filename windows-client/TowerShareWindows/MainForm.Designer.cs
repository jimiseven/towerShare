namespace TowerShareWindows
{
    partial class MainForm
    {
        private System.ComponentModel.IContainer components = null;

        protected override void Dispose(bool disposing)
        {
            if (disposing && (components != null))
            {
                components.Dispose();
            }
            base.Dispose(disposing);
        }

        private void InitializeComponent()
        {
            this.components = new System.ComponentModel.Container();
            this.pnlModeBar = new System.Windows.Forms.Panel();
            this.btnModeBluetooth = new System.Windows.Forms.Button();
            this.btnModeCloud = new System.Windows.Forms.Button();
            this.pnlStatus = new System.Windows.Forms.Panel();
            this.lblStatusDot = new System.Windows.Forms.Label();
            this.lblStatus = new System.Windows.Forms.Label();
            this.pnlBluetooth = new System.Windows.Forms.Panel();
            this.lblDevice = new System.Windows.Forms.Label();
            this.cmbDevices = new System.Windows.Forms.ComboBox();
            this.btnRefresh = new System.Windows.Forms.Button();
            this.btnAutoDetect = new System.Windows.Forms.Button();
            this.btnConnect = new System.Windows.Forms.Button();
            this.pnlCloud = new System.Windows.Forms.Panel();
            this.lblCloudUser = new System.Windows.Forms.Label();
            this.txtCloudUser = new System.Windows.Forms.TextBox();
            this.lblCloudPass = new System.Windows.Forms.Label();
            this.txtCloudPass = new System.Windows.Forms.TextBox();
            this.btnToggleCloudCfg = new System.Windows.Forms.Button();
            this.pnlCloudCfg = new System.Windows.Forms.Panel();
            this.txtSupabaseUrl = new System.Windows.Forms.TextBox();
            this.txtSupabaseKey = new System.Windows.Forms.TextBox();
            this.btnCloudConnect = new System.Windows.Forms.Button();
            this.btnCloudLogout = new System.Windows.Forms.Button();
            this.pnlOptions = new System.Windows.Forms.Panel();
            this.chkAutoReconnect = new System.Windows.Forms.CheckBox();
            this.chkStartMinimized = new System.Windows.Forms.CheckBox();
            this.chkStartWithWindows = new System.Windows.Forms.CheckBox();
            this.chkStealthMode = new System.Windows.Forms.CheckBox();
            this.lblHotkeyInfo = new System.Windows.Forms.Label();
            this.btnSendNow = new System.Windows.Forms.Button();
            this.btnToggleLog = new System.Windows.Forms.Button();
            this.btnExitApp = new System.Windows.Forms.Button();
            this.pnlLog = new System.Windows.Forms.Panel();
            this.txtLog = new System.Windows.Forms.TextBox();
            this.btnClearLog = new System.Windows.Forms.Button();
            this.notifyIcon = new System.Windows.Forms.NotifyIcon(this.components);
            this.trayContextMenu = new System.Windows.Forms.ContextMenuStrip(this.components);
            this.trayMenuOpen = new System.Windows.Forms.ToolStripMenuItem();
            this.trayMenuSendNow = new System.Windows.Forms.ToolStripMenuItem();
            this.trayMenuReconnect = new System.Windows.Forms.ToolStripMenuItem();
            this.trayMenuSeparator = new System.Windows.Forms.ToolStripSeparator();
            this.trayMenuExit = new System.Windows.Forms.ToolStripMenuItem();

            this.pnlModeBar.SuspendLayout();
            this.pnlStatus.SuspendLayout();
            this.pnlBluetooth.SuspendLayout();
            this.pnlCloud.SuspendLayout();
            this.pnlCloudCfg.SuspendLayout();
            this.pnlOptions.SuspendLayout();
            this.pnlLog.SuspendLayout();
            this.trayContextMenu.SuspendLayout();
            this.SuspendLayout();

            // Colors: #14161A base, #1B1F27 surface, #2A303C borders, #E2E8F0 text

            // pnlModeBar
            this.pnlModeBar.Location = new System.Drawing.Point(14, 12);
            this.pnlModeBar.Size = new System.Drawing.Size(424, 32);
            this.pnlModeBar.Controls.Add(this.btnModeBluetooth);
            this.pnlModeBar.Controls.Add(this.btnModeCloud);

            // btnModeBluetooth
            this.btnModeBluetooth.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnModeBluetooth.FlatAppearance.BorderSize = 1;
            this.btnModeBluetooth.Font = new System.Drawing.Font("Segoe UI", 9F, System.Drawing.FontStyle.Bold);
            this.btnModeBluetooth.Location = new System.Drawing.Point(0, 0);
            this.btnModeBluetooth.Size = new System.Drawing.Size(208, 30);
            this.btnModeBluetooth.Text = "Bluetooth (Offline)";
            this.btnModeBluetooth.Click += new System.EventHandler(this.BtnModeBluetooth_Click);

            // btnModeCloud
            this.btnModeCloud.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnModeCloud.FlatAppearance.BorderSize = 1;
            this.btnModeCloud.Font = new System.Drawing.Font("Segoe UI", 9F, System.Drawing.FontStyle.Bold);
            this.btnModeCloud.Location = new System.Drawing.Point(216, 0);
            this.btnModeCloud.Size = new System.Drawing.Size(208, 30);
            this.btnModeCloud.Text = "Nube (Firebase)";
            this.btnModeCloud.Click += new System.EventHandler(this.BtnModeCloud_Click);

            // pnlStatus
            this.pnlStatus.BackColor = System.Drawing.Color.FromArgb(27, 31, 39);
            this.pnlStatus.Location = new System.Drawing.Point(14, 50);
            this.pnlStatus.Size = new System.Drawing.Size(424, 30);
            this.pnlStatus.Controls.Add(this.lblStatusDot);
            this.pnlStatus.Controls.Add(this.lblStatus);

            this.lblStatusDot.Font = new System.Drawing.Font("Segoe UI", 11F, System.Drawing.FontStyle.Bold);
            this.lblStatusDot.ForeColor = System.Drawing.Color.FromArgb(239, 68, 68);
            this.lblStatusDot.Location = new System.Drawing.Point(10, 4);
            this.lblStatusDot.Size = new System.Drawing.Size(18, 22);
            this.lblStatusDot.Text = "●";

            this.lblStatus.AutoSize = true;
            this.lblStatus.Font = new System.Drawing.Font("Segoe UI", 9F, System.Drawing.FontStyle.Bold);
            this.lblStatus.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.lblStatus.Location = new System.Drawing.Point(32, 7);
            this.lblStatus.Text = "Desconectado";

            // pnlBluetooth
            this.pnlBluetooth.BackColor = System.Drawing.Color.FromArgb(27, 31, 39);
            this.pnlBluetooth.Location = new System.Drawing.Point(14, 88);
            this.pnlBluetooth.Size = new System.Drawing.Size(424, 102);
            this.pnlBluetooth.Controls.Add(this.lblDevice);
            this.pnlBluetooth.Controls.Add(this.cmbDevices);
            this.pnlBluetooth.Controls.Add(this.btnRefresh);
            this.pnlBluetooth.Controls.Add(this.btnAutoDetect);
            this.pnlBluetooth.Controls.Add(this.btnConnect);

            this.lblDevice.AutoSize = true;
            this.lblDevice.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.lblDevice.Location = new System.Drawing.Point(12, 10);
            this.lblDevice.Text = "Dispositivo vinculado:";

            this.cmbDevices.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.cmbDevices.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.cmbDevices.DropDownStyle = System.Windows.Forms.ComboBoxStyle.DropDownList;
            this.cmbDevices.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.cmbDevices.Location = new System.Drawing.Point(12, 30);
            this.cmbDevices.Size = new System.Drawing.Size(276, 23);

            this.btnRefresh.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnRefresh.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnRefresh.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnRefresh.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.btnRefresh.Location = new System.Drawing.Point(294, 29);
            this.btnRefresh.Size = new System.Drawing.Size(34, 25);
            this.btnRefresh.Text = "↻";
            this.btnRefresh.Click += new System.EventHandler(this.BtnRefresh_Click);

            this.btnAutoDetect.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnAutoDetect.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnAutoDetect.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnAutoDetect.ForeColor = System.Drawing.Color.FromArgb(147, 197, 253);
            this.btnAutoDetect.Location = new System.Drawing.Point(334, 29);
            this.btnAutoDetect.Size = new System.Drawing.Size(78, 25);
            this.btnAutoDetect.Text = "Auto";
            this.btnAutoDetect.Click += new System.EventHandler(this.BtnAutoDetect_Click);

            this.btnConnect.BackColor = System.Drawing.Color.FromArgb(37, 99, 235);
            this.btnConnect.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnConnect.FlatAppearance.BorderSize = 0;
            this.btnConnect.Font = new System.Drawing.Font("Segoe UI", 9F, System.Drawing.FontStyle.Bold);
            this.btnConnect.ForeColor = System.Drawing.Color.White;
            this.btnConnect.Location = new System.Drawing.Point(12, 62);
            this.btnConnect.Size = new System.Drawing.Size(400, 30);
            this.btnConnect.Text = "Conectar";
            this.btnConnect.Click += new System.EventHandler(this.BtnConnect_Click);

            // pnlCloud
            this.pnlCloud.BackColor = System.Drawing.Color.FromArgb(27, 31, 39);
            this.pnlCloud.Location = new System.Drawing.Point(14, 88);
            this.pnlCloud.Size = new System.Drawing.Size(424, 152);
            this.pnlCloud.Visible = false;
            this.pnlCloud.Controls.Add(this.lblCloudUser);
            this.pnlCloud.Controls.Add(this.txtCloudUser);
            this.pnlCloud.Controls.Add(this.lblCloudPass);
            this.pnlCloud.Controls.Add(this.txtCloudPass);
            this.pnlCloud.Controls.Add(this.btnToggleCloudCfg);
            this.pnlCloud.Controls.Add(this.pnlCloudCfg);
            this.pnlCloud.Controls.Add(this.btnCloudConnect);
            this.pnlCloud.Controls.Add(this.btnCloudLogout);

            this.lblCloudUser.AutoSize = true;
            this.lblCloudUser.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.lblCloudUser.Location = new System.Drawing.Point(12, 10);
            this.lblCloudUser.Text = "Usuario:";

            this.txtCloudUser.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.txtCloudUser.BorderStyle = System.Windows.Forms.BorderStyle.FixedSingle;
            this.txtCloudUser.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.txtCloudUser.Location = new System.Drawing.Point(12, 28);
            this.txtCloudUser.Size = new System.Drawing.Size(150, 23);

            this.lblCloudPass.AutoSize = true;
            this.lblCloudPass.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.lblCloudPass.Location = new System.Drawing.Point(170, 10);
            this.lblCloudPass.Text = "Contraseña:";

            this.txtCloudPass.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.txtCloudPass.BorderStyle = System.Windows.Forms.BorderStyle.FixedSingle;
            this.txtCloudPass.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.txtCloudPass.Location = new System.Drawing.Point(170, 28);
            this.txtCloudPass.Size = new System.Drawing.Size(160, 23);
            this.txtCloudPass.UseSystemPasswordChar = true;

            this.btnToggleCloudCfg.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnToggleCloudCfg.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnToggleCloudCfg.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnToggleCloudCfg.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.btnToggleCloudCfg.Location = new System.Drawing.Point(336, 27);
            this.btnToggleCloudCfg.Size = new System.Drawing.Size(76, 25);
            this.btnToggleCloudCfg.Text = "⚙ Config";
            this.btnToggleCloudCfg.Click += new System.EventHandler(this.BtnToggleCloudCfg_Click);

            this.pnlCloudCfg.Location = new System.Drawing.Point(12, 57);
            this.pnlCloudCfg.Size = new System.Drawing.Size(400, 50);
            this.pnlCloudCfg.Visible = false;
            this.pnlCloudCfg.Controls.Add(this.txtSupabaseUrl);
            this.pnlCloudCfg.Controls.Add(this.txtSupabaseKey);

            this.txtSupabaseUrl.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.txtSupabaseUrl.BorderStyle = System.Windows.Forms.BorderStyle.FixedSingle;
            this.txtSupabaseUrl.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.txtSupabaseUrl.PlaceholderText = "https://proyecto-default-rtdb.firebaseio.com";
            this.txtSupabaseUrl.Location = new System.Drawing.Point(0, 0);
            this.txtSupabaseUrl.Size = new System.Drawing.Size(400, 22);

            this.txtSupabaseKey.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.txtSupabaseKey.BorderStyle = System.Windows.Forms.BorderStyle.FixedSingle;
            this.txtSupabaseKey.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.txtSupabaseKey.PlaceholderText = "Firebase Web API Key";
            this.txtSupabaseKey.UseSystemPasswordChar = true;
            this.txtSupabaseKey.Location = new System.Drawing.Point(0, 25);
            this.txtSupabaseKey.Size = new System.Drawing.Size(400, 22);

            this.btnCloudConnect.BackColor = System.Drawing.Color.FromArgb(37, 99, 235);
            this.btnCloudConnect.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnCloudConnect.FlatAppearance.BorderSize = 0;
            this.btnCloudConnect.Font = new System.Drawing.Font("Segoe UI", 9F, System.Drawing.FontStyle.Bold);
            this.btnCloudConnect.ForeColor = System.Drawing.Color.White;
            this.btnCloudConnect.Location = new System.Drawing.Point(12, 112);
            this.btnCloudConnect.Size = new System.Drawing.Size(304, 30);
            this.btnCloudConnect.Text = "Conectar Nube";
            this.btnCloudConnect.Click += new System.EventHandler(this.BtnCloudConnect_Click);

            this.btnCloudLogout.BackColor = System.Drawing.Color.FromArgb(127, 29, 29);
            this.btnCloudLogout.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnCloudLogout.FlatAppearance.BorderSize = 0;
            this.btnCloudLogout.ForeColor = System.Drawing.Color.White;
            this.btnCloudLogout.Location = new System.Drawing.Point(322, 112);
            this.btnCloudLogout.Size = new System.Drawing.Size(90, 30);
            this.btnCloudLogout.Text = "Cerrar";
            this.btnCloudLogout.Click += new System.EventHandler(this.BtnCloudLogout_Click);

            // pnlOptions
            this.pnlOptions.BackColor = System.Drawing.Color.FromArgb(27, 31, 39);
            this.pnlOptions.Location = new System.Drawing.Point(14, 198);
            this.pnlOptions.Size = new System.Drawing.Size(424, 140);
            this.pnlOptions.Controls.Add(this.chkAutoReconnect);
            this.pnlOptions.Controls.Add(this.chkStartMinimized);
            this.pnlOptions.Controls.Add(this.chkStartWithWindows);
            this.pnlOptions.Controls.Add(this.chkStealthMode);
            this.pnlOptions.Controls.Add(this.lblHotkeyInfo);
            this.pnlOptions.Controls.Add(this.btnSendNow);
            this.pnlOptions.Controls.Add(this.btnToggleLog);
            this.pnlOptions.Controls.Add(this.btnExitApp);

            this.chkAutoReconnect.AutoSize = true;
            this.chkAutoReconnect.Checked = true;
            this.chkAutoReconnect.ForeColor = System.Drawing.Color.FromArgb(203, 213, 225);
            this.chkAutoReconnect.Location = new System.Drawing.Point(12, 10);
            this.chkAutoReconnect.Text = "Auto-reconectar";
            this.chkAutoReconnect.CheckedChanged += new System.EventHandler(this.ChkAutoReconnect_CheckedChanged);

            this.chkStartMinimized.AutoSize = true;
            this.chkStartMinimized.Checked = true;
            this.chkStartMinimized.ForeColor = System.Drawing.Color.FromArgb(203, 213, 225);
            this.chkStartMinimized.Location = new System.Drawing.Point(165, 10);
            this.chkStartMinimized.Text = "Ocultar al minimizar";
            this.chkStartMinimized.CheckedChanged += new System.EventHandler(this.ChkStartMinimized_CheckedChanged);

            this.chkStartWithWindows.AutoSize = true;
            this.chkStartWithWindows.ForeColor = System.Drawing.Color.FromArgb(203, 213, 225);
            this.chkStartWithWindows.Location = new System.Drawing.Point(12, 34);
            this.chkStartWithWindows.Text = "Iniciar con Windows";
            this.chkStartWithWindows.CheckedChanged += new System.EventHandler(this.ChkStartWithWindows_CheckedChanged);

            this.chkStealthMode.AutoSize = true;
            this.chkStealthMode.Checked = true;
            this.chkStealthMode.Font = new System.Drawing.Font("Segoe UI", 8.5F, System.Drawing.FontStyle.Bold);
            this.chkStealthMode.ForeColor = System.Drawing.Color.FromArgb(147, 197, 253);
            this.chkStealthMode.Location = new System.Drawing.Point(12, 58);
            this.chkStealthMode.Text = "Modo Fantasma (invisible: Ctrl+Alt+T)";
            this.chkStealthMode.CheckedChanged += new System.EventHandler(this.ChkStealthMode_CheckedChanged);

            this.lblHotkeyInfo.AutoSize = true;
            this.lblHotkeyInfo.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.lblHotkeyInfo.Font = new System.Drawing.Font("Segoe UI", 8F);
            this.lblHotkeyInfo.Location = new System.Drawing.Point(12, 80);
            this.lblHotkeyInfo.Text = "Atajos: Ctrl+Alt+T (ocultar)  •  Ctrl+Alt+C (enviar portapapeles)";

            this.btnSendNow.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnSendNow.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnSendNow.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnSendNow.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.btnSendNow.Location = new System.Drawing.Point(12, 102);
            this.btnSendNow.Size = new System.Drawing.Size(172, 28);
            this.btnSendNow.Text = "Enviar Portapapeles";
            this.btnSendNow.Click += new System.EventHandler(this.BtnSendNow_Click);

            this.btnToggleLog.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnToggleLog.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnToggleLog.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnToggleLog.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.btnToggleLog.Location = new System.Drawing.Point(192, 102);
            this.btnToggleLog.Size = new System.Drawing.Size(112, 28);
            this.btnToggleLog.Text = "▾ Registro";
            this.btnToggleLog.Click += new System.EventHandler(this.BtnToggleLog_Click);

            this.btnExitApp.BackColor = System.Drawing.Color.FromArgb(127, 29, 29);
            this.btnExitApp.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnExitApp.FlatAppearance.BorderSize = 0;
            this.btnExitApp.Font = new System.Drawing.Font("Segoe UI", 8.5F, System.Drawing.FontStyle.Bold);
            this.btnExitApp.ForeColor = System.Drawing.Color.White;
            this.btnExitApp.Location = new System.Drawing.Point(312, 102);
            this.btnExitApp.Size = new System.Drawing.Size(100, 28);
            this.btnExitApp.Text = "Salir";
            this.btnExitApp.Click += new System.EventHandler(this.BtnExitApp_Click);

            // pnlLog
            this.pnlLog.BackColor = System.Drawing.Color.FromArgb(27, 31, 39);
            this.pnlLog.Location = new System.Drawing.Point(14, 346);
            this.pnlLog.Size = new System.Drawing.Size(424, 138);
            this.pnlLog.Visible = false;
            this.pnlLog.Controls.Add(this.txtLog);
            this.pnlLog.Controls.Add(this.btnClearLog);

            this.txtLog.BackColor = System.Drawing.Color.FromArgb(17, 19, 23);
            this.txtLog.BorderStyle = System.Windows.Forms.BorderStyle.FixedSingle;
            this.txtLog.Font = new System.Drawing.Font("Consolas", 8F);
            this.txtLog.ForeColor = System.Drawing.Color.FromArgb(180, 190, 205);
            this.txtLog.Location = new System.Drawing.Point(10, 10);
            this.txtLog.Multiline = true;
            this.txtLog.ReadOnly = true;
            this.txtLog.ScrollBars = System.Windows.Forms.ScrollBars.Vertical;
            this.txtLog.Size = new System.Drawing.Size(404, 92);

            this.btnClearLog.BackColor = System.Drawing.Color.FromArgb(35, 41, 51);
            this.btnClearLog.FlatStyle = System.Windows.Forms.FlatStyle.Flat;
            this.btnClearLog.FlatAppearance.BorderColor = System.Drawing.Color.FromArgb(55, 65, 81);
            this.btnClearLog.ForeColor = System.Drawing.Color.FromArgb(148, 163, 184);
            this.btnClearLog.Location = new System.Drawing.Point(324, 106);
            this.btnClearLog.Size = new System.Drawing.Size(90, 24);
            this.btnClearLog.Text = "Limpiar";
            this.btnClearLog.Click += new System.EventHandler(this.BtnClearLog_Click);

            // trayContextMenu
            this.trayContextMenu.Items.AddRange(new System.Windows.Forms.ToolStripItem[] {
                this.trayMenuOpen,
                this.trayMenuSendNow,
                this.trayMenuReconnect,
                this.trayMenuSeparator,
                this.trayMenuExit
            });
            this.trayMenuOpen.Text = "Abrir";
            this.trayMenuOpen.Click += new System.EventHandler(this.TrayMenuOpen_Click);
            this.trayMenuSendNow.Text = "Enviar portapapeles";
            this.trayMenuSendNow.Click += new System.EventHandler(this.TrayMenuSendNow_Click);
            this.trayMenuReconnect.Text = "Reconectar";
            this.trayMenuReconnect.Click += new System.EventHandler(this.TrayMenuReconnect_Click);
            this.trayMenuExit.Text = "Salir";
            this.trayMenuExit.Click += new System.EventHandler(this.TrayMenuExit_Click);

            // notifyIcon
            this.notifyIcon.ContextMenuStrip = this.trayContextMenu;
            this.notifyIcon.Text = "Notas Sync";
            this.notifyIcon.Visible = false;
            this.notifyIcon.DoubleClick += new System.EventHandler(this.NotifyIcon_DoubleClick);

            // MainForm
            this.AutoScaleDimensions = new System.Drawing.SizeF(7F, 15F);
            this.AutoScaleMode = System.Windows.Forms.AutoScaleMode.Font;
            this.BackColor = System.Drawing.Color.FromArgb(20, 22, 26);
            this.ForeColor = System.Drawing.Color.FromArgb(226, 232, 240);
            this.ClientSize = new System.Drawing.Size(452, 350);
            this.Controls.Add(this.pnlLog);
            this.Controls.Add(this.pnlOptions);
            this.Controls.Add(this.pnlCloud);
            this.Controls.Add(this.pnlBluetooth);
            this.Controls.Add(this.pnlStatus);
            this.Controls.Add(this.pnlModeBar);
            this.FormBorderStyle = System.Windows.Forms.FormBorderStyle.FixedSingle;
            this.MaximizeBox = false;
            this.Name = "MainForm";
            this.StartPosition = System.Windows.Forms.FormStartPosition.CenterScreen;
            this.Text = "TowerShare Portable";
            this.FormClosing += new System.Windows.Forms.FormClosingEventHandler(this.MainForm_FormClosing);
            this.Load += new System.EventHandler(this.MainForm_Load);
            this.Resize += new System.EventHandler(this.MainForm_Resize);

            this.pnlModeBar.ResumeLayout(false);
            this.pnlStatus.ResumeLayout(false);
            this.pnlStatus.PerformLayout();
            this.pnlBluetooth.ResumeLayout(false);
            this.pnlBluetooth.PerformLayout();
            this.pnlCloud.ResumeLayout(false);
            this.pnlCloud.PerformLayout();
            this.pnlCloudCfg.ResumeLayout(false);
            this.pnlCloudCfg.PerformLayout();
            this.pnlOptions.ResumeLayout(false);
            this.pnlOptions.PerformLayout();
            this.pnlLog.ResumeLayout(false);
            this.pnlLog.PerformLayout();
            this.trayContextMenu.ResumeLayout(false);
            this.ResumeLayout(false);
        }

        private System.Windows.Forms.Panel pnlModeBar;
        private System.Windows.Forms.Button btnModeBluetooth;
        private System.Windows.Forms.Button btnModeCloud;
        private System.Windows.Forms.Panel pnlStatus;
        private System.Windows.Forms.Label lblStatusDot;
        private System.Windows.Forms.Label lblStatus;
        private System.Windows.Forms.Panel pnlBluetooth;
        private System.Windows.Forms.Label lblDevice;
        private System.Windows.Forms.ComboBox cmbDevices;
        private System.Windows.Forms.Button btnRefresh;
        private System.Windows.Forms.Button btnAutoDetect;
        private System.Windows.Forms.Button btnConnect;
        private System.Windows.Forms.Panel pnlCloud;
        private System.Windows.Forms.Label lblCloudUser;
        private System.Windows.Forms.TextBox txtCloudUser;
        private System.Windows.Forms.Label lblCloudPass;
        private System.Windows.Forms.TextBox txtCloudPass;
        private System.Windows.Forms.Button btnToggleCloudCfg;
        private System.Windows.Forms.Panel pnlCloudCfg;
        private System.Windows.Forms.TextBox txtSupabaseUrl;
        private System.Windows.Forms.TextBox txtSupabaseKey;
        private System.Windows.Forms.Button btnCloudConnect;
        private System.Windows.Forms.Button btnCloudLogout;
        private System.Windows.Forms.Panel pnlOptions;
        private System.Windows.Forms.CheckBox chkAutoReconnect;
        private System.Windows.Forms.CheckBox chkStartMinimized;
        private System.Windows.Forms.CheckBox chkStartWithWindows;
        private System.Windows.Forms.CheckBox chkStealthMode;
        private System.Windows.Forms.Label lblHotkeyInfo;
        private System.Windows.Forms.Button btnSendNow;
        private System.Windows.Forms.Button btnToggleLog;
        private System.Windows.Forms.Button btnExitApp;
        private System.Windows.Forms.Panel pnlLog;
        private System.Windows.Forms.TextBox txtLog;
        private System.Windows.Forms.Button btnClearLog;
        private System.Windows.Forms.NotifyIcon notifyIcon;
        private System.Windows.Forms.ContextMenuStrip trayContextMenu;
        private System.Windows.Forms.ToolStripMenuItem trayMenuOpen;
        private System.Windows.Forms.ToolStripMenuItem trayMenuSendNow;
        private System.Windows.Forms.ToolStripMenuItem trayMenuReconnect;
        private System.Windows.Forms.ToolStripSeparator trayMenuSeparator;
        private System.Windows.Forms.ToolStripMenuItem trayMenuExit;
    }
}
