using System;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace TowerShareWindows
{
    /// <summary>
    /// Escucha atajos de teclado globales en un HWND nativo persistente.
    /// - Ctrl + Alt + T (y respaldo Ctrl + Alt + Shift + T): mostrar/ocultar ventana (Modo Fantasma).
    /// - Ctrl + Alt + C: forzar envío inmediato del portapapeles actual al teléfono.
    /// </summary>
    public class GlobalHotkeyListener : NativeWindow, IDisposable
    {
        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

        public const uint MOD_ALT = 0x0001;
        public const uint MOD_CONTROL = 0x0002;
        public const uint MOD_SHIFT = 0x0004;
        public const uint MOD_NOREPEAT = 0x4000;

        public const uint VK_T = 0x54; // Tecla 'T'
        public const uint VK_C = 0x43; // Tecla 'C'

        private const int WM_HOTKEY = 0x0312;
        private const int HOTKEY_ID_TOGGLE_1 = 9001; // Ctrl + Alt + T
        private const int HOTKEY_ID_TOGGLE_2 = 9002; // Ctrl + Alt + Shift + T
        private const int HOTKEY_ID_FORCE_SEND = 9003; // Ctrl + Alt + C

        public event Action? HotkeyPressed;
        public event Action? ForceSendPressed;
        private bool _isDisposed;

        public bool IsRegisteredPrimary { get; private set; }
        public bool IsRegisteredSecondary { get; private set; }
        public bool IsRegisteredForceSend { get; private set; }

        public GlobalHotkeyListener()
        {
            CreateHandle(new CreateParams());

            IsRegisteredPrimary = RegisterHotKey(Handle, HOTKEY_ID_TOGGLE_1, MOD_CONTROL | MOD_ALT | MOD_NOREPEAT, VK_T);
            IsRegisteredSecondary = RegisterHotKey(Handle, HOTKEY_ID_TOGGLE_2, MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_NOREPEAT, VK_T);
            IsRegisteredForceSend = RegisterHotKey(Handle, HOTKEY_ID_FORCE_SEND, MOD_CONTROL | MOD_ALT | MOD_NOREPEAT, VK_C);
        }

        protected override void WndProc(ref Message m)
        {
            if (m.Msg == WM_HOTKEY)
            {
                int id = m.WParam.ToInt32();
                if (id == HOTKEY_ID_TOGGLE_1 || id == HOTKEY_ID_TOGGLE_2)
                {
                    HotkeyPressed?.Invoke();
                }
                else if (id == HOTKEY_ID_FORCE_SEND)
                {
                    ForceSendPressed?.Invoke();
                }
            }
            base.WndProc(ref m);
        }

        public void Dispose()
        {
            if (!_isDisposed)
            {
                if (IsRegisteredPrimary) UnregisterHotKey(Handle, HOTKEY_ID_TOGGLE_1);
                if (IsRegisteredSecondary) UnregisterHotKey(Handle, HOTKEY_ID_TOGGLE_2);
                if (IsRegisteredForceSend) UnregisterHotKey(Handle, HOTKEY_ID_FORCE_SEND);
                DestroyHandle();
                _isDisposed = true;
            }
            GC.SuppressFinalize(this);
        }
    }
}
