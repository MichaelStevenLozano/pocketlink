package com.michaellozano.pocketlink

import android.content.Context

/** Preferencias persistentes: emparejamiento, endpoints y ajustes de cámara. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("pocketlink_prefs", Context.MODE_PRIVATE)

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(value) = sp.edit().putString("token", value).apply()

    var pcId: String
        get() = sp.getString("pc_id", "") ?: ""
        set(value) = sp.edit().putString("pc_id", value).apply()

    var pcName: String
        get() = sp.getString("pc_name", "") ?: ""
        set(value) = sp.edit().putString("pc_name", value).apply()

    var usbPort: Int
        get() = sp.getInt("usb_port", DEFAULT_PORT)
        set(value) = sp.edit().putInt("usb_port", value).apply()

    var wifiHost: String
        get() = sp.getString("wifi_host", "") ?: ""
        set(value) = sp.edit().putString("wifi_host", value).apply()

    var wifiPort: Int
        get() = sp.getInt("wifi_port", DEFAULT_PORT)
        set(value) = sp.edit().putInt("wifi_port", value).apply()

    var lens: String
        get() = sp.getString("lens", "back") ?: "back"
        set(value) = sp.edit().putString("lens", value).apply()

    var quality: String
        get() = sp.getString("quality", "hd") ?: "hd"
        set(value) = sp.edit().putString("quality", value).apply()

    var onboardingRequested: Boolean
        get() = sp.getBoolean("onboarding_requested", false)
        set(value) = sp.edit().putBoolean("onboarding_requested", value).apply()

    /** Idioma del dictado continuo (etiqueta BCP-47; por defecto español). */
    var dictationLanguage: String
        get() = sp.getString("dictation_language", "es-ES") ?: "es-ES"
        set(value) = sp.edit().putString("dictation_language", value).apply()

    /** Configuración empujada por el PC a través de ADB (USB). */
    fun saveUsbConfig(host: String, port: Int, newToken: String, pcId: String, pcName: String) {
        val pcChanged = this.pcId.isNotEmpty() && this.pcId != pcId
        val editor = sp.edit()
            .putString("token", newToken)
            .putString("pc_id", pcId)
            .putString("pc_name", pcName)
            .putInt("usb_port", port)
        if (pcChanged) {
            editor.remove("wifi_host").putInt("wifi_port", DEFAULT_PORT)
        }
        editor.apply()
    }

    /** Guarda el resultado de un emparejamiento por código (Wi-Fi o USB). */
    fun savePaired(host: String, port: Int, newToken: String, pcId: String, pcName: String) {
        val pcChanged = this.pcId.isNotEmpty() && this.pcId != pcId
        val editor = sp.edit()
            .putString("token", newToken)
            .putString("pc_id", pcId)
            .putString("pc_name", pcName)
        if (host == "127.0.0.1" || host == "::1" || host == "localhost") {
            editor.putInt("usb_port", port)
        } else {
            editor.putString("wifi_host", host).putInt("wifi_port", port)
        }
        if (pcChanged) {
            // Si cambiamos de PC, descartamos el otro endpoint para no mezclar tokens.
            if (host == "127.0.0.1" || host == "::1" || host == "localhost") {
                editor.remove("wifi_host").putInt("wifi_port", DEFAULT_PORT)
            } else {
                editor.putInt("usb_port", DEFAULT_PORT)
            }
        }
        editor.apply()
    }

    fun saveWifiEndpoint(host: String, port: Int) {
        sp.edit().putString("wifi_host", host).putInt("wifi_port", port).apply()
    }

    companion object {
        const val DEFAULT_PORT = 47800
        const val DISCOVERY_PORT = 47801
    }
}
