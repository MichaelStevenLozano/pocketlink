package com.michaellozano.pocketlink

import android.app.Application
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
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(status)
    }

    companion object {
        const val CHANNEL_STATUS = "pocketlink_status"
    }
}
