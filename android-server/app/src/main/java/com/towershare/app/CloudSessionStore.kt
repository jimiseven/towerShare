package com.towershare.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Almacén seguro (EncryptedSharedPreferences) para configuración de Supabase,
 * modo activo (bluetooth / cloud) y sesión JWT del usuario.
 */
class CloudSessionStore(context: Context) : SessionManager {

    companion object {
        const val MODE_BT_WINDOWS = "bt_windows"
        const val MODE_BT_CHROME = "bt_chrome"
        const val MODE_BLUETOOTH = MODE_BT_WINDOWS
        const val MODE_CLOUD = "cloud"

        const val INTERNAL_EMAIL_DOMAIN = "ts.local"

        private const val PREF_FILE = "towershare_cloud_prefs"
        private const val KEY_SYNC_MODE = "sync_mode"
        private const val KEY_SUPABASE_URL = "supabase_url"
        private const val KEY_SUPABASE_ANON_KEY = "supabase_anon_key"
        private const val KEY_USERNAME = "username"
        private const val KEY_SESSION_JSON = "session_json"
        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_SERVICE_WAS_RUNNING = "service_was_running"
        private const val KEY_DIRECT_CLIPBOARD = "direct_clipboard"

        fun normalizeEmail(rawUser: String): String {
            val clean = rawUser.trim().lowercase()
            return if (clean.contains("@")) clean else "$clean@$INTERNAL_EMAIL_DOMAIN"
        }
    }

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val prefs: SharedPreferences = createPrefs(context.applicationContext)

    private fun createPrefs(appContext: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                PREF_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            e.printStackTrace()
            appContext.getSharedPreferences(PREF_FILE + "_fallback", Context.MODE_PRIVATE)
        }
    }

    var syncMode: String
        get() {
            val raw = prefs.getString(KEY_SYNC_MODE, MODE_BT_WINDOWS) ?: MODE_BT_WINDOWS
            return if (raw == "bluetooth") MODE_BT_WINDOWS else raw
        }
        set(value) = prefs.edit().putString(KEY_SYNC_MODE, value).apply()

    fun isBluetoothMode(mode: String = syncMode): Boolean =
        mode == MODE_BT_WINDOWS || mode == MODE_BT_CHROME

    var supabaseUrl: String
        get() = prefs.getString(KEY_SUPABASE_URL, "")?.trim()?.trimEnd('/') ?: ""
        set(value) = prefs.edit().putString(KEY_SUPABASE_URL, value.trim().trimEnd('/')).apply()

    var supabaseAnonKey: String
        get() = prefs.getString(KEY_SUPABASE_ANON_KEY, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(KEY_SUPABASE_ANON_KEY, value.trim()).apply()

    var username: String
        get() = prefs.getString(KEY_USERNAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_USERNAME, value.trim()).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START_BOOT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START_BOOT, value).apply()

    var serviceWasRunning: Boolean
        get() = prefs.getBoolean(KEY_SERVICE_WAS_RUNNING, false)
        set(value) = prefs.edit().putBoolean(KEY_SERVICE_WAS_RUNNING, value).apply()

    var directClipboardEnabled: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_CLIPBOARD, false)
        set(value) = prefs.edit().putBoolean(KEY_DIRECT_CLIPBOARD, value).apply()

    fun hasSupabaseConfig(): Boolean = supabaseUrl.isNotEmpty() && supabaseAnonKey.isNotEmpty()

    fun hasSavedSession(): Boolean = !prefs.getString(KEY_SESSION_JSON, null).isNullOrEmpty()

    override suspend fun saveSession(session: UserSession) {
        try {
            val encoded = json.encodeToString(session)
            prefs.edit().putString(KEY_SESSION_JSON, encoded).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override suspend fun loadSession(): UserSession? {
        val raw = prefs.getString(KEY_SESSION_JSON, null) ?: return null
        return try {
            json.decodeFromString<UserSession>(raw)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override suspend fun deleteSession() {
        prefs.edit().remove(KEY_SESSION_JSON).apply()
    }

    fun clearAuth() {
        prefs.edit()
            .remove(KEY_SESSION_JSON)
            .remove(KEY_USERNAME)
            .apply()
    }
}
