package com.michaellozano.pocketlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Recibe la configuración de emparejamiento que el PC envía por ADB al conectar el cable USB
 * (adb reverse + am broadcast). Guarda token, PC y puerto; el motor se reconecta por localhost.
 */
class PairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PAIR) return
        val token = intent.getStringExtra("token") ?: return
        if (token.isEmpty()) return
        val host = intent.getStringExtra("host") ?: "127.0.0.1"
        val port = intent.getIntExtra("port", Prefs.DEFAULT_PORT)
        val pcId = intent.getStringExtra("pc_id") ?: ""
        val pcName = intent.getStringExtra("pc_name") ?: "Mi PC"
        val app = context.applicationContext as PocketLinkApp
        val prefs = Prefs(context)
        val tokenChanged = prefs.token != token || prefs.pcId != pcId
        prefs.saveUsbConfig(host, port, token, pcId, pcName)
        if (app.isEngineCreated()) {
            app.engine.onConfigPushed(tokenChanged)
        }
    }

    companion object {
        const val ACTION_PAIR = "com.michaellozano.pocketlink.PAIR"
    }
}
