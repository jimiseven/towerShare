package com.towershare.app

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Micro-actividad transparente en tarea aislada para leer el portapapeles de Android
 * (respetando la restricción de foco de Android 10+) al pulsar el botón de la notificación
 * o el Quick Settings Tile, y enviarlo al instante a la PC.
 */
class TransparentSendActivity : Activity() {

    companion object {
        fun createIntent(context: Context): Intent {
            return Intent(context, TransparentSendActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
        }
    }

    private var handled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val safetyRunnable = Runnable {
        if (!handled) {
            readAndSend()
        } else if (!isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableAnimations()
        mainHandler.postDelayed(safetyRunnable, 280)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            mainHandler.removeCallbacks(safetyRunnable)
            readAndSend()
        }
    }

    private fun readAndSend() {
        if (handled) return
        handled = true
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()

            if (!clipText.isNullOrBlank()) {
                ClipboardSender.dispatchTextToPc(this, clipText)
            } else {
                Toast.makeText(this, "El portapapeles está vacío", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "No se pudo leer el portapapeles", Toast.LENGTH_SHORT).show()
        } finally {
            finish()
        }
    }

    private fun disableAnimations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        window?.setWindowAnimations(0)
    }

    override fun finish() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask()
        } else {
            super.finish()
        }
        disableAnimations()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(safetyRunnable)
        super.onDestroy()
    }
}
