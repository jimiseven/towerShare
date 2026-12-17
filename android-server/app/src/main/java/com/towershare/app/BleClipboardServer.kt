package com.towershare.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Servidor BLE GATT (Peripheral) para sincronizar directamente con Chrome (Web Bluetooth)
 * sin crear puertos COM virtuales ni depender de caché SDP clásica de Windows.
 */
@SuppressLint("MissingPermission")
class BleClipboardServer(
    private val context: Context,
    private val bluetoothManager: BluetoothManager,
    private val onConnectionChanged: (connected: Boolean, deviceName: String?) -> Unit,
    private val onTextReceived: (String) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {

    companion object {
        private const val MAX_FRAME_BYTES = 10 * 1024 * 1024
        private const val DEFAULT_CHUNK_BYTES = 20
        private const val MAX_NOTIFY_CHUNK_BYTES = 500
        private const val LOW_LATENCY_WINDOW_MS = 20_000L
    }

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastIncludeDeviceNameInScanResp = true

    private val downgradeAdvertiseRunnable = Runnable {
        if (!stopped && connectedDevice == null && isAdvertising) {
            stopAdvertisingInternal()
            startAdvertisingInternal(
                includeDeviceNameInScanResp = lastIncludeDeviceNameInScanResp,
                lowLatency = false
            )
        }
    }

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var isSubscribed: Boolean = false

    @Volatile
    private var isAdvertising: Boolean = false

    @Volatile
    private var stopped: Boolean = false

    private val deviceMtu = ConcurrentHashMap<String, Int>()
    private val preparedWrites = ConcurrentHashMap<String, ByteArrayOutputStream>()

    private val rxLock = Any()
    private var rxBuffer = ByteArray(0)

    private val txLock = Any()
    private val txQueue = ConcurrentLinkedQueue<ByteArray>()
    private var txInFlight = false

    val isConnected: Boolean
        get() = connectedDevice != null

    val currentDeviceName: String?
        get() = connectedDevice?.let { safeDeviceName(it) }

    fun start(): Boolean {
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            onStatusMessage("Bluetooth desactivado — esperando que lo actives...")
            return false
        }

        val leAdvertiser = adapter.bluetoothLeAdvertiser
        if (leAdvertiser == null) {
            onStatusMessage("Este dispositivo no soporta modo periférico BLE")
            return false
        }

        stopped = false
        advertiser = leAdvertiser

        val server = try {
            bluetoothManager.openGattServer(context, gattCallback)
        } catch (se: SecurityException) {
            onStatusMessage("Faltan permisos Bluetooth (Conectar/Anunciar)")
            return false
        }

        if (server == null) {
            onStatusMessage("No se pudo iniciar servidor BLE GATT")
            return false
        }

        gattServer = server

        val service = BluetoothGattService(
            Protocol.CHROME_BLE_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val rxChar = BluetoothGattCharacteristic(
            Protocol.CHROME_BLE_RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val txChar = BluetoothGattCharacteristic(
            Protocol.CHROME_BLE_TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )

        val cccd = BluetoothGattDescriptor(
            Protocol.BLE_CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        txChar.addDescriptor(cccd)
        txCharacteristic = txChar

        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)

        val added = server.addService(service)
        if (!added) {
            stop()
            onStatusMessage("Error registrando servicio BLE GATT")
            return false
        }

        startAdvertisingInternal(includeDeviceNameInScanResp = true)
        return true
    }

    fun sendText(text: String): Boolean {
        val device = connectedDevice ?: return false
        val txChar = txCharacteristic ?: return false
        val server = gattServer ?: return false
        if (!isSubscribed) return false

        val frame = Protocol.encodeFrame(text)
        val mtu = deviceMtu[device.address] ?: 23
        val maxChunk = (mtu - 3).coerceIn(DEFAULT_CHUNK_BYTES, MAX_NOTIFY_CHUNK_BYTES)

        synchronized(txLock) {
            var offset = 0
            while (offset < frame.size) {
                val end = minOf(offset + maxChunk, frame.size)
                txQueue.add(frame.copyOfRange(offset, end))
                offset = end
            }
            if (!txInFlight) {
                drainNextTxChunkLocked(server, device, txChar)
            }
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun drainNextTxChunkLocked(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        txChar: BluetoothGattCharacteristic
    ) {
        val next = txQueue.poll()
        if (next == null) {
            txInFlight = false
            return
        }

        txInFlight = true
        val sent = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val code = server.notifyCharacteristicChanged(device, txChar, false, next)
                code == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                txChar.value = next
                server.notifyCharacteristicChanged(device, txChar, false)
            }
        } catch (_: Exception) {
            false
        }

        if (!sent) {
            txQueue.clear()
            txInFlight = false
        }
    }

    private fun startAdvertisingInternal(
        includeDeviceNameInScanResp: Boolean,
        lowLatency: Boolean = true
    ) {
        if (stopped || isAdvertising) return
        val leAdv = advertiser ?: return
        lastIncludeDeviceNameInScanResp = includeDeviceNameInScanResp

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (lowLatency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                else AdvertiseSettings.ADVERTISE_MODE_BALANCED
            )
            .setTxPowerLevel(
                if (lowLatency) AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
                else AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
            )
            .setConnectable(true)
            .setTimeout(0)
            .build()

        // Paquete principal solo con UUID (21 bytes <= límite BLE de 31 bytes)
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(Protocol.CHROME_BLE_SERVICE_UUID))
            .build()

        val scanResponse = if (includeDeviceNameInScanResp) {
            AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()
        } else {
            null
        }

        try {
            if (scanResponse != null) {
                leAdv.startAdvertising(settings, advertiseData, scanResponse, advertiseCallback)
            } else {
                leAdv.startAdvertising(settings, advertiseData, advertiseCallback)
            }
            mainHandler.removeCallbacks(downgradeAdvertiseRunnable)
            if (lowLatency) {
                mainHandler.postDelayed(downgradeAdvertiseRunnable, LOW_LATENCY_WINDOW_MS)
            }
        } catch (_: SecurityException) {
            onStatusMessage("Sin permiso BLUETOOTH_ADVERTISE")
        }
    }

    private fun stopAdvertisingInternal() {
        mainHandler.removeCallbacks(downgradeAdvertiseRunnable)
        isAdvertising = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        stopped = true
        stopAdvertisingInternal()
        connectedDevice = null
        isSubscribed = false
        deviceMtu.clear()
        preparedWrites.clear()
        synchronized(txLock) {
            txQueue.clear()
            txInFlight = false
        }
        synchronized(rxLock) {
            rxBuffer = ByteArray(0)
        }
        try {
            gattServer?.clearServices()
        } catch (_: Exception) {
        }
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        txCharacteristic = null
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            if (connectedDevice == null) {
                onStatusMessage("BLE listo: pulsa 'Conectar' en Chrome (Notas)")
            }
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && !stopped) {
                startAdvertisingInternal(includeDeviceNameInScanResp = false)
            } else if (!stopped) {
                onStatusMessage("Error iniciando anuncio BLE ($errorCode)")
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (stopped) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mainHandler.removeCallbacks(downgradeAdvertiseRunnable)
                connectedDevice = device
                isSubscribed = false
                synchronized(rxLock) {
                    rxBuffer = ByteArray(0)
                }
                val name = safeDeviceName(device)
                onConnectionChanged(true, name)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedDevice?.address == device.address) {
                    connectedDevice = null
                    isSubscribed = false
                    synchronized(txLock) {
                        txQueue.clear()
                        txInFlight = false
                    }
                    synchronized(rxLock) {
                        rxBuffer = ByteArray(0)
                    }
                    onConnectionChanged(false, null)
                    // Reanudar anuncio BLE para reconexión instantánea
                    if (!stopped) {
                        stopAdvertisingInternal()
                        startAdvertisingInternal(includeDeviceNameInScanResp = true)
                    }
                }
                deviceMtu.remove(device.address)
                preparedWrites.remove(device.address)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            deviceMtu[device.address] = mtu
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            if (descriptor.uuid == Protocol.BLE_CCCD_UUID) {
                val value = if (isSubscribed) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (descriptor.uuid == Protocol.BLE_CCCD_UUID && value != null) {
                isSubscribed = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (characteristic.uuid != Protocol.CHROME_BLE_RX_UUID) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                }
                return
            }

            if (value != null) {
                if (preparedWrite) {
                    val out = preparedWrites.getOrPut(device.address) { ByteArrayOutputStream() }
                    out.write(value)
                } else {
                    appendIncomingBytes(value)
                }
            }

            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val buffered = preparedWrites.remove(device.address)
            if (execute && buffered != null) {
                appendIncomingBytes(buffered.toByteArray())
            }
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val server = gattServer ?: return
            val txChar = txCharacteristic ?: return
            synchronized(txLock) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    txQueue.clear()
                    txInFlight = false
                    return
                }
                drainNextTxChunkLocked(server, device, txChar)
            }
        }
    }

    private fun appendIncomingBytes(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val completedMessages = mutableListOf<String>()

        synchronized(rxLock) {
            val merged = ByteArray(rxBuffer.size + chunk.size)
            System.arraycopy(rxBuffer, 0, merged, 0, rxBuffer.size)
            System.arraycopy(chunk, 0, merged, rxBuffer.size, chunk.size)
            rxBuffer = merged

            while (rxBuffer.size >= 4) {
                val msgLength = ((rxBuffer[0].toInt() and 0xFF) shl 24) or
                    ((rxBuffer[1].toInt() and 0xFF) shl 16) or
                    ((rxBuffer[2].toInt() and 0xFF) shl 8) or
                    (rxBuffer[3].toInt() and 0xFF)

                if (msgLength <= 0 || msgLength > MAX_FRAME_BYTES) {
                    rxBuffer = ByteArray(0)
                    break
                }

                if (rxBuffer.size < 4 + msgLength) {
                    break
                }

                val payload = rxBuffer.copyOfRange(4, 4 + msgLength)
                rxBuffer = rxBuffer.copyOfRange(4 + msgLength, rxBuffer.size)
                completedMessages.add(String(payload, StandardCharsets.UTF_8))
            }
        }

        for (msg in completedMessages) {
            onTextReceived(msg)
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String {
        return try {
            device.name ?: "Chrome Notas (BLE)"
        } catch (_: SecurityException) {
            "Chrome Notas (BLE)"
        }
    }
}
