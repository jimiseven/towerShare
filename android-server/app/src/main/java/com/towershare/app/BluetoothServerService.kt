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
        const val EXTRA_BT_MODE = "EXTRA_BT_MODE"

        var isRunning: Boolean = false
            private set
        var isConnected: Boolean = false
            private set
        var connectedDeviceName: String? = null
            private set
        var activeBtMode: String = CloudSessionStore.MODE_BT_WINDOWS
            private set

        var onStateChanged: ((running: Boolean, connected: Boolean, deviceName: String?) -> Unit)? = null

        private var activeSocket: BluetoothSocket? = null
        private var activeBleServer: BleClipboardServer? = null
        private var lastReceivedText: String? = null
        private var lastReceivedAt: Long = 0L
        private var lastSentText: String? = null
        private var lastSentAt: Long = 0L

        /**
         * Envía texto a Windows / Chrome por Bluetooth (RFCOMM o BLE GATT).
         */
        fun sendText(text: String): Boolean {
            val now = System.currentTimeMillis()
            // Anti-eco breve: evitar reenviar si acaba de recibirse hace <1.5s
            if (text == lastReceivedText && (now - lastReceivedAt) < 1500L) {
                return true
            }

            if (activeBtMode == CloudSessionStore.MODE_BT_CHROME) {
                val ble = activeBleServer ?: return false
                if (!ble.isConnected) return false
                lastSentText = text
                lastSentAt = now
                return ble.sendText(text)
            }

            val socket = activeSocket ?: return false
            if (!socket.isConnected) return false

            return try {
                lastSentText = text
                lastSentAt = now
                Protocol.sendMessage(socket.outputStream, text)
                true
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var serverJob: Job? = null
    private var loopGeneration: Long = 0L
    private var serverSocket: BluetoothServerSocket? = null
    private var bleServer: BleClipboardServer? = null
    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private lateinit var clipboardInjector: ClipboardInjector

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        clipboardInjector = ClipboardInjector(this)
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothManager = manager
        bluetoothAdapter = manager.adapter
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CloudSessionStore(this).serviceWasRunning = false
            stopServiceInternal()
            return START_NOT_STICKY
        }

        val store = CloudSessionStore(this)
        val requestedMode = intent?.getStringExtra(EXTRA_BT_MODE)
            ?.takeIf { store.isBluetoothMode(it) }
            ?: if (store.isBluetoothMode(store.syncMode)) store.syncMode else CloudSessionStore.MODE_BT_WINDOWS

        store.serviceWasRunning = true

        // Si ya estaba corriendo en el mismo perfil, no reiniciar el socket activo
        if (isRunning && activeBtMode == requestedMode && serverJob?.isActive == true) {
            return START_STICKY
        }

        // Si cambió entre Windows BT y Chrome BT, cerrar sockets previos y esperar que libere SDP
        val previousJob = if (isRunning) {
            closeActiveSockets()
            serverJob
        } else {
            null
        }

        val gen = ++loopGeneration
        activeBtMode = requestedMode
        val initStatus = if (requestedMode == CloudSessionStore.MODE_BT_CHROME) {
            "Iniciando BLE GATT (Chrome Notas)..."
        } else {
            "Iniciando Bluetooth (App Windows)..."
        }
        startForegroundServiceNotification(initStatus)
        isRunning = true
        notifyState()

        serverJob = serviceScope.launch {
            previousJob?.cancelAndJoin()
            if (requestedMode == CloudSessionStore.MODE_BT_CHROME) {
                runBleServerLoop(gen)
            } else {
                runServerLoop(requestedMode, gen)
            }
        }

        return START_STICKY
    }

    private fun closeActiveSockets() {
        try {
            bleServer?.stop()
        } catch (_: Exception) {
        }
        bleServer = null
        activeBleServer = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
        isConnected = false
        connectedDeviceName = null
    }

    private suspend fun runBleServerLoop(gen: Long) {
        val manager = bluetoothManager
        if (manager == null) {
            updateNotification("Bluetooth no disponible")
            return
        }

        while (isRunning && loopGeneration == gen && activeBtMode == CloudSessionStore.MODE_BT_CHROME) {
            val adapter = bluetoothAdapter
            if (adapter == null || !adapter.isEnabled) {
                updateNotification("Bluetooth desactivado — esperando que lo actives...")
                delay(3000)
                continue
            }

            val server = BleClipboardServer(
                context = this,
                bluetoothManager = manager,
                onConnectionChanged = { connected, name ->
                    if (loopGeneration != gen) return@BleClipboardServer
                    isConnected = connected
                    connectedDeviceName = if (connected) name else null
                    val msg = if (connected) {
                        getString(R.string.service_connected, name ?: "Chrome Notas")
                    } else {
                        getString(R.string.service_listening_chrome)
                    }
                    updateNotification(msg)
                    notifyState()
                },
                onTextReceived = { message ->
                    val now = System.currentTimeMillis()
                    if (message == lastSentText && (now - lastSentAt) < 1500L) {
                        return@BleClipboardServer
                    }
                    lastReceivedText = message
                    lastReceivedAt = now
                    clipboardInjector.dispatchToClipboard(message)
                },
                onStatusMessage = { status ->
                    if (loopGeneration == gen && isRunning) {
                        updateNotification(status)
                    }
                }
            )

            bleServer = server
            activeBleServer = server
            val started = server.start()
            if (!started) {
                bleServer = null
                if (activeBleServer === server) activeBleServer = null
                delay(3000)
                continue
            }

            try {
                // Mantener activo hasta cancelación o apagado de Bluetooth
                while (isRunning && loopGeneration == gen && activeBtMode == CloudSessionStore.MODE_BT_CHROME) {
                    if (bluetoothAdapter?.isEnabled != true) {
                        break
                    }
                    delay(2000)
                }
            } finally {
                server.stop()
                if (bleServer === server) bleServer = null
                if (activeBleServer === server) activeBleServer = null
                if (loopGeneration == gen) {
                    isConnected = false
                    connectedDeviceName = null
                    notifyState()
                }
            }
        }
    }

    private suspend fun runServerLoop(mode: String, gen: Long) {
        val listeningText = if (mode == CloudSessionStore.MODE_BT_CHROME) {
            getString(R.string.service_listening_chrome)
        } else {
            getString(R.string.service_listening)
        }
        val serviceName = Protocol.serviceNameForMode(mode)
        val serviceUuid = Protocol.uuidForMode(mode)

        while (isRunning && loopGeneration == gen && activeBtMode == mode) {
            val adapter = bluetoothAdapter
            if (adapter == null || !adapter.isEnabled) {
                updateNotification("Bluetooth desactivado — esperando que lo actives...")
                delay(3000)
                continue
            }

            var localServer: BluetoothServerSocket? = null
            var localSocket: BluetoothSocket? = null
            try {
                updateNotification(listeningText)
                isConnected = false
                connectedDeviceName = null
                activeSocket = null
                notifyState()

                localServer = adapter.listenUsingRfcommWithServiceRecord(
                    serviceName,
                    serviceUuid
                )
                serverSocket = localServer

                localSocket = localServer.accept()
                try {
                    localServer.close()
                } catch (_: Exception) {
                }
                if (serverSocket === localServer) {
                    serverSocket = null
                }

                if (localSocket == null || !isRunning || loopGeneration != gen) {
                    try {
                        localSocket?.close()
                    } catch (_: Exception) {
                    }
                    break
                }

                activeSocket = localSocket
                isConnected = true
                connectedDeviceName = try {
                    localSocket.remoteDevice.name ?: if (mode == CloudSessionStore.MODE_BT_CHROME) "Chrome Notas" else "Windows PC"
                } catch (_: SecurityException) {
                    if (mode == CloudSessionStore.MODE_BT_CHROME) "Chrome Notas" else "Windows PC"
                }
                updateNotification(getString(R.string.service_connected, connectedDeviceName))
                notifyState()

                handleClientCommunication(localSocket, mode, gen)
            } catch (_: IOException) {
                if (isRunning && loopGeneration == gen && activeBtMode == mode) {
                    delay(1500)
                }
            } finally {
                try {
                    localServer?.close()
                } catch (_: Exception) {
                }
                if (serverSocket === localServer) {
                    serverSocket = null
                }
                try {
                    localSocket?.close()
                } catch (_: Exception) {
                }
                if (loopGeneration == gen) {
                    if (activeSocket === localSocket) {
                        activeSocket = null
                    }
                    isConnected = false
                    connectedDeviceName = null
                    notifyState()
                }
            }
        }
    }

    private fun handleClientCommunication(socket: BluetoothSocket, mode: String, gen: Long) {
        val inputStream = socket.inputStream
        while (isRunning && loopGeneration == gen && activeBtMode == mode && socket.isConnected) {
            try {
                val message = Protocol.readMessage(inputStream) ?: break

                val now = System.currentTimeMillis()
                if (message == lastSentText && (now - lastSentAt) < 1500L) {
                    continue
                }

                lastReceivedText = message
                lastReceivedAt = now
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
        loopGeneration++
        isRunning = false
        isConnected = false
        connectedDeviceName = null
        try {
            bleServer?.stop()
        } catch (_: Exception) {
        }
        bleServer = null
        activeBleServer = null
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
