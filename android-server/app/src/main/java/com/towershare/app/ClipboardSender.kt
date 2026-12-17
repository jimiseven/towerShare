package com.towershare.app

import android.content.Context
import android.widget.Toast

/**
 * Helper compartido para enviar texto hacia la PC (Modo Nube o Modo Bluetooth),
 * utilizado tanto por ShareActivity (ACTION_SEND) como por TransparentSendActivity (1 toque).
 */
object ClipboardSender {

    fun dispatchTextToPc(context: Context, text: String) {
        val appContext = context.applicationContext
        val store = CloudSessionStore(appContext)
        val useCloud = CloudSyncService.isRunning ||
            (!BluetoothServerService.isRunning && store.syncMode == CloudSessionStore.MODE_CLOUD)

        if (useCloud) {
            if (!store.hasSupabaseConfig() || !store.hasSavedSession()) {
                Toast.makeText(appContext, appContext.getString(R.string.toast_cloud_no_session), Toast.LENGTH_LONG).show()
            } else {
                CloudSyncService.sendTextAsync(appContext, text)
            }
        } else {
            val sent = BluetoothServerService.sendText(text)
            if (sent) {
                val toastRes = if (BluetoothServerService.activeBtMode == CloudSessionStore.MODE_BT_CHROME) {
                    R.string.toast_sent_to_chrome_bt
                } else {
                    R.string.toast_sent_to_windows
                }
                Toast.makeText(appContext, appContext.getString(toastRes), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(appContext, appContext.getString(R.string.toast_not_connected), Toast.LENGTH_LONG).show()
            }
        }
    }
}
