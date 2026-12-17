package com.towershare.app

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Tile de Ajustes Rápidos de Android ("Enviar a PC").
 * Permite enviar el portapapeles actual del teléfono a Windows con un solo toque
 * desde cualquier aplicación sin usar el menú Compartir.
 */
class QuickSendTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val active = CloudSyncService.isRunning || BluetoothServerService.isRunning
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                CloudSyncService.isRunning -> "Modo Nube"
                BluetoothServerService.isRunning &&
                    BluetoothServerService.activeBtMode == CloudSessionStore.MODE_BT_CHROME -> "BT Notas"
                BluetoothServerService.isRunning -> "BT Windows"
                else -> "Detenido"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = TransparentSendActivity.createIntent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                201,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
