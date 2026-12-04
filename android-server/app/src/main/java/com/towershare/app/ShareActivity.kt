package com.towershare.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Actividad transparente para manejar el menú "Compartir" de Android (ACTION_SEND).
 * Envía el texto recibido hacia Windows por Bluetooth o por la Nube (Supabase)
 * según el servicio o modo que esté activo.
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrEmpty()) {
                val store = CloudSessionStore(this)
                val useCloud = CloudSyncService.isRunning ||
                    (!BluetoothServerService.isRunning && store.syncMode == CloudSessionStore.MODE_CLOUD)

                if (useCloud) {
                    if (!store.hasSupabaseConfig() || !store.hasSavedSession()) {
                        Toast.makeText(this, getString(R.string.toast_cloud_no_session), Toast.LENGTH_LONG).show()
                    } else {
                        CloudSyncService.sendTextAsync(applicationContext, sharedText)
                    }
                } else {
                    val sent = BluetoothServerService.sendText(sharedText)
                    if (sent) {
                        Toast.makeText(this, getString(R.string.toast_sent_to_windows), Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, getString(R.string.toast_not_connected), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        finish()
    }
}
