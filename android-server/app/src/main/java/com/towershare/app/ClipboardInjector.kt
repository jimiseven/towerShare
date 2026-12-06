package com.towershare.app

import android.app.ActivityOptions
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Utilidad compartida por el Modo Bluetooth y el Modo Nube para inyectar texto
 * al portapapeles de Android en segundo plano sin abrir ni traer la app al frente.
 * Pre-asigna Handler, WindowManager, ClipboardManager y LayoutParams para mínima latencia.
 */
class ClipboardInjector(private val context: Context) {

    companion object {
        const val CHANNEL_INCOMING_ID = "towershare_incoming_channel"
        const val INCOMING_NOTIFICATION_ID = 1002
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val sessionStore = CloudSessionStore(context)

    private val overlayParams = WindowManager.LayoutParams(
        1,
        1,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 0
        y = 0
        windowAnimations = 0
    }

    private var screenReceiver: BroadcastReceiver? = null
    private var pendingScreenText: String? = null

    init {
        ensureIncomingChannel()
        registerScreenReceiver()
    }

    fun dispatchToClipboard(text: String) {
        // Camino ultra-rápido 0 ms (si el usuario habilitó WRITE_CLIPBOARD por ADB)
        if (sessionStore.directClipboardEnabled && tryDirectWrite(text)) {
            return
        }

        if (Settings.canDrawOverlays(context)) {
            if (isScreenInteractive()) {
                injectClipboardViaOverlay(text)
            } else {
                pendingScreenText = text
            }
        } else {
            showIncomingNotificationWithAction(text)
        }
    }

    private fun tryDirectWrite(text: String): Boolean {
        return try {
            mainHandler.post {
                try {
                    val clip = ClipData.newPlainText("TowerShare", text)
                    clipboardManager.setPrimaryClip(clip)
                } catch (_: SecurityException) {
                    // Fallback al overlay si el permiso ADB aún no está concedido
                    if (Settings.canDrawOverlays(context) && isScreenInteractive()) {
                        injectClipboardViaOverlay(text)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Inyecta el texto mediante un micro-view invisible 1x1 con TYPE_APPLICATION_OVERLAY.
     * Al no abrir ninguna actividad, Android nunca trae MainActivity al frente.
     */
    private fun injectClipboardViaOverlay(text: String) {
        mainHandler.post {
            try {
                var isFinished = false
                lateinit var overlayView: View

                val safetyTimeout = Runnable {
                    if (!isFinished) {
                        isFinished = true
                        try {
                            windowManager.removeView(overlayView)
                        } catch (_: Exception) {
                        }
                        launchIsolatedTransparentActivity(text)
                    }
                }

                overlayView = object : View(context) {
                    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                        super.onWindowFocusChanged(hasWindowFocus)
                        if (hasWindowFocus && !isFinished) {
                            isFinished = true
                            mainHandler.removeCallbacks(safetyTimeout)
                            try {
                                val clip = ClipData.newPlainText("TowerShare", text)
                                clipboardManager.setPrimaryClip(clip)
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    Toast.makeText(
                                        context,
                                        "Copiado al portapapeles desde Windows",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            } finally {
                                try {
                                    windowManager.removeView(this)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }

                overlayView.isFocusable = true
                overlayView.isFocusableInTouchMode = true

                mainHandler.postDelayed(safetyTimeout, 450)
                windowManager.addView(overlayView, overlayParams)
                overlayView.requestFocus()
            } catch (e: Exception) {
                e.printStackTrace()
                launchIsolatedTransparentActivity(text)
            }
        }
    }

    private fun launchIsolatedTransparentActivity(text: String) {
        try {
            val copyIntent = TransparentCopyActivity.createIntent(context, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = ActivityOptions.makeBasic()
                context.startActivity(copyIntent, options.toBundle())
            } else {
                context.startActivity(copyIntent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            showIncomingNotificationWithAction(text)
        }
    }

    private fun isScreenInteractive(): Boolean {
        return powerManager?.isInteractive ?: true
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                val action = intent?.action
                if (action == Intent.ACTION_USER_PRESENT || action == Intent.ACTION_SCREEN_ON) {
                    val text = pendingScreenText
                    if (!text.isNullOrEmpty()) {
                        pendingScreenText = null
                        injectClipboardViaOverlay(text)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        context.registerReceiver(screenReceiver, filter)
    }

    private fun showIncomingNotificationWithAction(text: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val copyIntent = TransparentCopyActivity.createIntent(context, text)
        val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }
            PendingIntent.getActivity(
                context,
                0,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                options.toBundle()
            )
        } else {
            PendingIntent.getActivity(
                context,
                0,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val preview = if (text.length > 50) text.take(50) + "..." else text

        val notification = NotificationCompat.Builder(context, CHANNEL_INCOMING_ID)
            .setContentTitle("📋 Texto recibido desde Windows")
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_stat_sync, "📋 Copiar", pendingIntent)
            .build()

        manager.notify(INCOMING_NOTIFICATION_ID, notification)
    }

    private fun ensureIncomingChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_INCOMING_ID,
                "TowerShare Textos Recibidos",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notificaciones con botón de copia rápida al recibir texto"
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun cleanup() {
        if (screenReceiver != null) {
            try {
                context.unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
            }
            screenReceiver = null
        }
    }
}
