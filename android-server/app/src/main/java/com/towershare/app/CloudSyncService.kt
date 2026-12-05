package com.towershare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Servicio en primer plano para Modo Nube (Supabase Realtime WebSocket).
 * Mantiene la escucha continua de cambios desde la extensión Chrome 'ts',
 * se reconecta automáticamente ante cambios de red (Wi-Fi <-> Datos móviles)
 * e inyecta el texto al portapapeles usando ClipboardInjector sin abrir la app.
 */
class CloudSyncService : Service() {

    companion object {
        const val CHANNEL_ID = "towershare_cloud_channel"
        const val NOTIFICATION_ID = 1003

        const val ACTION_START = "ACTION_CLOUD_START"
        const val ACTION_STOP = "ACTION_CLOUD_STOP"

        var isRunning: Boolean = false
            private set
        var isConnected: Boolean = false
            private set
        var statusText: String = "Detenido"
            private set

        var onStateChanged: ((running: Boolean, connected: Boolean, message: String) -> Unit)? = null

        private val sharedScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        @Volatile
        private var sharedManager: SupabaseSyncManager? = null

        /**
         * Envía texto a la nube (Supabase) de forma asíncrona desde ShareActivity.
         */
        fun sendTextAsync(appContext: Context, text: String) {
            val mainHandler = Handler(Looper.getMainLooper())
            sharedScope.launch {
                val ok = try {
                    val manager = sharedManager ?: SupabaseSyncManager(appContext).also { sharedManager = it }
                    manager.upsertClipboard(text)
                } catch (e: Exception) {
                    e.printStackTrace()
                    false
                }
                mainHandler.post {
                    val msg = if (ok) {
                        appContext.getString(R.string.toast_sent_to_cloud)
                    } else {
                        appContext.getString(R.string.toast_cloud_error)
                    }
                    Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var syncManager: SupabaseSyncManager
    private lateinit var clipboardInjector: ClipboardInjector
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null
    private var connectJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        clipboardInjector = ClipboardInjector(this)
        syncManager = SupabaseSyncManager(this)
        sharedManager = syncManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CloudSessionStore(this).serviceWasRunning = false
            stopServiceInternal()
            return START_NOT_STICKY
        }

        CloudSessionStore(this).serviceWasRunning = true
        startForegroundServiceNotification("Conectando a la nube (ts)...")
        isRunning = true
        isConnected = false
        statusText = "Conectando a Supabase..."
        notifyState()

        registerNetworkCallback()
        triggerReconnect()

        return START_STICKY
    }

    private fun triggerReconnect() {
        connectJob?.cancel()
        connectJob = serviceScope.launch {
            while (isActive && isRunning) {
                try {
                    syncManager.connectRealtime(
                        scope = this,
                        onTextReceived = { text ->
                            clipboardInjector.dispatchToClipboard(text)
                        },
                        onStatusChanged = { connected, message ->
                            isConnected = connected
                            statusText = message
                            updateNotification(message)
                            notifyState()
                        }
                    )
                    // Si connectRealtime suscribe correctamente, esperamos mientras siga vivo
                    break
                } catch (e: Exception) {
                    e.printStackTrace()
                    isConnected = false
                    statusText = "Sin conexión. Reintentando..."
                    updateNotification(statusText)
                    notifyState()
                    delay(4000)
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val switchedNetwork = activeNetwork != null && activeNetwork != network
                activeNetwork = network
                if (isRunning && (switchedNetwork || !isConnected)) {
                    triggerReconnect()
                }
            }

            override fun onLost(network: Network) {
                if (activeNetwork == network) {
                    activeNetwork = null
                }
                if (isRunning) {
                    isConnected = false
                    statusText = "Red perdida. Esperando conexión..."
                    updateNotification(statusText)
                    notifyState()
                }
            }
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun startForegroundServiceNotification(message: String) {
        val notification = buildNotification(message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun buildNotification(message: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sendClipboardPendingIntent = PendingIntent.getActivity(
            this,
            101,
            TransparentSendActivity.createIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TowerShare Nube (ts)")
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_stat_sync, "📤 Enviar Portapapeles", sendClipboardPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TowerShare Modo Nube",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene activa la sincronización en la nube por Supabase"
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun notifyState() {
        CoroutineScope(Dispatchers.Main).launch {
            onStateChanged?.invoke(isRunning, isConnected, statusText)
        }
    }

    private fun stopServiceInternal() {
        isRunning = false
        isConnected = false
        statusText = "Detenido"
        connectJob?.cancel()
        unregisterNetworkCallback()
        clipboardInjector.cleanup()

        CoroutineScope(Dispatchers.IO).launch {
            syncManager.disconnectRealtime()
        }

        serviceScope.cancel()
        notifyState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopServiceInternal()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
