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
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.decodeRecord
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class ClipboardSyncRow(
    @SerialName("user_id") val userId: String,
    val content: String,
    @SerialName("source_device") val sourceDevice: String,
    @SerialName("updated_at") val updatedAt: String? = null
)

/**
 * Gestiona la conexión de Supabase (Auth + Postgrest + Realtime WebSocket)
 * usando sesiones persistentes cifradas en CloudSessionStore.
 */
class SupabaseSyncManager(context: Context) {

    val store = CloudSessionStore(context.applicationContext)

    private var client: SupabaseClient? = null
    private var configuredSignature: String? = null
    private var activeChannel: RealtimeChannel? = null
    private var changeJob: Job? = null
    private var statusJob: Job? = null

    @Volatile
    var lastReceivedText: String? = null
        private set

    @Volatile
    var lastSentText: String? = null
        private set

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
            httpEngine = OkHttp.create()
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

        // Reiniciar cliente si cambió la URL/Key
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
        if (supabase.auth.currentUserOrNull() == null) {
            supabase.auth.loadFromStorage(autoRefresh = true)
        }
        return supabase.auth.currentUserOrNull()?.id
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
        if (text == lastReceivedText) {
            return true
        }
        val userId = ensureSessionLoaded() ?: return false
        val supabase = getOrCreateClient()

        lastSentText = text
        val row = ClipboardSyncRow(
            userId = userId,
            content = text,
            sourceDevice = "android",
            updatedAt = Instant.now().toString()
        )
        supabase.from("clipboard_sync").upsert(row) {
            onConflict = "user_id"
        }
        return true
    }

    suspend fun connectRealtime(
        scope: CoroutineScope,
        onTextReceived: (String) -> Unit,
        onStatusChanged: (connected: Boolean, message: String) -> Unit
    ) {
        val userId = ensureSessionLoaded()
            ?: throw IllegalStateException("Sin sesión guardada en Supabase.")
        val supabase = getOrCreateClient()

        disconnectRealtime()

        val channel = supabase.realtime.channel("clipboard-sync-$userId")
        activeChannel = channel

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

            if (row.sourceDevice == "android") return@onEach
            if (row.content.isEmpty() || row.content == lastSentText || row.content == lastReceivedText) {
                return@onEach
            }

            lastReceivedText = row.content
            onTextReceived(row.content)
        }.launchIn(scope)

        statusJob = channel.status.onEach { status ->
            when (status) {
                RealtimeChannel.Status.SUBSCRIBED -> {
                    onStatusChanged(true, "Conectado en la Nube (${store.username.ifEmpty { "ts" }})")
                }
                RealtimeChannel.Status.SUBSCRIBING -> {
                    onStatusChanged(false, "Conectando con Supabase...")
                }
                RealtimeChannel.Status.UNSUBSCRIBED -> {
                    onStatusChanged(false, "Desconectado de la Nube")
                }
                else -> {
                    onStatusChanged(false, "Reconectando en la Nube...")
                }
            }
        }.launchIn(scope)

        channel.subscribe(blockUntilSubscribed = true)
    }

    suspend fun disconnectRealtime() {
        changeJob?.cancel()
        statusJob?.cancel()
        changeJob = null
        statusJob = null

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
