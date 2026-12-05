package com.towershare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import java.io.IOException

class BluetoothServerService : Service() {

    companion object {
        const val CHANNEL_ID = "towershare_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"

        var isRunning: Boolean = false
            private set
        var isConnected: Boolean = false
            private set
        var connectedDeviceName: String? = null
            private set

        var onStateChanged: ((running: Boolean, connected: Boolean, deviceName: String?) -> Unit)? = null

        private var activeSocket: BluetoothSocket? = null
        private var lastReceivedText: String? = null
        private var lastSentText: String? = null

        /**
         * Envía texto a Windows por Bluetooth (usado por ShareActivity).
         */
        fun sendText(text: String): Boolean {
            val socket = activeSocket ?: return false
            if (!socket.isConnected) return false

            // Anti-eco: evitar enviar si es exactamente lo que acabamos de recibir
            if (text == lastReceivedText) {
                return true
            }

            return try {
                lastSentText = text
                Protocol.sendMessage(socket.outputStream, text)
                true
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var serverSocket: BluetoothServerSocket? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private lateinit var clipboardInjector: ClipboardInjector

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        clipboardInjector = ClipboardInjector(this)
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CloudSessionStore(this).serviceWasRunning = false
            stopServiceInternal()
            return START_NOT_STICKY
        }

        CloudSessionStore(this).serviceWasRunning = true
        startForegroundServiceNotification("Iniciando servicio Bluetooth...")
        isRunning = true
        notifyState()

        serviceScope.launch {
            runServerLoop()
        }

        return START_STICKY
    }

    private fun runServerLoop() {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateNotification("Bluetooth no disponible o desactivado")
            return
        }

        while (isRunning) {
            try {
                updateNotification(getString(R.string.service_listening))
                isConnected = false
                connectedDeviceName = null
                activeSocket = null
                notifyState()

                serverSocket = adapter.listenUsingRfcommWithServiceRecord(
                    Protocol.SERVICE_NAME,
                    Protocol.SERVICE_UUID
                )

                val socket = serverSocket?.accept() ?: break
                serverSocket?.close()

                activeSocket = socket
                isConnected = true
                connectedDeviceName = try {
                    socket.remoteDevice.name ?: "Windows PC"
                } catch (_: SecurityException) {
                    "Windows PC"
                }
                updateNotification(getString(R.string.service_connected, connectedDeviceName))
                notifyState()

                handleClientCommunication(socket)
            } catch (_: IOException) {
                if (isRunning) {
                    try {
                        Thread.sleep(2000)
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try {
                    activeSocket?.close()
                } catch (_: Exception) {
                }
                activeSocket = null
                isConnected = false
                connectedDeviceName = null
                notifyState()
            }
        }
    }

    private fun handleClientCommunication(socket: BluetoothSocket) {
        val inputStream = socket.inputStream
        while (isRunning && socket.isConnected) {
            try {
                val message = Protocol.readMessage(inputStream) ?: break

                if (message == lastSentText) {
                    continue
                }

                lastReceivedText = message
                clipboardInjector.dispatchToClipboard(message)
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun startForegroundServiceNotification(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sendClipboardPendingIntent = PendingIntent.getActivity(
            this,
            102,
            TransparentSendActivity.createIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.service_title))
            .setContentText(statusText)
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
            val mainChannel = NotificationChannel(
                CHANNEL_ID,
                "TowerShare Servicio Bluetooth",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene activa la sincronización de portapapeles con Windows por Bluetooth"
            }
            manager.createNotificationChannel(mainChannel)
        }
    }

    private fun notifyState() {
        CoroutineScope(Dispatchers.Main).launch {
            onStateChanged?.invoke(isRunning, isConnected, connectedDeviceName)
        }
    }

    private fun stopServiceInternal() {
        isRunning = false
        isConnected = false
        connectedDeviceName = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        clipboardInjector.cleanup()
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
