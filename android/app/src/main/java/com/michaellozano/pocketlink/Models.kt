package com.michaellozano.pocketlink

/** Estado observable de la conexión y los modos, siempre consumido en el hilo principal. */
enum class ConnectionStatus { DISCONNECTED, CONNECTING, PAIRING, CONNECTED }

data class PairingRequest(
    val host: String,
    val port: Int,
    val pcId: String,
    val pcName: String,
    val error: String? = null,
    val attemptSeq: Long = 0L
)

data class EngineState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val running: Boolean = false,
    val transport: String? = null,
    val pcName: String? = null,
    val micOn: Boolean = false,
    val cameraOn: Boolean = false,
    val cameraReady: Boolean = false,
    val previewRevision: Int = 0,
    val cameraLens: String = "back",
    val cameraQuality: String = "hd",
    val audioVirtualAvailable: Boolean = true,
    val cameraVirtualAvailable: Boolean = true,
    val dictationInputAvailable: Boolean = true,
    val dictationOn: Boolean = false,
    val dictationPhase: String = "idle",
    val pairing: PairingRequest? = null,
    val notice: String? = null,
    val noticeSeq: Long = 0L
) {
    val connected: Boolean get() = status == ConnectionStatus.CONNECTED
}

data class DiscoveredPc(val pcId: String, val name: String, val host: String, val port: Int)

/** Información para enderezar la vista previa en pantalla. */
data class PreviewInfo(
    val bufferWidth: Int = 1280,
    val bufferHeight: Int = 720,
    val rotationDegrees: Int = 90,
    val mirror: Boolean = false
)
