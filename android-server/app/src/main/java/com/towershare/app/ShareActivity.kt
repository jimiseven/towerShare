package com.towershare.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle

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
                ClipboardSender.dispatchTextToPc(this, sharedText)
            }
        }

        finish()
    }
}
