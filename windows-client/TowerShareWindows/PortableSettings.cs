using System;
using System.IO;
using System.Text.Json;
using Microsoft.Win32;

namespace TowerShareWindows
{
    public sealed class PortableSettingsData
    {
        public string Mode { get; set; } = "bluetooth"; // "bluetooth" | "cloud"
        public string? LastDeviceId { get; set; }
        public string? LastDeviceName { get; set; }
        public bool StealthMode { get; set; } = true;
        public bool AutoReconnect { get; set; } = true;
        public bool StartMinimized { get; set; } = true;

        // Modo Nube (Firebase Realtime Database + Auth REST)
        public string FirebaseDbUrl { get; set; } = string.Empty;
        public string FirebaseApiKey { get; set; } = string.Empty;
        public string CloudUsername { get; set; } = string.Empty;
        public string AccessToken { get; set; } = string.Empty;
        public string RefreshToken { get; set; } = string.Empty;
        public string UserId { get; set; } = string.Empty;
        public long TokenExpiresAtUnix { get; set; } = 0;
    }

    /// <summary>
    /// Configuración 100% portable almacenada en TowerShare.config.json junto al .exe
    /// (con respaldo automático en %LocalAppData% si se ejecuta desde una carpeta de solo lectura).
    /// </summary>
    public static class PortableSettings
    {
        private const string LegacyRegistryKey = @"Software\TowerShare";
        private static readonly JsonSerializerOptions JsonOptions = new()
        {
            WriteIndented = true
        };

        public static string SettingsFilePath { get; } = ResolveWritablePath();

        private static string ResolveWritablePath()
        {
            string exeDir = AppContext.BaseDirectory;
            string localFile = Path.Combine(exeDir, "TowerShare.config.json");

            try
            {
                string probeFile = Path.Combine(exeDir, $".ts_probe_{Environment.ProcessId}.tmp");
                File.WriteAllText(probeFile, string.Empty);
                File.Delete(probeFile);
                return localFile;
            }
            catch
            {
                string appDataDir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "TowerShare"
                );
                Directory.CreateDirectory(appDataDir);
                return Path.Combine(appDataDir, "TowerShare.config.json");
            }
        }

        public static PortableSettingsData Load()
        {
            try
            {
                if (File.Exists(SettingsFilePath))
                {
                    string json = File.ReadAllText(SettingsFilePath);
                    var loaded = JsonSerializer.Deserialize<PortableSettingsData>(json);
                    if (loaded != null) return loaded;
                }
            }
            catch
            {
            }

            // Migración automática única desde el Registro heredado si existe
            var migrated = new PortableSettingsData();
            try
            {
                using var key = Registry.CurrentUser.OpenSubKey(LegacyRegistryKey, false);
                if (key != null)
                {
                    migrated.LastDeviceId = key.GetValue("LastDeviceId") as string;
                    migrated.LastDeviceName = key.GetValue("LastDeviceName") as string;
                    migrated.StealthMode = Convert.ToInt32(key.GetValue("StealthMode", 1)) == 1;
                    migrated.AutoReconnect = Convert.ToInt32(key.GetValue("AutoReconnect", 1)) == 1;
                    Save(migrated);
                }
            }
            catch
            {
            }

            return migrated;
        }

        public static void Save(PortableSettingsData data)
        {
            try
            {
                string json = JsonSerializer.Serialize(data, JsonOptions);
                File.WriteAllText(SettingsFilePath, json);
            }
            catch
            {
            }
        }
    }
}
