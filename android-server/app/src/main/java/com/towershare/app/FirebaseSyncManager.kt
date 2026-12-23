package com.towershare.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

/**
 * Gestor de sincronización en tiempo real usando Firebase Auth REST +
 * Firebase Realtime Database (PUT REST + Server-Sent Events SSE).
 */
class FirebaseSyncManager(context: Context) {

    val store = CloudSessionStore(context.applicationContext)

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val restClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val sseClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(50, TimeUnit.SECONDS) // Firebase envía keep-alive cada 30s
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var sseCall: Call? = null

    @Volatile
    private var isStreamHealthy: Boolean = false

    @Volatile
    private var lastActivityMs: Long = 0L

    @Volatile
    var lastReceivedText: String? = null
        private set

    @Volatile
    var lastSentText: String? = null
        private set

    @Volatile
    private var lastProcessedEpochMs: Long = 0L

    private var currentContent: String = ""
    private var currentSourceDevice: String = ""
    private var currentUpdatedAt: JsonElement? = null

    private fun extractFirebaseError(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        return try {
            val el = json.parseToJsonElement(rawBody) as? JsonObject ?: return null
            val err = el["error"] ?: return null
            when (err) {
                is JsonPrimitive -> err.content
                is JsonObject -> err["message"]?.jsonPrimitive?.content
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun login(dbUrl: String, apiKey: String, rawUsername: String, password: String): String {
        val cleanUrl = CloudSessionStore.normalizeDbUrl(dbUrl)
        val cleanKey = apiKey.trim()
        require(cleanUrl.isNotEmpty() && cleanKey.isNotEmpty()) {
            "Configura la URL de Firebase Database y el Web API Key."
        }
        require(!cleanUrl.contains("console.firebase.google.com", ignoreCase = true)) {
            "Usa la URL de Realtime Database (*.firebaseio.com o *.firebasedatabase.app), no la de la consola."
        }

        val email = CloudSessionStore.normalizeEmail(rawUsername)
        val bodyJson = buildJsonObject {
            put("email", email)
            put("password", password)
            put("returnSecureToken", true)
        }.toString()

        val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
        val req = Request.Builder()
            .url("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=$encodedKey")
            .post(bodyJson.toRequestBody(jsonMedia))
            .build()

        restClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val root = try {
                json.parseToJsonElement(raw).jsonObject
            } catch (_: Exception) {
                null
            }

            if (!resp.isSuccessful) {
                val errMsg = root?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.content
                    ?: "HTTP ${resp.code}"
                throw IllegalStateException(errMsg)
            }

            val idToken = root?.get("idToken")?.jsonPrimitive?.content.orEmpty()
            val refreshToken = root?.get("refreshToken")?.jsonPrimitive?.content.orEmpty()
            val localId = root?.get("localId")?.jsonPrimitive?.content.orEmpty()
            val expiresIn = root?.get("expiresIn")?.jsonPrimitive?.longOrNull ?: 3600L

            if (idToken.isEmpty() || localId.isEmpty()) {
                throw IllegalStateException("Respuesta inválida de Firebase Auth.")
            }

            // Verificar que la Realtime Database URL sea alcanzable y las Rules permitan acceso al usuario
            val encodedUid = URLEncoder.encode(localId, "UTF-8")
            val encodedToken = URLEncoder.encode(idToken, "UTF-8")
            val probeReq = Request.Builder()
                .url("$cleanUrl/clips/$encodedUid.json?auth=$encodedToken&shallow=true")
                .get()
                .build()
            restClient.newCall(probeReq).execute().use { probeResp ->
                val probeBody = probeResp.body?.string().orEmpty()
                if (!probeResp.isSuccessful) {
                    val fbErr = extractFirebaseError(probeBody)
                    val detail = when (probeResp.code) {
                        401, 403 -> "Permiso denegado en Firebase Rules (${probeResp.code}${fbErr?.let { ": $it" } ?: ""}). Publica firebase/database.rules.json."
                        404 -> "Base de datos no encontrada (404). Revisa tu Firebase DB URL."
                        else -> "Error RTDB HTTP ${probeResp.code}${fbErr?.let { ": $it" } ?: ""}"
                    }
                    throw IllegalStateException(detail)
                }
            }

            store.firebaseDbUrl = cleanUrl
            store.firebaseApiKey = cleanKey
            store.username = rawUsername
            store.saveSession(
                FirebaseSession(
                    idToken = idToken,
                    refreshToken = refreshToken,
                    localId = localId,
                    expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                )
            )
            return localId
        }
    }

    fun logout() {
        disconnectRealtime()
        store.clearAuth()
    }

    private fun refreshSessionLocked(session: FirebaseSession): FirebaseSession? {
        val apiKey = store.firebaseApiKey
        if (apiKey.isEmpty() || session.refreshToken.isEmpty()) return null

        return try {
            val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", session.refreshToken)
                .build()

            val req = Request.Builder()
                .url("https://securetoken.googleapis.com/v1/token?key=$encodedKey")
                .post(form)
                .build()

            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(raw).jsonObject
                val idToken = root["id_token"]?.jsonPrimitive?.content ?: return null
                val refreshToken = root["refresh_token"]?.jsonPrimitive?.content ?: session.refreshToken
                val localId = root["user_id"]?.jsonPrimitive?.content ?: session.localId
                val expiresIn = root["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L

                FirebaseSession(
                    idToken = idToken,
                    refreshToken = refreshToken,
                    localId = localId,
                    expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                ).also { store.saveSession(it) }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    @Synchronized
    fun ensureValidSession(forceRefresh: Boolean = false): FirebaseSession? {
        if (!store.hasCloudConfig()) return null
        val current = store.loadSession() ?: return null
        val nearExpiry = (current.expiresAtMs - System.currentTimeMillis()) < 300_000L
        return if (forceRefresh || nearExpiry) {
            refreshSessionLocked(current) ?: current
        } else {
            current
        }
    }

    fun upsertClipboard(text: String): Boolean {
        val dbUrl = store.firebaseDbUrl
        if (dbUrl.isEmpty() || text.isEmpty()) return false
        var session = ensureValidSession() ?: return false

        lastSentText = text
        val nowMs = System.currentTimeMillis()
        val bodyJson = buildJsonObject {
            put("content", text)
            put("source_device", "android")
            put("updated_at", nowMs)
        }.toString()

        fun executePut(activeSession: FirebaseSession): Int {
            val encodedUid = URLEncoder.encode(activeSession.localId, "UTF-8")
            val encodedToken = URLEncoder.encode(activeSession.idToken, "UTF-8")
            val req = Request.Builder()
                .url("$dbUrl/clips/$encodedUid.json?auth=$encodedToken&print=silent")
                .put(bodyJson.toRequestBody(jsonMedia))
                .build()
            restClient.newCall(req).execute().use { resp ->
                return resp.code
            }
        }

        return try {
            var code = executePut(session)
            if (code == 401 || code == 403) {
                session = ensureValidSession(forceRefresh = true) ?: return false
                code = executePut(session)
            }
            code in 200..299
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun isRealtimeHealthy(): Boolean {
        return isStreamHealthy && (System.currentTimeMillis() - lastActivityMs) < 75_000L
    }

    fun syncLatestNow(onTextReceived: (String) -> Unit) {
        val dbUrl = store.firebaseDbUrl
        val session = ensureValidSession() ?: return
        if (dbUrl.isEmpty()) return

        try {
            val encodedUid = URLEncoder.encode(session.localId, "UTF-8")
            val encodedToken = URLEncoder.encode(session.idToken, "UTF-8")
            val req = Request.Builder()
                .url("$dbUrl/clips/$encodedUid.json?auth=$encodedToken")
                .get()
                .build()

            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val raw = resp.body?.string().orEmpty()
                if (raw.isEmpty() || raw == "null") return
                val obj = json.parseToJsonElement(raw) as? JsonObject ?: return
                applySnapshotObject(obj, onlyIfNewer = true, onTextReceived = onTextReceived)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun connectRealtime(
        onTextReceived: (String) -> Unit,
        onStatusChanged: (connected: Boolean, message: String) -> Unit,
        onConnectionLost: () -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val dbUrl = store.firebaseDbUrl
        val session = ensureValidSession()
            ?: throw IllegalStateException("Sin sesión guardada en Firebase.")
        if (dbUrl.isEmpty()) {
            throw IllegalStateException("Falta configurar la URL de Firebase.")
        }

        disconnectRealtime()
        onStatusChanged(false, "Conectando con Firebase...")

        val encodedUid = URLEncoder.encode(session.localId, "UTF-8")
        val encodedToken = URLEncoder.encode(session.idToken, "UTF-8")
        val req = Request.Builder()
            .url("$dbUrl/clips/$encodedUid.json?auth=$encodedToken")
            .header("Accept", "text/event-stream")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        val call = sseClient.newCall(req)
        sseCall = call

        var shouldNotifyLost = false
        try {
            call.execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    val errText = extractFirebaseError(resp.body?.string().orEmpty())
                    val refreshed = ensureValidSession(forceRefresh = true)
                    val prefix = if (errText != null) "Firebase ${resp.code} ($errText)" else "Firebase ${resp.code} (Token/Rules)"
                    if (refreshed == null) {
                        throw IOException("$prefix - vuelve a iniciar sesión")
                    }
                    throw IOException(prefix)
                }
                if (!resp.isSuccessful) {
                    val errText = extractFirebaseError(resp.body?.string().orEmpty())
                    throw IOException("HTTP ${resp.code}${errText?.let { ": $it" } ?: " conectando SSE"}")
                }

                val source = resp.body?.source() ?: throw IOException("Stream vacío")
                isStreamHealthy = true
                lastActivityMs = System.currentTimeMillis()
                onStatusChanged(true, "Conectado en Firebase (${store.username.ifEmpty { "ts" }})")

                var isInitialPut = true
                var eventName = "message"
                val dataBuilder = StringBuilder()

                while (!call.isCanceled()) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (dataBuilder.isNotEmpty() || eventName == "keep-alive") {
                            val dataStr = dataBuilder.toString().trim()
                            dataBuilder.setLength(0)

                            when (eventName) {
                                "keep-alive" -> {
                                    lastActivityMs = System.currentTimeMillis()
                                }
                                "put" -> {
                                    lastActivityMs = System.currentTimeMillis()
                                    handlePutEvent(dataStr, isInitialPut, onTextReceived)
                                    isInitialPut = false
                                }
                                "patch" -> {
                                    lastActivityMs = System.currentTimeMillis()
                                    handlePatchEvent(dataStr, onTextReceived)
                                }
                                "auth_revoked" -> {
                                    ensureValidSession(forceRefresh = true)
                                    shouldNotifyLost = true
                                    break
                                }
                                "cancel" -> {
                                    shouldNotifyLost = true
                                    break
                                }
                            }
                            eventName = "message"
                        }
                        continue
                    }

                    if (line.startsWith("event:")) {
                        eventName = line.substringAfter("event:").trim()
                    } else if (line.startsWith("data:")) {
                        if (dataBuilder.isNotEmpty()) dataBuilder.append('\n')
                        dataBuilder.append(line.substringAfter("data:").trimStart())
                    }
                }

                if (!call.isCanceled()) {
                    shouldNotifyLost = true
                }
            }
        } catch (e: Exception) {
            if (sseCall === call) {
                isStreamHealthy = false
            }
            if (call.isCanceled()) {
                return@withContext
            }
            throw e
        } finally {
            if (sseCall === call) {
                isStreamHealthy = false
                sseCall = null
            }
        }

        if (!call.isCanceled() && shouldNotifyLost) {
            onStatusChanged(false, "Reconectando Firebase...")
            onConnectionLost()
        }
    }

    private fun handlePutEvent(
        rawJson: String,
        isInitialPut: Boolean,
        onTextReceived: (String) -> Unit
    ) {
        if (rawJson.isEmpty() || rawJson == "null") return
        try {
            val wrapper = json.parseToJsonElement(rawJson) as? JsonObject ?: return
            val path = wrapper["path"]?.jsonPrimitive?.content ?: "/"
            val dataEl = wrapper["data"] ?: return

            if (path == "/") {
                val obj = dataEl as? JsonObject ?: return
                currentContent = obj["content"]?.jsonPrimitive?.content.orEmpty()
                currentSourceDevice = obj["source_device"]?.jsonPrimitive?.content.orEmpty()
                currentUpdatedAt = obj["updated_at"]
                applyClipValues(
                    content = currentContent,
                    sourceDevice = currentSourceDevice,
                    updatedAtEl = currentUpdatedAt,
                    isColdOrReconnect = isInitialPut,
                    onTextReceived = onTextReceived
                )
            } else {
                updateSingleKey(path.trimStart('/'), dataEl)
                applyClipValues(
                    content = currentContent,
                    sourceDevice = currentSourceDevice,
                    updatedAtEl = currentUpdatedAt,
                    isColdOrReconnect = false,
                    onTextReceived = onTextReceived
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun handlePatchEvent(rawJson: String, onTextReceived: (String) -> Unit) {
        if (rawJson.isEmpty() || rawJson == "null") return
        try {
            val wrapper = json.parseToJsonElement(rawJson) as? JsonObject ?: return
            val dataObj = wrapper["data"] as? JsonObject ?: return
            applySnapshotObject(dataObj, onlyIfNewer = false, onTextReceived = onTextReceived)
        } catch (_: Exception) {
        }
    }

    private fun applySnapshotObject(
        obj: JsonObject,
        onlyIfNewer: Boolean,
        onTextReceived: (String) -> Unit
    ) {
        obj["content"]?.let { currentContent = (it as? JsonPrimitive)?.content.orEmpty() }
        obj["source_device"]?.let { currentSourceDevice = (it as? JsonPrimitive)?.content.orEmpty() }
        obj["updated_at"]?.let { currentUpdatedAt = it }

        applyClipValues(
            content = currentContent,
            sourceDevice = currentSourceDevice,
            updatedAtEl = currentUpdatedAt,
            isColdOrReconnect = onlyIfNewer,
            onTextReceived = onTextReceived
        )
    }

    private fun updateSingleKey(key: String, value: JsonElement) {
        when (key) {
            "content" -> currentContent = (value as? JsonPrimitive)?.content.orEmpty()
            "source_device" -> currentSourceDevice = (value as? JsonPrimitive)?.content.orEmpty()
            "updated_at" -> currentUpdatedAt = value
        }
    }

    private fun parseEpochMillis(el: JsonElement?): Long? {
        val prim = el as? JsonPrimitive ?: return null
        prim.longOrNull?.let { return it }
        val raw = prim.content.trim()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { return it }
        return try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(raw).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    @Synchronized
    private fun applyClipValues(
        content: String,
        sourceDevice: String,
        updatedAtEl: JsonElement?,
        isColdOrReconnect: Boolean,
        onTextReceived: (String) -> Unit
    ) {
        if (sourceDevice == "android" || content.isEmpty()) return

        val epochMs = parseEpochMillis(updatedAtEl)
        if (isColdOrReconnect) {
            if (epochMs == null) return
            val isFreshColdStart = lastProcessedEpochMs == 0L && (System.currentTimeMillis() - epochMs) <= 30_000L
            val isNewerReconnect = lastProcessedEpochMs > 0L && epochMs > lastProcessedEpochMs
            if (!isFreshColdStart && !isNewerReconnect) {
                if (epochMs > lastProcessedEpochMs) lastProcessedEpochMs = epochMs
                return
            }
            lastProcessedEpochMs = epochMs
        } else if (epochMs != null) {
            if (epochMs < lastProcessedEpochMs) return
            if (epochMs == lastProcessedEpochMs && content == lastReceivedText) return
            lastProcessedEpochMs = epochMs
        } else if (content == lastReceivedText) {
            return
        }

        lastReceivedText = content
        onTextReceived(content)
    }

    fun disconnectRealtime() {
        isStreamHealthy = false
        try {
            sseCall?.cancel()
        } catch (_: Exception) {
        }
        sseCall = null
    }
}
