package com.michaellozano.pocketlink

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager

class PocketLinkApp : Application() {

    private val engineDelegate = lazy { LinkEngine(this) }
    val engine: LinkEngine by engineDelegate

    fun isEngineCreated(): Boolean = engineDelegate.isInitialized()

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        val status = NotificationChannel(
            CHANNEL_STATUS,
            getString(R.string.channel_status),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_status_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(status)

        val dictation = NotificationChannel(
            CHANNEL_DICTATION,
            getString(R.string.channel_dictation),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_dictation_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(dictation)
    }

    companion object {
        const val CHANNEL_STATUS = "pocketlink_status"
        const val CHANNEL_DICTATION = "pocketlink_dictation"
    }
}
