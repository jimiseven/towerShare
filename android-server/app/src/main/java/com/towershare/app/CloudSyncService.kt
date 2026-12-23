package com.towershare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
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
 * Servicio en primer plano para Modo Nube (Firebase Realtime Database SSE).
 * Incluye Watchdog cada 25s, WifiLock de baja latencia, recuperación automática al desbloquear
 * pantalla, reconexión instantánea en cambios Wi-Fi <-> Datos móviles e inyección sin abrir la app.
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
        private var sharedManager: FirebaseSyncManager? = null

        /**
         * Envía texto a la nube (Firebase) de forma asíncrona desde ShareActivity / TransparentSendActivity.
         */
        fun sendTextAsync(appContext: Context, text: String) {
            val mainHandler = Handler(Looper.getMainLooper())
            sharedScope.launch {
                val ok = try {
                    val manager = sharedManager ?: FirebaseSyncManager(appContext).also { sharedManager = it }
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
    private lateinit var syncManager: FirebaseSyncManager
    private lateinit var clipboardInjector: ClipboardInjector
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var activeNetwork: Network? = null
    private var connectJob: Job? = null
    private var watchdogJob: Job? = null

    @Volatile
    private var lastReconnectAttemptMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        clipboardInjector = ClipboardInjector(this)
        syncManager = FirebaseSyncManager(this)
        sharedManager = syncManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CloudSessionStore(this).serviceWasRunning = false
            stopServiceInternal()
            return START_NOT_STICKY
        }

        CloudSessionStore(this).serviceWasRunning = true
        startForegroundServiceNotification("Conectando a Firebase...")
        isRunning = true
        isConnected = false
        statusText = "Conectando a Firebase..."
        notifyState()

        acquireWifiLock()
        registerNetworkCallback()
        registerUnlockReceiver()
        triggerReconnect(force = true)
        startWatchdog()

        return START_STICKY
    }

    @Synchronized
    private fun triggerReconnect(force: Boolean = false) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        if (!force && connectJob?.isActive == true && (now - lastReconnectAttemptMs) < 3000L) {
            return
        }
        lastReconnectAttemptMs = now

        connectJob?.cancel()
        syncManager.disconnectRealtime()
        connectJob = serviceScope.launch {
            while (isActive && isRunning) {
                try {
                    syncManager.connectRealtime(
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
                    if (isRunning && isActive) {
                        delay(1000)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    isConnected = false
                    statusText = formatConnectionError(e)
                    updateNotification(statusText)
                    notifyState()
                    delay(4000)
                }
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            while (isActive && isRunning) {
                delay(25_000)
                if (isRunning && !syncManager.isRealtimeHealthy() && connectJob?.isActive != true) {
                    isConnected = false
                    triggerReconnect(force = false)
                }
            }
        }
    }

    private fun acquireWifiLock() {
        if (wifiLock != null) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        try {
            val lock = wm.createWifiLock(mode, "TowerShare:CloudSyncWifiLock")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun releaseWifiLock() {
        val lock = wifiLock ?: return
        wifiLock = null
        try {
            if (lock.isHeld) {
                lock.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT || !isRunning) return
                serviceScope.launch {
                    if (!syncManager.isRealtimeHealthy()) {
                        triggerReconnect(force = true)
                    } else {
                        syncManager.syncLatestNow { text ->
                            clipboardInjector.dispatchToClipboard(text)
                        }
                    }
                }
            }
        }
        registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
        unlockReceiver = receiver
    }

    private fun unregisterUnlockReceiver() {
        val rx = unlockReceiver ?: return
        unlockReceiver = null
        try {
            unregisterReceiver(rx)
        } catch (_: Exception) {
        }
    }

    private fun formatConnectionError(e: Exception): String {
        val msg = e.message?.trim().orEmpty()
        return when {
            msg.contains("401") || msg.contains("403") || msg.contains("Permission denied", ignoreCase = true) ->
                "Sin permiso Firebase ($msg)"
            msg.contains("404") ->
                "DB URL no encontrada (404)"
            e is IllegalArgumentException ->
                "DB URL inválida. Revisa el formato"
            e is java.net.UnknownHostException ->
                "Sin DNS/Internet hacia Firebase"
            e is javax.net.ssl.SSLException ->
                "Error TLS/Certificado en esta red"
            e is java.net.SocketTimeoutException ->
                "Timeout conectando a Firebase. Reintentando..."
            msg.isNotEmpty() ->
                "Sin conexión: ${msg.take(70)}"
            else ->
                "Sin conexión (${e.javaClass.simpleName}). Reintentando..."
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val switchedNetwork = activeNetwork != null && activeNetwork != network
                activeNetwork = network
                if (isRunning && (switchedNetwork || !syncManager.isRealtimeHealthy())) {
                    triggerReconnect(force = true)
                }
            }

            override fun onLost(network: Network) {
                val lostActive = (activeNetwork == null || activeNetwork == network)
                if (activeNetwork == network) {
                    activeNetwork = null
                }
                if (isRunning && lostActive && cm.activeNetwork == null) {
                    isConnected = false
                    statusText = "Red perdida. Esperando conexión..."
                    updateNotification(statusText)
                    notifyState()
                }
            }
        }

        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            e.printStackTrace()
            try {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, callback)
                networkCallback = callback
            } catch (fallbackEx: Exception) {
                fallbackEx.printStackTrace()
            }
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
                description = "Mantiene activa la sincronización en la nube por Firebase"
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
        watchdogJob?.cancel()
        connectJob?.cancel()
        unregisterNetworkCallback()
        unregisterUnlockReceiver()
        releaseWifiLock()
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
