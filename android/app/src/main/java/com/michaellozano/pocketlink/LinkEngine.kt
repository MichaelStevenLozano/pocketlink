package com.michaellozano.pocketlink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Motor de PocketLink en el teléfono.
 *
 * Vive en el proceso de la aplicación (lo mantiene vivo LinkService) y se comunica con la
 * app de escritorio por WebSocket: USB mediante `adb reverse` (127.0.0.1) o Wi-Fi por beacon UDP.
 * Todas las transiciones de estado ocurren en el hilo principal; el audio y el vídeo corren en
 * hilos propios y solo llaman a métodos seguros para ellos.
 */
class LinkEngine(context: Context) {

    interface Listener {
        fun onEngineState(state: EngineState)
    }

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    var state: EngineState = EngineState(cameraLens = prefs.lens, cameraQuality = prefs.quality)
        private set

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var micLevel: Float = 0f

    // --- Estado del socket (siempre tocado en el hilo principal) ---
    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var authed: Boolean = false
    private var connecting = false
    private var attempt = 0
    private var cycleIndex = 0
    private var lastCandidatesCount = 1
    private var currentHost: String? = null
    private var currentPort: Int = Prefs.DEFAULT_PORT
    private var helloToken: String = ""
    private var reconnectRunnable: Runnable? = null
    private var pairingSeq = 0L
    private var noticeSeq = 0L
    private var lastPairPcId: String? = null
    private val suppressedUntil = HashMap<String, Long>()

    // --- Descubrimiento Wi-Fi ---
    @Volatile
    private var discovered: DiscoveredPc? = null
    private var discoveryThread: Thread? = null
    private var discoverySocket: DatagramSocket? = null
    @Volatile
    private var discoveryRunning = false
    private var multicastLock: WifiManager.MulticastLock? = null

    // --- Medios ---
    private var audioStreamer: AudioStreamer? = null
    private var cameraStreamer: CameraStreamer? = null
    private var previewTexture: SurfaceTexture? = null
    private val videoLock = Any()
    @Volatile
    private var cameraStreamingAllowed = false
    private var pendingKeyframe: ByteArray? = null

    // --- Dictado en segundo plano (servicio de voz de Google) ---
    private var resumeMicAfterDictation = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // ------------------------------------------------------------------ utilidades de estado
    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        listener.onEngineState(state)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun updateState(block: (EngineState) -> EngineState) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyState(block)
        } else {
            mainHandler.post { applyState(block) }
        }
    }

    private fun applyState(block: (EngineState) -> EngineState) {
        val next = block(state)
        if (next != state) {
            state = next
            updateMediaLocks(next)
            for (listener in listeners) listener.onEngineState(next)
        }
    }

    /**
     * Mantiene CPU y Wi-Fi despiertos mientras haya cámara, micrófono o dictado activos,
     * para que todo siga funcionando con la pantalla apagada. La batería del teléfono no es
     * una preocupación aquí; en reposo no se retiene ningún bloqueo.
     */
    private fun updateMediaLocks(st: EngineState) {
        val needed = st.running && (st.micOn || st.cameraOn || st.dictationOn || st.dictationPhase != "idle")
        if (needed) {
            acquireMediaLocks()
        } else {
            releaseMediaLocks()
        }
    }

    private fun acquireMediaLocks() {
        try {
            var wl = wakeLock
            if (wl == null) {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketLink:media").apply { setReferenceCounted(false) }
                wakeLock = wl
            }
            if (!wl.isHeld) wl.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo adquirir WakeLock", e)
        }
        try {
            var lock = wifiLock
            if (lock == null) {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                lock = wm.createWifiLock(mode, "PocketLink:media").apply { setReferenceCounted(false) }
                wifiLock = lock
            }
            if (!lock.isHeld) lock.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo adquirir WifiLock", e)
        }
    }

    private fun releaseMediaLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }

    private fun noticeState(message: String): EngineState.() -> EngineState {
        val seq = ++noticeSeq
        return { copy(notice = message, noticeSeq = seq) }
    }

    private fun sendNotice(message: String) {
        updateState(noticeState(message))
    }

    private fun isLoopback(host: String?): Boolean =
        host == "127.0.0.1" || host == "::1" || host == "localhost"

    // ------------------------------------------------------------------ ciclo de vida
    fun start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { start() }
            return
        }
        if (running) return
        running = true
        authed = false
        connecting = false
        attempt = 0
        cycleIndex = 0
        updateState {
            it.copy(running = true, notice = null, cameraLens = prefs.lens, cameraQuality = prefs.quality)
        }
        startDiscovery()
        connectNext()
    }

    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stop() }
            return
        }
        if (!running && webSocket == null) return
        running = false
        cancelReconnect()
        stopDiscovery()
        authed = false
        connecting = false
        val ws = webSocket
        webSocket = null
        try {
            ws?.close(1000, "bye")
        } catch (_: Exception) {
        }
        cleanupStreamsForDisconnect()
        val cs = cameraStreamer
        cameraStreamer = null
        cs?.close()
        previewTexture = null
        updateState {
            EngineState(
                running = false,
                cameraLens = prefs.lens,
                cameraQuality = prefs.quality,
                noticeSeq = it.noticeSeq
            )
        }
    }

    /** El PC envió una configuración nueva por ADB (USB). */
    fun onConfigPushed(tokenChanged: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onConfigPushed(tokenChanged) }
            return
        }
        if (!running) return
        val alreadyUsb = authed && isLoopback(currentHost)
        if (!alreadyUsb || tokenChanged) {
            forceReconnect()
        }
    }

    private fun forceReconnect() {
        if (!running) return
        cancelReconnect()
        stopDiscovery()
        val old = webSocket
        webSocket = null
        connecting = false
        authed = false
        try {
            old?.close(1000, "reconnect")
        } catch (_: Exception) {
        }
        cleanupStreamsForDisconnect()
        attempt = 0
        cycleIndex = 0
        updateState {
            it.copy(
                status = ConnectionStatus.DISCONNECTED,
                transport = null,
                micOn = false,
                cameraOn = false,
                cameraReady = false,
                dictationOn = false,
                dictationPhase = "idle",
                pairing = null
            )
        }
        startDiscovery()
        connectNext()
    }

    // ------------------------------------------------------------------ descubrimiento Wi-Fi
    private fun startDiscovery() {
        if (!running || discoveryThread != null) return
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("pocketlink-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
        discoveryRunning = true
        val thread = Thread({ discoveryLoop() }, "pocketlink-discovery").apply { isDaemon = true }
        discoveryThread = thread
        thread.start()
    }

    private fun stopDiscovery() {
        discoveryRunning = false
        try {
            discoverySocket?.close()
        } catch (_: Exception) {
        }
        discoverySocket = null
        discoveryThread = null
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun discoveryLoop() {
        val me = Thread.currentThread()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 800
                bind(InetSocketAddress(Prefs.DISCOVERY_PORT))
            }
            discoverySocket = socket
            val buffer = ByteArray(2048)
            while (discoveryRunning && discoveryThread === me) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val json = try {
                        JSONObject(text)
                    } catch (_: Exception) {
                        continue
                    }
                    if (json.optString("type") != "beacon") continue
                    if (json.optInt("pocketlink", 0) != 1) continue
                    val host = packet.address?.hostAddress ?: continue
                    if (host.startsWith("127.") || host == "::1") continue
                    val pcId = json.optString("pc_id")
                    if (pcId.isEmpty()) continue
                    val pc = DiscoveredPc(
                        pcId = pcId,
                        name = json.optString("name", "PC"),
                        host = host,
                        port = json.optInt("port", Prefs.DEFAULT_PORT)
                    )
                    val previous = discovered
                    discovered = pc
                    if (previous == null || previous.pcId != pc.pcId || previous.host != pc.host) {
                        Log.i(TAG, "PC descubierto por Wi-Fi: ${pc.name} en ${pc.host}:${pc.port}")
                    }
                    mainHandler.post { onBeacon(pc) }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!discoveryRunning || discoveryThread !== me) break
                }
            }
        } catch (e: Exception) {
            // Sin Wi-Fi disponible o puerto ocupado: seguimos dependiendo de USB.
            Log.w(TAG, "Descubrimiento Wi-Fi no disponible: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            if (discoverySocket === socket) discoverySocket = null
        }
    }

    private fun onBeacon(pc: DiscoveredPc) {
        discovered = pc
        if (!running || authed || connecting || webSocket != null) return
        val now = SystemClock.elapsedRealtime()
        val paired = prefs.pcId.isNotEmpty() && pc.pcId == prefs.pcId
        if (!paired && now < (suppressedUntil[pc.pcId] ?: 0L)) return
        // Solo interrumpimos una espera larga de reconexión si el beacon es de un PC conocido.
        if (paired || reconnectRunnable != null) {
            connectTo(pc.host, pc.port)
        }
    }

    // ------------------------------------------------------------------ conexión WebSocket
    private fun candidateList(): List<Pair<String, Int>> {
        val list = ArrayList<Pair<String, Int>>(3)
        list.add("127.0.0.1" to prefs.usbPort)
        val wifiHost = prefs.wifiHost
        if (wifiHost.isNotEmpty() && !isLoopback(wifiHost)) {
            list.add(wifiHost to prefs.wifiPort)
        }
        val d = discovered
        if (d != null && (d.pcId == prefs.pcId || SystemClock.elapsedRealtime() >= (suppressedUntil[d.pcId] ?: 0L))) {
            if (list.none { it.first == d.host && it.second == d.port }) {
                list.add(d.host to d.port)
            }
        }
        return list
    }

    private fun connectNext() {
        if (!running || webSocket != null || connecting) return
        cancelReconnect()
        val candidates = candidateList()
        if (candidates.isEmpty()) return
        lastCandidatesCount = candidates.size
        val (host, port) = candidates[cycleIndex % candidates.size]
        cycleIndex++
        connectTo(host, port)
    }

    private fun connectTo(host: String, port: Int) {
        if (!running || webSocket != null || connecting) return
        cancelReconnect()
        connecting = true
        currentHost = host
        currentPort = port
        helloToken = prefs.token
        val authorityHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        val url = "ws://$authorityHost:$port/ws"
        val listener = SocketListener()
        try {
            val ws = client.newWebSocket(Request.Builder().url(url).build(), listener)
            listener.socket = ws
            webSocket = ws
        } catch (e: Exception) {
            connecting = false
            webSocket = null
            handleSocketEnded(0, e.message ?: "URL inválida", hadOpen = false)
        }
    }

    private inner class SocketListener : WebSocketListener() {
        @Volatile
        var socket: WebSocket? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            mainHandler.post {
                if (webSocket === this@LinkEngine.webSocket) handleOpen(webSocket)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            mainHandler.post {
                if (webSocket === this@LinkEngine.webSocket) handleText(text)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // El servidor no envía tramas binarias en esta versión.
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, null)
            } catch (_: Exception) {
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            mainHandler.post {
                if (webSocket === this@LinkEngine.webSocket) handleSocketEnded(code, reason, hadOpen = true)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            mainHandler.post {
                if (webSocket === this@LinkEngine.webSocket) {
                    handleSocketEnded(0, t.message ?: "sin conexión", hadOpen = false)
                }
            }
        }
    }

    private fun handleOpen(ws: WebSocket) {
        connecting = false
        val host = currentHost ?: return
        val model = Build.MODEL ?: "Android"
        val manufacturer = Build.MANUFACTURER ?: ""
        val deviceName = if (manufacturer.isNotEmpty() && model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model".trim()
        }
        val hello = JSONObject()
            .put("type", "hello")
            .put("protocol", 1)
            .put("token", helloToken)
            .put("pc_id", prefs.pcId)
            .put("device", deviceName)
            .put("android", Build.VERSION.RELEASE ?: "")
            .put("transport", if (isLoopback(host)) "usb" else "wifi")
        if (!ws.send(hello.toString())) {
            handleSocketEnded(0, "no se pudo enviar el saludo", hadOpen = false)
            return
        }
        Log.i(TAG, "WebSocket abierto con ${host}:${currentPort}; enviando saludo")
        updateState { it.copy(status = ConnectionStatus.CONNECTING) }
    }

    private fun handleSocketEnded(code: Int, reason: String, hadOpen: Boolean) {
        val hadPairing = state.pairing != null
        val wasAuthed = authed
        webSocket = null
        connecting = false
        authed = false
        cleanupStreamsForDisconnect()
        updateState {
            it.copy(
                status = ConnectionStatus.DISCONNECTED,
                transport = null,
                pcName = null,
                pairing = null,
                micOn = false,
                cameraOn = false,
                cameraReady = false,
                dictationOn = false,
                dictationPhase = "idle",
                audioVirtualAvailable = true,
                cameraVirtualAvailable = true,
                dictationInputAvailable = true
            )
        }
        if (!running) return
        if (hadPairing) {
            lastPairPcId?.let { id ->
                if (id != prefs.pcId) suppressedUntil[id] = SystemClock.elapsedRealtime() + 12_000
            }
        }
        startDiscovery()
        attempt++
        val delay = when {
            hadPairing -> 2500L
            wasAuthed -> 900L
            !hadOpen && cycleIndex % maxOf(1, lastCandidatesCount) != 0 -> 250L
            !hadOpen -> min(4000L, 1000L + attempt * 400L)
            else -> min(4000L, 1200L + attempt * 400L)
        }
        scheduleReconnect(delay)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (!running || webSocket != null || connecting) return
        cancelReconnect()
        val runnable = Runnable {
            reconnectRunnable = null
            if (running && webSocket == null && !connecting) connectNext()
        }
        reconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    // ------------------------------------------------------------------ mensajes entrantes
    private fun handleText(text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        when (json.optString("type")) {
            "pair_required" -> onPairRequired(json)
            "pair_failed" -> onPairFailed(json)
            "paired" -> onPaired(json)
            "auth_ok" -> onAuthOk(json)
            "cmd" -> onServerCommand(json)
            "error" -> onServerError(json)
            "capabilities" -> onCapabilities(json)
        }
    }

    private fun onCapabilities(json: JSONObject) {
        val audio = json.optBoolean("audio_virtual", state.audioVirtualAvailable)
        val cam = json.optBoolean("camera_virtual", state.cameraVirtualAvailable)
        val dict = json.optBoolean("dictation_input", state.dictationInputAvailable)
        if (audio == state.audioVirtualAvailable && cam == state.cameraVirtualAvailable && dict == state.dictationInputAvailable) return
        updateState {
            it.copy(
                audioVirtualAvailable = audio,
                cameraVirtualAvailable = cam,
                dictationInputAvailable = dict
            )
        }
    }

    private fun onPairRequired(json: JSONObject) {
        val pcId = json.optString("pc_id")
        val name = json.optString("name", "PC")
        val host = currentHost ?: return
        lastPairPcId = pcId
        pairingSeq++
        updateState {
            it.copy(
                status = ConnectionStatus.PAIRING,
                pcName = name,
                pairing = PairingRequest(
                    host = host,
                    port = currentPort,
                    pcId = pcId,
                    pcName = name,
                    error = null,
                    attemptSeq = pairingSeq
                )
            )
        }
    }

    private fun onPairFailed(json: JSONObject) {
        val message = json.optString("message", "Código incorrecto")
        val current = state.pairing ?: return
        pairingSeq++
        updateState { it.copy(pairing = current.copy(error = message, attemptSeq = pairingSeq)) }
    }

    fun submitPairingCode(code: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { submitPairingCode(code) }
            return
        }
        if (state.status != ConnectionStatus.PAIRING) return
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return
        sendJson(JSONObject().put("type", "pair").put("code", digits))
    }

    fun cancelPairing() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { cancelPairing() }
            return
        }
        val pairing = state.pairing
        if (pairing == null) return
        if (pairing.pcId.isNotEmpty() && pairing.pcId != prefs.pcId) {
            suppressedUntil[pairing.pcId] = SystemClock.elapsedRealtime() + 45_000
        }
        val ws = webSocket
        webSocket = null
        connecting = false
        authed = false
        try {
            ws?.close(1000, "pair-cancel")
        } catch (_: Exception) {
        }
        updateState { it.copy(status = ConnectionStatus.DISCONNECTED, pairing = null, pcName = null) }
        scheduleReconnect(7000)
    }

    private fun onPaired(json: JSONObject) {
        val token = json.optString("token")
        val pcId = json.optString("pc_id")
        val name = json.optString("name", state.pairing?.pcName ?: "PC")
        val port = json.optInt("port", currentPort)
        val host = currentHost ?: return
        if (token.isEmpty()) return
        prefs.savePaired(host, port, token, pcId, name)
        updateState { it.copy(pairing = null, pcName = name) }
    }

    private fun onAuthOk(json: JSONObject) {
        authed = true
        connecting = false
        attempt = 0
        cycleIndex = 0
        val host = currentHost ?: "127.0.0.1"
        val transport = if (isLoopback(host)) "usb" else "wifi"
        val name = json.optString("pc_name", prefs.pcName.ifEmpty { "Mi PC" })
        val pcId = json.optString("pc_id", prefs.pcId)
        if (pcId.isNotEmpty()) prefs.pcId = pcId
        prefs.pcName = name
        if (transport == "wifi") prefs.saveWifiEndpoint(host, currentPort)
        val caps = json.optJSONObject("capabilities")
        val audioVirtual = caps?.optBoolean("audio_virtual", true) ?: true
        val cameraVirtual = caps?.optBoolean("camera_virtual", true) ?: true
        val dictationInput = caps?.optBoolean("dictation_input", true) ?: true
        cancelReconnect()
        stopDiscovery()
        updateState {
            it.copy(
                status = ConnectionStatus.CONNECTED,
                transport = transport,
                pcName = name,
                pairing = null,
                micOn = false,
                cameraOn = false,
                cameraReady = false,
                audioVirtualAvailable = audioVirtual,
                cameraVirtualAvailable = cameraVirtual,
                dictationInputAvailable = dictationInput,
                dictationOn = false,
                dictationPhase = "idle",
                cameraLens = prefs.lens,
                cameraQuality = prefs.quality,
                notice = null
            )
        }
        sendStatus()
    }

    private fun onServerCommand(json: JSONObject) {
        if (!authed) return
        if (json.has("mic")) applyMicInternal(json.optBoolean("mic"), fromRemote = true)
        if (json.has("camera")) applyCameraInternal(json.optBoolean("camera"), fromRemote = true)
        if (json.has("dictation")) {
            if (json.optBoolean("dictation")) startDictationFromRemote() else stopDictationFromRemote()
        }
    }

    private fun onServerError(json: JSONObject) {
        val scope = json.optString("scope")
        val message = json.optString("message", "Error en el PC")
        when (scope) {
            "mic" -> {
                stopAudioInternal()
                updateState { it.copy(micOn = false, notice = message, noticeSeq = ++noticeSeq) }
                sendStatus()
            }
            "camera" -> {
                cancelVideoStreaming()
                cameraStreamer?.stop()
                updateState {
                    it.copy(cameraOn = false, cameraReady = false, notice = message, noticeSeq = ++noticeSeq)
                }
                sendStatus()
            }
            else -> sendNotice(message)
        }
    }

    // ------------------------------------------------------------------ envío
    private fun sendJson(json: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return try {
            ws.send(json.toString())
        } catch (_: Exception) {
            false
        }
    }

    private fun sendStatus() {
        if (!authed) return
        sendJson(
            JSONObject()
                .put("type", "status")
                .put("mic", state.micOn)
                .put("camera", state.cameraOn)
                .put("camera_lens", state.cameraLens)
                .put("camera_quality", state.cameraQuality)
        )
    }

    fun sendAudioPacket(packet: ByteArray) {
        if (!authed) return
        val ws = webSocket ?: return
        try {
            if (ws.queueSize() > 256 * 1024) return
            ws.send(packet.toByteString())
        } catch (_: Exception) {
        }
    }

    private fun buildVideoPacket(flags: Int, ptsUs: Long, payload: ByteArray): ByteArray {
        val out = ByteArray(10 + payload.size)
        out[0] = 2
        out[1] = (flags and 0xFF).toByte()
        out[2] = ((ptsUs ushr 24) and 0xFF).toByte()
        out[3] = ((ptsUs ushr 16) and 0xFF).toByte()
        out[4] = ((ptsUs ushr 8) and 0xFF).toByte()
        out[5] = (ptsUs and 0xFF).toByte()
        val len = payload.size
        out[6] = ((len ushr 24) and 0xFF).toByte()
        out[7] = ((len ushr 16) and 0xFF).toByte()
        out[8] = ((len ushr 8) and 0xFF).toByte()
        out[9] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 10, len)
        return out
    }

    private fun sendVideoPacketLocked(packet: ByteArray) {
        if (!authed) return
        val ws = webSocket ?: return
        try {
            val q = ws.queueSize()
            // Bajo congestión descartamos fotogramas no clave; el keyframe siempre entra.
            if (q > 2_000_000 && (packet[1].toInt() and 1) == 0) return
            if (q > 5_000_000) return
            ws.send(packet.toByteString())
        } catch (_: Exception) {
        }
    }

    fun sendVideoFrame(flags: Int, ptsUs: Long, payload: ByteArray) {
        val packet = buildVideoPacket(flags, ptsUs, payload)
        synchronized(videoLock) {
            if (!cameraStreamingAllowed) {
                if ((flags and 1) != 0) pendingKeyframe = packet
                return
            }
            sendVideoPacketLocked(packet)
        }
    }

    private fun cancelVideoStreaming() {
        synchronized(videoLock) {
            cameraStreamingAllowed = false
            pendingKeyframe = null
        }
    }

    private fun videoStartJson(width: Int, height: Int, rotation: Int, lens: String, quality: String): JSONObject =
        JSONObject()
            .put("type", "video_start")
            .put("width", width)
            .put("height", height)
            .put("rotation", rotation)
            .put("lens", lens)
            .put("quality", quality)
            .put("fps", 30)

    /** Ordena en el WebSocket: video_start JSON, luego el primer keyframe pendiente y después el resto. */
    private fun announceVideoStart(width: Int, height: Int, rotation: Int, lens: String, quality: String) {
        sendJson(videoStartJson(width, height, rotation, lens, quality))
        synchronized(videoLock) {
            val pending = pendingKeyframe
            pendingKeyframe = null
            if (pending != null) sendVideoPacketLocked(pending)
            cameraStreamingAllowed = true
        }
    }

    // ------------------------------------------------------------------ micrófono
    fun setMicFromUi(enabled: Boolean) {
        applyMicInternal(enabled, fromRemote = false)
    }

    private fun applyMicInternal(enabled: Boolean, fromRemote: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { applyMicInternal(enabled, fromRemote) }
            return
        }
        if (!authed || !state.connected) {
            if (enabled) sendNotice("Conecta tu PC para usar el micrófono")
            return
        }
        if (enabled) {
            if (state.micOn) {
                sendStatus()
                return
            }
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                sendNotice("Concede el permiso de micrófono para usarlo")
                sendStatus()
                return
            }
            if (!state.audioVirtualAvailable) {
                sendNotice("El micrófono virtual no está listo en tu PC")
                sendStatus()
                return
            }
            val streamer = AudioStreamer(this)
            if (!streamer.start()) {
                val msg = streamer.lastError ?: "No se pudo iniciar el micrófono"
                updateState { it.copy(micOn = false, notice = msg, noticeSeq = ++noticeSeq) }
                sendJson(JSONObject().put("type", "audio_stop"))
                sendStatus()
                return
            }
            sendJson(JSONObject().put("type", "audio_start").put("rate", 48000).put("channels", 1))
            audioStreamer = streamer
            updateState { it.copy(micOn = true, notice = null) }
            sendStatus()
        } else {
            if (!state.micOn && audioStreamer == null) {
                sendStatus()
                return
            }
            sendJson(JSONObject().put("type", "audio_stop"))
            stopAudioInternal()
            updateState { it.copy(micOn = false) }
            sendStatus()
        }
    }

    private fun stopAudioInternal() {
        val streamer = audioStreamer
        audioStreamer = null
        streamer?.stop()
        micLevel = 0f
    }

    /** Llamado desde el hilo de audio si el micrófono falla en caliente. */
    fun postAudioError(message: String) {
        mainHandler.post {
            if (!state.micOn) return@post
            stopAudioInternal()
            updateState { it.copy(micOn = false, notice = message, noticeSeq = ++noticeSeq) }
            if (authed) {
                sendJson(JSONObject().put("type", "audio_stop"))
                sendStatus()
            }
        }
    }

    // ------------------------------------------------------------------ cámara
    fun setCameraFromUi(enabled: Boolean) {
        applyCameraInternal(enabled, fromRemote = false)
    }

    private fun applyCameraInternal(enabled: Boolean, fromRemote: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { applyCameraInternal(enabled, fromRemote) }
            return
        }
        if (!authed || !state.connected) {
            if (enabled) sendNotice("Conecta tu PC para usar la cámara")
            return
        }
        if (enabled == state.cameraOn) {
            sendStatus()
            return
        }
        if (enabled) {
            if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                sendNotice("Concede el permiso de cámara para usarla")
                sendStatus()
                return
            }
            if (!state.cameraVirtualAvailable) {
                sendNotice("Activa la cámara virtual (v4l2loopback) en tu PC")
                sendStatus()
                return
            }
            val streamer = cameraStreamer ?: CameraStreamer(appContext, this).also { cameraStreamer = it }
            cancelVideoStreaming()
            updateState { it.copy(cameraOn = true, cameraReady = false, notice = null) }
            streamer.start(state.cameraLens, state.cameraQuality, previewTexture)
            sendStatus()
        } else {
            cancelVideoStreaming()
            cameraStreamer?.stop()
            updateState { it.copy(cameraOn = false, cameraReady = false) }
            sendJson(JSONObject().put("type", "video_stop"))
            sendStatus()
        }
    }

    fun rotateCameraLens() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { rotateCameraLens() }
            return
        }
        val next = if (state.cameraLens == "front") "back" else "front"
        prefs.lens = next
        updateState { it.copy(cameraLens = next) }
        if (state.cameraOn) {
            restartCameraWithCurrentSettings()
        } else {
            sendStatus()
        }
    }

    fun cycleCameraQuality() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { cycleCameraQuality() }
            return
        }
        val next = if (state.cameraQuality == "hd") "sd" else "hd"
        prefs.quality = next
        updateState { it.copy(cameraQuality = next) }
        if (state.cameraOn) {
            restartCameraWithCurrentSettings()
        } else {
            sendStatus()
        }
    }

    private fun restartCameraWithCurrentSettings() {
        if (!authed || !state.cameraOn) return
        val streamer = cameraStreamer ?: return
        cancelVideoStreaming()
        updateState { it.copy(cameraReady = false) }
        streamer.start(state.cameraLens, state.cameraQuality, previewTexture)
        sendStatus()
    }

    fun setPreviewTexture(texture: SurfaceTexture?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { setPreviewTexture(texture) }
            return
        }
        if (previewTexture === texture) return
        previewTexture = texture
        // Si la cámara está emitiendo, reiniciamos la sesión para usar (o quitar) la vista previa.
        if (authed && state.cameraOn && cameraStreamer != null) {
            restartCameraWithCurrentSettings()
        }
    }

    fun previewInfo(): PreviewInfo {
        val cs = cameraStreamer
        return if (cs != null) cs.previewInfo() else PreviewInfo(1280, 720, 90, state.cameraLens == "front")
    }

    fun onDisplayRotationChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onDisplayRotationChanged() }
            return
        }
        cameraStreamer?.updateRotation()
    }

    // Callbacks de CameraStreamer (siempre llegan al hilo principal)
    fun onCameraPreviewChanged(generation: Int) {
        val cs = cameraStreamer ?: return
        if (generation != cs.currentGeneration()) return
        updateState { it.copy(previewRevision = it.previewRevision + 1) }
        if (authed && state.cameraOn && state.cameraReady) {
            announceVideoStart(cs.streamWidth, cs.streamHeight, cs.serverRotation, state.cameraLens, state.cameraQuality)
        }
    }

    fun onCameraReady(generation: Int, width: Int, height: Int, rotation: Int, lens: String, quality: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onCameraReady(generation, width, height, rotation, lens, quality) }
            return
        }
        val cs = cameraStreamer ?: return
        if (generation != cs.currentGeneration() || !state.cameraOn || !authed) return
        updateState {
            it.copy(
                cameraReady = true,
                cameraLens = lens,
                cameraQuality = quality,
                previewRevision = it.previewRevision + 1
            )
        }
        announceVideoStart(width, height, rotation, lens, quality)
        sendStatus()
    }

    fun onCameraError(message: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onCameraError(message) }
            return
        }
        cancelVideoStreaming()
        cameraStreamer?.stop()
        if (!authed) {
            updateState { it.copy(cameraOn = false, cameraReady = false) }
            return
        }
        updateState { it.copy(cameraOn = false, cameraReady = false, notice = message, noticeSeq = ++noticeSeq) }
        sendJson(JSONObject().put("type", "video_stop"))
        sendStatus()
    }

    // ------------------------------------------------------------------ dictado
    private val dictationCallbacks = object : GoogleDictation.Callbacks {
        override fun onDictationText(text: String) {
            onGoogleDictationText(text)
        }

        override fun onDictationError(message: String) {
            onGoogleDictationError(message)
        }

        override fun onDictationNotice(message: String) {
            sendNotice(message)
        }
    }
    private val googleDictation: GoogleDictation by lazy { GoogleDictation(appContext, dictationCallbacks) }

    fun startLocalDictation() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { startLocalDictation() }
            return
        }
        if (!authed || !state.connected) {
            sendNotice("Conecta tu PC para dictar")
            return
        }
        if (state.dictationOn || state.dictationPhase != "idle") return
        beginDictation()
    }

    private fun startDictationFromRemote() {
        if (!authed || !state.connected) return
        if (state.dictationOn || state.dictationPhase != "idle") return
        beginDictation()
    }

    private fun beginDictation() {
        if (state.micOn) {
            // El micrófono del PC y el reconocedor no deben competir por el micrófono físico.
            resumeMicAfterDictation = true
            applyMicInternal(false, fromRemote = false)
        } else {
            resumeMicAfterDictation = false
        }
        val language = prefs.dictationLanguage.ifBlank { "es-ES" }
        val started = googleDictation.start(language)
        if (!started) {
            updateState {
                it.copy(
                    dictationOn = false,
                    dictationPhase = "idle",
                    notice = "El dictado de Google no está disponible en este teléfono",
                    noticeSeq = ++noticeSeq
                )
            }
            if (authed) {
                sendJson(
                    JSONObject().put("type", "dictation_state").put("state", "error")
                        .put("message", "El dictado de Google no está disponible en este teléfono")
                )
            }
            maybeResumeMicAfterDictation()
            return
        }
        updateState { it.copy(dictationOn = true, dictationPhase = "listening", notice = null) }
        if (authed) sendJson(JSONObject().put("type", "dictation_state").put("state", "listening"))
    }

    private fun onGoogleDictationText(text: String) {
        if (!authed || (!state.dictationOn && state.dictationPhase == "idle")) return
        sendJson(JSONObject().put("type", "dictation_update").put("text", text))
    }

    private fun onGoogleDictationError(message: String) {
        if (state.dictationOn || state.dictationPhase != "idle") {
            googleDictation.stop()
            updateState {
                it.copy(
                    dictationOn = false,
                    dictationPhase = "idle",
                    notice = message,
                    noticeSeq = ++noticeSeq
                )
            }
            if (authed) {
                sendJson(JSONObject().put("type", "dictation_state").put("state", "error").put("message", message))
            }
            maybeResumeMicAfterDictation()
        } else {
            sendNotice(message)
        }
    }

    /** Detiene la sesión de dictado y envía el texto final (o cancelación) al PC. */
    private fun stopBackgroundDictation() {
        val text = googleDictation.stop()
        val wasActive = state.dictationOn || state.dictationPhase != "idle"
        updateState { it.copy(dictationOn = false, dictationPhase = "idle") }
        if (authed && wasActive) {
            sendJson(JSONObject().put("type", "dictation_done").put("text", text))
        }
        maybeResumeMicAfterDictation()
    }

    /** Botón «Detener dictado» de la app o acción de la notificación. */
    fun stopDictationRequestedByPhone() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stopDictationRequestedByPhone() }
            return
        }
        if (state.dictationOn || state.dictationPhase != "idle" || googleDictation.isActive) {
            stopBackgroundDictation()
        }
    }

    private fun stopDictationFromRemote() {
        if (state.dictationOn || state.dictationPhase != "idle" || googleDictation.isActive) {
            stopBackgroundDictation()
        }
    }

    private fun maybeResumeMicAfterDictation() {
        if (!resumeMicAfterDictation) return
        resumeMicAfterDictation = false
        if (running && authed && state.connected) {
            mainHandler.post { if (authed && state.connected) applyMicInternal(true, fromRemote = false) }
        }
    }

    private fun finishDictationSilently() {
        if (googleDictation.isActive || state.dictationOn || state.dictationPhase != "idle") {
            googleDictation.stop()
            updateState { it.copy(dictationOn = false, dictationPhase = "idle") }
        }
    }

    // ------------------------------------------------------------------ limpieza
    private fun cleanupStreamsForDisconnect() {
        resumeMicAfterDictation = false
        stopAudioInternal()
        cancelVideoStreaming()
        cameraStreamer?.stop()
        finishDictationSilently()
    }

    companion object {
        private const val TAG = "PocketLinkEngine"
    }
}
