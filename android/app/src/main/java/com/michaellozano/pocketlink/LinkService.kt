package com.michaellozano.pocketlink

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Servicio en primer plano que mantiene viva la conexión y los modos activos.
 * La notificación permanente resume el estado y permite cerrar PocketLink.
 */
class LinkService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var engine: LinkEngine
    private var foregroundStarted = false
    private var fgsTypes = 0

    private val engineListener = object : LinkEngine.Listener {
        override fun onEngineState(state: EngineState) {
            if (foregroundStarted) {
                try {
                    getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(state))
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = (application as PocketLinkApp).engine
        engine.addListener(engineListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                engine.stop()
                cancelDictationFallback(this)
                foregroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CANCEL_FALLBACK -> {
                cancelDictationFallback(this)
                return START_NOT_STICKY
            }
        }
        val requested = intent?.getIntExtra(EXTRA_TYPES, 0) ?: 0
        fgsTypes = filterTypes(requested or fgsTypes or connectedDeviceBit())
        engine.start()
        val notification = buildNotification(engine.state)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notification, fgsTypes)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            // Si Android rechaza el tipo (p. ej. falta un permiso), al menos mantenemos el servicio básico.
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    fgsTypes = connectedDeviceBit()
                    startForeground(NOTIF_ID, notification, fgsTypes)
                } else {
                    startForeground(NOTIF_ID, notification)
                }
                foregroundStarted = true
            } catch (_: Exception) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregroundStarted = false
        cancelDictationFallback(this)
        engine.removeListener(engineListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connectedDeviceBit(): Int =
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    private fun filterTypes(types: Int): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        var out = connectedDeviceBit()
        if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            out = out or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if ((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0 &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            out = out or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return out
    }

    private fun buildNotification(state: EngineState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LinkService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            !state.running -> "En pausa"
            state.connected -> "Conectado por ${if (state.transport == "usb") "USB" else "Wi-Fi"} · listo"
            state.status == ConnectionStatus.PAIRING -> "Esperando código de vinculación"
            else -> "Buscando tu PC…"
        }
        val title = buildString {
            append("PocketLink")
            when {
                state.dictationOn -> append(" · dictando")
                state.cameraOn -> append(" · cámara")
                state.micOn -> append(" · micrófono")
            }
        }
        val closeIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        val closeAction = Notification.Action.Builder(closeIcon, "Cerrar", stopIntent).build()
        return Notification.Builder(this, PocketLinkApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setColor(getColor(R.color.cobalt))
            .addAction(closeAction)
            .build()
    }

    companion object {
        const val ACTION_START = "com.michaellozano.pocketlink.action.START"
        const val ACTION_STOP = "com.michaellozano.pocketlink.action.STOP"
        const val ACTION_REFRESH_TYPES = "com.michaellozano.pocketlink.action.REFRESH_TYPES"
        const val ACTION_CANCEL_FALLBACK = "com.michaellozano.pocketlink.action.CANCEL_FALLBACK"
        const val EXTRA_TYPES = "types"
        const val NOTIF_ID = 47800
        const val DICTATION_NOTIF_ID = 47801

        /** Notificación de pantalla completa como respaldo si Android bloquea el inicio en segundo plano. */
        fun showDictationFallback(context: Context, pcName: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val intent = Intent(context, DictationActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            val pi = PendingIntent.getActivity(
                context, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = Notification.Builder(context, PocketLinkApp.CHANNEL_DICTATION)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Dictado listo")
                .setContentText("Toca para dictar con Gboard en $pcName")
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()
            try {
                nm.notify(DICTATION_NOTIF_ID, notif)
            } catch (_: SecurityException) {
            }
        }

        fun cancelDictationFallback(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(DICTATION_NOTIF_ID)
            } catch (_: Exception) {
            }
        }
    }
}
