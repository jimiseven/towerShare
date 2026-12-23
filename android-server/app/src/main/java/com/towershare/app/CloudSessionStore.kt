package com.towershare.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class FirebaseSession(
    val idToken: String,
    val refreshToken: String,
    val localId: String,
    val expiresAtMs: Long
)

/**
 * Almacén seguro (EncryptedSharedPreferences) para configuración de Firebase Realtime Database,
 * modo activo y sesión JWT de Firebase Auth.
 */
class CloudSessionStore(context: Context) {

    companion object {
        const val MODE_BT_WINDOWS = "bt_windows"
        const val MODE_BT_CHROME = "bt_chrome"
        const val MODE_BLUETOOTH = MODE_BT_WINDOWS
        const val MODE_CLOUD = "cloud"

        const val INTERNAL_EMAIL_DOMAIN = "ts.local"

        private const val PREF_FILE = "towershare_cloud_prefs"
        private const val KEY_SYNC_MODE = "sync_mode"
        private const val KEY_FIREBASE_DB_URL = "firebase_db_url"
        private const val KEY_FIREBASE_API_KEY = "firebase_api_key"
        private const val KEY_USERNAME = "username"
        private const val KEY_SESSION_JSON = "firebase_session_json"
        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_SERVICE_WAS_RUNNING = "service_was_running"
        private const val KEY_DIRECT_CLIPBOARD = "direct_clipboard"

        fun normalizeEmail(rawUser: String): String {
            val clean = rawUser.trim().lowercase()
            return if (clean.contains("@")) clean else "$clean@$INTERNAL_EMAIL_DOMAIN"
        }

        fun normalizeDbUrl(rawUrl: String): String {
            var clean = rawUrl.trim()
            if (clean.isEmpty()) return ""
            if (!clean.startsWith("http://", ignoreCase = true) &&
                !clean.startsWith("https://", ignoreCase = true)
            ) {
                clean = "https://$clean"
            }
            return try {
                val uri = java.net.URI(clean)
                val host = uri.host
                if (!host.isNullOrEmpty()) {
                    val scheme = uri.scheme?.lowercase() ?: "https"
                    val portPart = if (uri.port != -1) ":${uri.port}" else ""
                    "$scheme://$host$portPart"
                } else {
                    clean.removeSuffix("/.json").removeSuffix(".json").trimEnd('/')
                }
            } catch (_: Exception) {
                clean.removeSuffix("/.json").removeSuffix(".json").trimEnd('/')
            }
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

    var firebaseDbUrl: String
        get() = normalizeDbUrl(prefs.getString(KEY_FIREBASE_DB_URL, "") ?: "")
        set(value) = prefs.edit().putString(KEY_FIREBASE_DB_URL, normalizeDbUrl(value)).apply()

    var firebaseApiKey: String
        get() = prefs.getString(KEY_FIREBASE_API_KEY, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_API_KEY, value.trim()).apply()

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

    fun hasCloudConfig(): Boolean = firebaseDbUrl.isNotEmpty() && firebaseApiKey.isNotEmpty()

    fun hasSavedSession(): Boolean = loadSession() != null

    fun saveSession(session: FirebaseSession) {
        try {
            val encoded = json.encodeToString(session)
            prefs.edit().putString(KEY_SESSION_JSON, encoded).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun loadSession(): FirebaseSession? {
        val raw = prefs.getString(KEY_SESSION_JSON, null) ?: return null
        return try {
            json.decodeFromString<FirebaseSession>(raw)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun clearAuth() {
        prefs.edit()
            .remove(KEY_SESSION_JSON)
            .remove(KEY_USERNAME)
            .apply()
    }
}
