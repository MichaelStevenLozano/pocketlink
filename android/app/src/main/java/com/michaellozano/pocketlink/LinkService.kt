package com.michaellozano.pocketlink

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

/**
 * Servicio en primer plano que mantiene viva la conexión y los modos activos (también con la
 * pantalla apagada). La notificación permanente resume el estado, permite detener el dictado
 * y cerrar PocketLink.
 */
class LinkService : Service() {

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
                foregroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_DICTATION -> {
                engine.stopDictationRequestedByPhone()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_TYPES -> {
                // Solo actualiza los tipos de primer plano si el servicio ya está activo.
                val requested = intent.getIntExtra(EXTRA_TYPES, 0)
                fgsTypes = filterTypes(requested or fgsTypes or connectedDeviceBit())
                if (foregroundStarted) {
                    try {
                        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, buildNotification(engine.state), fgsTypes)
                    } catch (_: Exception) {
                    }
                }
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
            // Si Android rechaza algún tipo (p. ej. falta un permiso), mantenemos el servicio básico.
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
        val dictating = state.dictationOn || state.dictationPhase == "listening" || state.dictationPhase == "starting"
        val text = when {
            dictating -> "Dictado activo en segundo plano · puedes apagar la pantalla."
            !state.running -> "En pausa"
            state.connected -> "Conectado por ${if (state.transport == "usb") "USB" else "Wi-Fi"} · listo"
            state.status == ConnectionStatus.PAIRING -> "Esperando código de vinculación"
            else -> "Buscando tu PC…"
        }
        val title = buildString {
            append("PocketLink")
            when {
                dictating -> append(" · dictando")
                state.cameraOn -> append(" · cámara")
                state.micOn -> append(" · micrófono")
            }
        }
        val closeIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        val builder = Notification.Builder(this, PocketLinkApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setColor(getColor(R.color.cobalt))
        if (dictating) {
            val stopDictationIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, LinkService::class.java).setAction(ACTION_STOP_DICTATION),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val pauseIcon = Icon.createWithResource(this, android.R.drawable.ic_media_pause)
            builder.addAction(Notification.Action.Builder(pauseIcon, "Detener dictado", stopDictationIntent).build())
        }
        builder.addAction(Notification.Action.Builder(closeIcon, "Cerrar", stopIntent).build())
        return builder.build()
    }

    companion object {
        const val ACTION_START = "com.michaellozano.pocketlink.action.START"
        const val ACTION_STOP = "com.michaellozano.pocketlink.action.STOP"
        const val ACTION_REFRESH_TYPES = "com.michaellozano.pocketlink.action.REFRESH_TYPES"
        const val ACTION_STOP_DICTATION = "com.michaellozano.pocketlink.action.STOP_DICTATION"
        const val EXTRA_TYPES = "types"
        const val NOTIF_ID = 47800
    }
}
