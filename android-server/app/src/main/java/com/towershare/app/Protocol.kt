package com.towershare.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

object Protocol {
    // UUID dedicado para la app nativa de Windows (.NET)
    val WINDOWS_SERVICE_UUID: UUID = UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66")
    val SERVICE_UUID: UUID = WINDOWS_SERVICE_UUID
    const val WINDOWS_SERVICE_NAME = "TowerShare Clipboard Service"

    // UUID estándar Bluetooth Serial Port Profile (SPP) y UUIDs BLE GATT para extensión Chrome "Notas"
    val CHROME_SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    const val CHROME_SERVICE_NAME = "Notas Serial SPP"

    val CHROME_BLE_SERVICE_UUID: UUID = UUID.fromString("7a9c1100-5b3f-4e4e-9d31-6e2b7a9c1100")
    val CHROME_BLE_RX_UUID: UUID = UUID.fromString("7a9c1101-5b3f-4e4e-9d31-6e2b7a9c1100")
    val CHROME_BLE_TX_UUID: UUID = UUID.fromString("7a9c1102-5b3f-4e4e-9d31-6e2b7a9c1100")
    val BLE_CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun uuidForMode(mode: String): UUID =
        if (mode == CloudSessionStore.MODE_BT_CHROME) CHROME_SPP_UUID else WINDOWS_SERVICE_UUID

    fun serviceNameForMode(mode: String): String =
        if (mode == CloudSessionStore.MODE_BT_CHROME) CHROME_SERVICE_NAME else WINDOWS_SERVICE_NAME

    fun encodeFrame(text: String): ByteArray {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val frame = ByteArray(4 + payload.size)
        val len = payload.size
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, len)
        return frame
    }

    /**
     * Escribe un mensaje con framing: 4 bytes int (Big Endian) + payload UTF-8.
     */
    fun sendMessage(outputStream: OutputStream, text: String) {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val dataOut = DataOutputStream(outputStream)
        dataOut.writeInt(payload.size)
        dataOut.write(payload)
        dataOut.flush()
    }

    /**
     * Lee un mensaje con framing: 4 bytes int (Big Endian) + payload UTF-8.
     * Retorna null si el stream finaliza o los datos son inválidos.
     */
    fun readMessage(inputStream: InputStream): String? {
        val dataIn = DataInputStream(inputStream)
        val length = try {
            dataIn.readInt()
        } catch (e: Exception) {
            return null
        }

        if (length <= 0 || length > 10 * 1024 * 1024) { // Límite de seguridad 10MB
            return null
        }

        val buffer = ByteArray(length)
        dataIn.readFully(buffer)
        return String(buffer, StandardCharsets.UTF_8)
    }
}
