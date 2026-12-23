package com.michaellozano.pocketlink

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Dictado continuo en segundo plano con el servicio de reconocimiento de voz de Google
 * (el mismo motor que usa el dictado de Gboard), sin abrir teclado ni actividad alguna.
 *
 * - Escucha indefinidamente: al terminar una frase o quedarse en silencio reinicia la escucha.
 * - No se detiene por perder el foco, apagar la pantalla ni cambiar de aplicación;
 *   solo termina cuando [stop] se llama explícitamente.
 * - Envía actualizaciones parciales y finales; el PC aplica las diferencias sobre la ventana activa.
 */
class GoogleDictation(private val context: Context, private val callbacks: Callbacks) : RecognitionListener {

    interface Callbacks {
        /** Texto completo de la sesión (fragmentos confirmados + parcial actual). */
        fun onDictationText(text: String)

        /** Error irrecuperable (p. ej. permiso de micrófono denegado). */
        fun onDictationError(message: String)

        /** Aviso temporal sin detener el dictado (p. ej. reintentando red). */
        fun onDictationNotice(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var listening = false
    private var committed = ""
    private var partial = ""
    private var lastPublished = ""
    private var consecutiveErrors = 0
    private var restartScheduled = false
    private var networkNoticeSent = false
    private var languageTag = "es-ES"
    private var sessionToken = 0
    private var pendingSegmentReset = false

    val isActive: Boolean get() = active

    private val restartRunnable = Runnable {
        restartScheduled = false
        if (active) startListeningNow()
    }

    /** Inicia (o confirma) la sesión de dictado continuo. Devuelve false si no hay servicio. */
    fun start(language: String = "es-ES"): Boolean {
        if (active) return true
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.w(TAG, "No hay servicio de reconocimiento de voz disponible")
            return false
        }
        languageTag = language
        active = true
        listening = false
        committed = ""
        partial = ""
        lastPublished = ""
        consecutiveErrors = 0
        restartScheduled = false
        networkNoticeSent = false
        pendingSegmentReset = false
        sessionToken++
        if (!createRecognizer()) {
            active = false
            return false
        }
        Log.i(TAG, "Sesión de dictado iniciada (idioma=$languageTag)")
        startListeningNow()
        return true
    }

    /** Detiene la sesión explícitamente y devuelve el texto completo reconocido. */
    fun stop(): String {
        val finalText = composed()
        if (!active && recognizer == null) return finalText
        active = false
        listening = false
        sessionToken++
        mainHandler.removeCallbacks(restartRunnable)
        restartScheduled = false
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {
        }
        destroyRecognizer()
        Log.i(TAG, "Sesión de dictado detenida; ${finalText.length} caracteres")
        return finalText
    }

    private fun createRecognizer(): Boolean {
        destroyRecognizer()
        return try {
            val r = SpeechRecognizer.createSpeechRecognizer(context)
            r.setRecognitionListener(this)
            recognizer = r
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo crear el reconocedor", e)
            recognizer = null
            false
        }
    }

    private fun destroyRecognizer() {
        val r = recognizer
        recognizer = null
        listening = false
        try {
            r?.destroy()
        } catch (_: Exception) {
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            // Sesión continua por segmentos: sin estos tiempos Google cierra y
            // reabre el micrófono cada ~5 s de silencio (con pitidos y cortes).
            // 5 min es el máximo que acepta el servicio; el resto se reintenta solo.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300_000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000)
        }

    private fun startListeningNow() {
        if (!active) return
        var r = recognizer
        if (r == null) {
            if (!createRecognizer()) {
                scheduleRestart(900)
                return
            }
            r = recognizer
        }
        if (r == null) return
        pendingSegmentReset = false
        try {
            r.startListening(buildIntent())
            listening = true
            Log.d(TAG, "Escuchando…")
        } catch (e: Exception) {
            Log.w(TAG, "startListening falló: ${e.message}")
            destroyRecognizer()
            scheduleRestart(700)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!active || restartScheduled) return
        restartScheduled = true
        mainHandler.postDelayed(restartRunnable, delayMs.coerceAtLeast(80))
    }

    private fun composed(): String {
        if (committed.isEmpty()) return partial
        if (partial.isEmpty()) return committed
        return joinSegments(committed, partial)
    }

    private fun joinSegments(left: String, right: String): String {
        val l = left.trimEnd()
        val r = right.trimStart()
        if (l.isEmpty()) return r
        if (r.isEmpty()) return l
        val noSpace = l.last() in "¿¡([{\"'/-" || r.first() in ".,;:!?)]}"
        return if (noSpace) l + r else "$l $r"
    }

    private fun publish() {
        val text = composed()
        if (text != lastPublished) {
            lastPublished = text
            callbacks.onDictationText(text)
        }
    }

    private fun commitSegment(segment: String) {
        val seg = segment.trim()
        if (seg.isNotEmpty()) committed = joinSegments(committed, seg)
        partial = ""
        publish()
    }

    /** Confirma el segmento actual antes de empezar otro o de cerrar la sesión. */
    private fun commitPartial() {
        if (partial.isNotBlank()) commitSegment(partial)
    }

    private fun extract(bundle: Bundle?): String? {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return null
        return list.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ RecognitionListener
    override fun onReadyForSpeech(params: Bundle?) {
        if (!active) return
        consecutiveErrors = 0
        listening = true
    }

    override fun onBeginningOfSpeech() {
        // No confirmamos aquí: en una misma sesión continua Google emite varios
        // onBeginningOfSpeech/onEndOfSpeech (pausas, ruido) sin cerrar el
        // segmento, y sus parciales siguen siendo acumulativos. Confirmar aquí
        // duplicaba el prefijo ya dictado.
    }

    override fun onRmsChanged(rmsdB: Float) {}

    override fun onBufferReceived(buffer: ByteArray?) {}

    override fun onEndOfSpeech() {}

    override fun onError(error: Int) {
        if (!active) return
        listening = false
        Log.d(TAG, "onError($error) consecutive=$consecutiveErrors")
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                // Silencio o frase no reconocida: confirmamos lo ya dictado y seguimos.
                consecutiveErrors = 0
                commitPartial()
                scheduleRestart(120)
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                consecutiveErrors++
                commitPartial()
                destroyRecognizer()
                scheduleRestart(300)
            }
            SpeechRecognizer.ERROR_CLIENT -> {
                consecutiveErrors++
                commitPartial()
                if (consecutiveErrors >= 3) {
                    destroyRecognizer()
                    scheduleRestart(500)
                } else {
                    scheduleRestart(180)
                }
            }
            SpeechRecognizer.ERROR_AUDIO -> {
                consecutiveErrors++
                commitPartial()
                destroyRecognizer()
                scheduleRestart(500)
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                consecutiveErrors++
                commitPartial()
                if (!networkNoticeSent && consecutiveErrors >= 2) {
                    networkNoticeSent = true
                    callbacks.onDictationNotice("Sin conexión para el dictado; reintentando…")
                }
                val delay = (700L * consecutiveErrors).coerceAtMost(4000L)
                scheduleRestart(delay)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                val finalText = stop()
                callbacks.onDictationError("Concede el permiso de micrófono para dictar")
                Log.w(TAG, "Dictado sin permiso de micrófono (texto parcial ${finalText.length} caracteres)")
            }
            else -> {
                consecutiveErrors++
                commitPartial()
                destroyRecognizer()
                scheduleRestart((600L * consecutiveErrors).coerceAtMost(3500L))
            }
        }
    }

    override fun onResults(results: Bundle?) {
        if (!active) return
        listening = false
        consecutiveErrors = 0
        networkNoticeSent = false
        pendingSegmentReset = false
        val segment = extract(results) ?: partial
        if (segment.isNotBlank()) commitSegment(segment) else {
            partial = ""
            publish()
        }
        Log.d(TAG, "Resultado final; texto=${committed.length} caracteres")
        // Reanudar de inmediato para no dejar silencios entre frases.
        scheduleRestart(140)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (!active) return
        consecutiveErrors = 0
        networkNoticeSent = false
        val segment = extract(partialResults)
        if (segment == null) {
            // Google avisa del fin de un segmento con un parcial vacío antes
            // de empezar el siguiente (tras una pausa larga). Confirmamos el
            // anterior cuando llegue el primer texto del nuevo segmento, no
            // aquí, para no perderlo si el servicio se recupera sin cambiar.
            if (partial.isNotEmpty()) pendingSegmentReset = true
            return
        }
        if (pendingSegmentReset) {
            if (partial.isNotEmpty()) {
                committed = joinSegments(committed, partial)
            }
            pendingSegmentReset = false
        }
        // Dentro del mismo segmento el parcial puede crecer, acortarse o
        // revisar palabras anteriores (p. ej. añadir la primera palabra que
        // faltaba o cambiar mayúsculas/acentos); siempre sustituye al parcial.
        partial = segment
        publish()
    }

    override fun onEvent(eventType: Int, params: Bundle?) {}

    companion object {
        private const val TAG = "PocketLinkDictation"
    }
}
