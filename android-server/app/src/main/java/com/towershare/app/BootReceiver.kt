package com.towershare.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Inicia automáticamente el servicio activo de TowerShare (Nube o Bluetooth)
 * al reiniciar el teléfono si el usuario activó el auto-inicio.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val store = CloudSessionStore(context)
        if (!store.autoStartOnBoot || !store.serviceWasRunning) return

        if (store.syncMode == CloudSessionStore.MODE_CLOUD) {
            if (!store.hasSupabaseConfig() || !store.hasSavedSession()) return
            val serviceIntent = Intent(context, CloudSyncService::class.java).apply {
                action = CloudSyncService.ACTION_START
            }
            startForegroundCompat(context, serviceIntent)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val hasBt = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasBt) return
            }
            val serviceIntent = Intent(context, BluetoothServerService::class.java).apply {
                action = BluetoothServerService.ACTION_START
                putExtra(BluetoothServerService.EXTRA_BT_MODE, store.syncMode)
            }
            startForegroundCompat(context, serviceIntent)
        }
    }

    private fun startForegroundCompat(context: Context, intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
