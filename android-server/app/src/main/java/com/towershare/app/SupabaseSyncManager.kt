package com.towershare.app

import android.content.Context
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.broadcast
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

@Serializable
data class ClipboardSyncRow(
    @SerialName("user_id") val userId: String,
    val content: String,
    @SerialName("source_device") val sourceDevice: String,
    @SerialName("updated_at") val updatedAt: String? = null
)

@Serializable
data class ClipboardBroadcastPayload(
    val content: String,
    @SerialName("source_device") val sourceDevice: String,
    @SerialName("updated_at") val updatedAt: String? = null
)

/**
 * Gestiona la conexión de Supabase (Auth + Postgrest + Realtime Broadcast/DB)
 * usando sesiones persistentes cifradas en CloudSessionStore.
 */
class SupabaseSyncManager(context: Context) {

    val store = CloudSessionStore(context.applicationContext)

    private var client: SupabaseClient? = null
    private var configuredSignature: String? = null
    private var activeChannel: RealtimeChannel? = null
    private var broadcastJob: Job? = null
    private var changeJob: Job? = null
    private var statusJob: Job? = null
    private var realtimeStatusJob: Job? = null

    @Volatile
    var lastReceivedText: String? = null
        private set

    @Volatile
    var lastSentText: String? = null
        private set

    @Volatile
    private var lastProcessedEpochMs: Long = 0L

    private fun getOrCreateClient(): SupabaseClient {
        val url = store.supabaseUrl
        val key = store.supabaseAnonKey
        if (url.isEmpty() || key.isEmpty()) {
            throw IllegalStateException("Falta configurar la URL o Anon Key de Supabase.")
        }

        val sig = "$url|$key"
        val existing = client
        if (existing != null && configuredSignature == sig) {
            return existing
        }

        val created = createSupabaseClient(supabaseUrl = url, supabaseKey = key) {
            httpEngine = OkHttp.create {
                config {
                    pingInterval(15, TimeUnit.SECONDS)
                    retryOnConnectionFailure(true)
                    connectTimeout(8, TimeUnit.SECONDS)
                }
            }
            install(Auth) {
                sessionManager = store
                alwaysAutoRefresh = true
            }
            install(Postgrest)
            install(Realtime)
        }
        client = created
        configuredSignature = sig
        return created
    }

    suspend fun login(url: String, anonKey: String, rawUsername: String, password: String): String {
        store.supabaseUrl = url
        store.supabaseAnonKey = anonKey
        val email = CloudSessionStore.normalizeEmail(rawUsername)

        client = null
        configuredSignature = null

        val supabase = getOrCreateClient()
        supabase.auth.signInWith(Email) {
            this.email = email
            this.password = password
        }

        val user = supabase.auth.currentUserOrNull()
            ?: throw IllegalStateException("No se pudo obtener el usuario tras iniciar sesión.")
        store.username = rawUsername
        return user.id
    }

    suspend fun ensureSessionLoaded(): String? {
        if (!store.hasSupabaseConfig()) return null
        val supabase = getOrCreateClient()
        if (supabase.auth.currentSessionOrNull() == null) {
            supabase.auth.loadFromStorage(autoRefresh = true)
        }
        val activeSession = supabase.auth.currentSessionOrNull()
        if (activeSession != null &&
            activeSession.expiresAt.toEpochMilliseconds() - System.currentTimeMillis() < 120_000L
        ) {
            try {
                supabase.auth.refreshCurrentSession()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return supabase.auth.currentUserOrNull()?.id
    }

    fun isRealtimeHealthy(): Boolean {
        val rtConnected = client?.realtime?.status?.value == Realtime.Status.CONNECTED
        val chSubscribed = activeChannel?.status?.value == RealtimeChannel.Status.SUBSCRIBED
        return rtConnected && chSubscribed
    }

    suspend fun syncLatestNow(onTextReceived: (String) -> Unit) {
        val userId = ensureSessionLoaded() ?: return
        fetchLatestMissedClip(userId, onTextReceived)
    }

    suspend fun logout() {
        disconnectRealtime()
        try {
            client?.auth?.signOut()
        } catch (_: Exception) {
        }
        store.clearAuth()
        client = null
        configuredSignature = null
    }

    suspend fun upsertClipboard(text: String): Boolean {
        val userId = ensureSessionLoaded() ?: return false
        val supabase = getOrCreateClient()

        lastSentText = text
        val nowIso = Instant.now().toString()
        val channel = activeChannel
        val broadcastPayload = ClipboardBroadcastPayload(
            content = text,
            sourceDevice = "android",
            updatedAt = nowIso
        )
        val row = ClipboardSyncRow(
            userId = userId,
            content = text,
            sourceDevice = "android",
            updatedAt = nowIso
        )

        coroutineScope {
            // Vía rápida 1: Broadcast en RAM por WebSocket ya conectado (~30-80ms)
            val broadcastDeferred = async {
                if (channel != null && channel.status.value == RealtimeChannel.Status.SUBSCRIBED) {
                    try {
                        channel.broadcast("clip", broadcastPayload)
                    } catch (_: Exception) {
                    }
                }
            }
            // Vía 2: Persistencia REST de respaldo con el mismo updated_at
            val upsertDeferred = async {
                supabase.from("clipboard_sync").upsert(row) {
                    onConflict = "user_id"
                }
            }
            broadcastDeferred.await()
            upsertDeferred.await()
        }
        return true
    }

    private fun parseEpochMillis(updatedAt: String?): Long? {
        if (updatedAt.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(updatedAt).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(updatedAt).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    @Synchronized
    private fun handleIncomingClip(
        content: String,
        sourceDevice: String,
        updatedAt: String?,
        onTextReceived: (String) -> Unit
    ) {
        if (sourceDevice == "android" || content.isEmpty()) return

        val epochMs = parseEpochMillis(updatedAt)
        if (epochMs != null) {
            if (epochMs < lastProcessedEpochMs) return
            if (epochMs == lastProcessedEpochMs && content == lastReceivedText) return
            lastProcessedEpochMs = epochMs
        } else if (content == lastReceivedText) {
            return
        }

        lastReceivedText = content
        onTextReceived(content)
    }

    suspend fun connectRealtime(
        scope: CoroutineScope,
        onTextReceived: (String) -> Unit,
        onStatusChanged: (connected: Boolean, message: String) -> Unit,
        onConnectionLost: () -> Unit = {}
    ) {
        val userId = ensureSessionLoaded()
            ?: throw IllegalStateException("Sin sesión guardada en Supabase.")
        val supabase = getOrCreateClient()

        disconnectRealtime()

        // Cerrar cualquier socket zombie previo para garantizar que abra con el JWT actualizado
        if (supabase.realtime.status.value != Realtime.Status.DISCONNECTED) {
            try {
                supabase.realtime.disconnect()
            } catch (_: Exception) {
            }
        }

        val channel = supabase.realtime.channel("clipboard-sync-$userId") {
            broadcast {
                receiveOwnBroadcasts = false
                acknowledgeBroadcasts = false
            }
        }
        activeChannel = channel
        var wasSubscribed = false

        // Flujo rápido 1: Broadcast directo en RAM (~30-80ms)
        val broadcastFlow = channel.broadcastFlow<ClipboardBroadcastPayload>("clip")
        broadcastJob = broadcastFlow.onEach { payload ->
            handleIncomingClip(
                content = payload.content,
                sourceDevice = payload.sourceDevice,
                updatedAt = payload.updatedAt,
                onTextReceived = onTextReceived
            )
        }.launchIn(scope)

        // Flujo 2 (respaldo): Cambios WAL en PostgreSQL
        val changeFlow = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "clipboard_sync"
            filter("user_id", FilterOperator.EQ, userId)
        }

        changeJob = changeFlow.onEach { action ->
            val row = when (action) {
                is PostgresAction.Insert -> action.decodeRecord<ClipboardSyncRow>()
                is PostgresAction.Update -> action.decodeRecord<ClipboardSyncRow>()
                else -> null
            } ?: return@onEach

            handleIncomingClip(
                content = row.content,
                sourceDevice = row.sourceDevice,
                updatedAt = row.updatedAt,
                onTextReceived = onTextReceived
            )
        }.launchIn(scope)

        statusJob = channel.status.onEach { status ->
            when (status) {
                RealtimeChannel.Status.SUBSCRIBED -> {
                    wasSubscribed = true
                    onStatusChanged(true, "Conectado en la Nube (${store.username.ifEmpty { "ts" }})")
                }
                RealtimeChannel.Status.SUBSCRIBING -> {
                    onStatusChanged(false, "Conectando con Supabase...")
                }
                RealtimeChannel.Status.UNSUBSCRIBED -> {
                    onStatusChanged(false, "Desconectado de la Nube")
                    if (wasSubscribed) {
                        onConnectionLost()
                    }
                }
                else -> {
                    onStatusChanged(false, "Reconectando en la Nube...")
                }
            }
        }.launchIn(scope)

        realtimeStatusJob = supabase.realtime.status.onEach { rtStatus ->
            if (wasSubscribed && rtStatus == Realtime.Status.DISCONNECTED) {
                onStatusChanged(false, "Reconectando WebSocket...")
                onConnectionLost()
            }
        }.launchIn(scope)

        channel.subscribe(blockUntilSubscribed = true)

        // Sincronizar el último texto si hubo desconexión reciente o envío en los últimos 30s
        fetchLatestMissedClip(userId, onTextReceived)
    }

    private suspend fun fetchLatestMissedClip(
        userId: String,
        onTextReceived: (String) -> Unit
    ) {
        try {
            val supabase = getOrCreateClient()
            val row = supabase.from("clipboard_sync").select {
                filter { eq("user_id", userId) }
            }.decodeSingleOrNull<ClipboardSyncRow>() ?: return

            if (row.sourceDevice == "android" || row.content.isEmpty()) return
            val epochMs = parseEpochMillis(row.updatedAt) ?: return
            val isFreshOnColdStart = lastProcessedEpochMs == 0L && (System.currentTimeMillis() - epochMs) <= 30_000L
            val isNewerSinceReconnect = lastProcessedEpochMs > 0L && epochMs > lastProcessedEpochMs

            if (isNewerSinceReconnect || isFreshOnColdStart) {
                handleIncomingClip(
                    content = row.content,
                    sourceDevice = row.sourceDevice,
                    updatedAt = row.updatedAt,
                    onTextReceived = onTextReceived
                )
            }
        } catch (_: Exception) {
        }
    }

    suspend fun disconnectRealtime() {
        broadcastJob?.cancel()
        changeJob?.cancel()
        statusJob?.cancel()
        realtimeStatusJob?.cancel()
        broadcastJob = null
        changeJob = null
        statusJob = null
        realtimeStatusJob = null

        val ch = activeChannel
        activeChannel = null
        if (ch != null) {
            try {
                ch.unsubscribe()
                client?.realtime?.removeChannel(ch)
            } catch (_: Exception) {
            }
        }
    }
}
