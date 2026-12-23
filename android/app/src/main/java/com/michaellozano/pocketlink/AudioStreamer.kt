package com.michaellozano.pocketlink

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Captura PCM s16le mono a 48 kHz y lo envía en paquetes de 20 ms.
 * El trabajo pesado ocurre en un hilo propio; la UI no se bloquea.
 */
class AudioStreamer(private val engine: LinkEngine, private val sampleRate: Int = 48000) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    var lastError: String? = null
        private set

    @Volatile
    private var running = false

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            lastError = "El micrófono no admite 48 kHz"
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, 9600)
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (e: Exception) {
            lastError = "No se pudo abrir el micrófono: ${e.message ?: "error desconocido"}"
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            lastError = "El micrófono del teléfono no está disponible"
            return false
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            rec.release()
            lastError = "No se pudo iniciar el micrófono: ${e.message ?: "permiso denegado"}"
            return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release()
            lastError = "El micrófono está ocupado por otra aplicación"
            return false
        }
        record = rec
        running = true
        val t = Thread({ loop(rec) }, "pocketlink-audio").apply { isDaemon = true }
        thread = t
        t.start()
        return true
    }

    private fun loop(rec: AudioRecord) {
        val chunk = 960 * 2 // 20 ms @ 48 kHz s16 mono
        val pcm = ByteArray(chunk)
        var seq = 0
        try {
            while (running) {
                val read = rec.read(pcm, 0, chunk, AudioRecord.READ_BLOCKING)
                if (!running) break
                if (read != chunk) continue
                val packet = ByteArray(5 + chunk)
                packet[0] = 1 // tipo audio
                packet[1] = (seq ushr 24).toByte()
                packet[2] = (seq ushr 16).toByte()
                packet[3] = (seq ushr 8).toByte()
                packet[4] = seq.toByte()
                System.arraycopy(pcm, 0, packet, 5, chunk)
                engine.sendAudioPacket(packet)
                engine.micLevel = computeLevel(pcm)
                seq++
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "Error leyendo micrófono", e)
                engine.postAudioError("Se perdió el micrófono: ${e.message ?: "error"}")
            }
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            rec.release()
            if (record === rec) record = null
        }
    }

    private fun computeLevel(pcm: ByteArray): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        // Una de cada cuatro muestras basta para el vúmetro.
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            sum += sample.toDouble() * sample
            count++
            i += 8
        }
        if (count == 0) return 0f
        val rms = sqrt(sum / count) / 32768.0
        return min(1.0, rms * 4.0).toFloat()
    }

    fun stop() {
        if (!running && record == null) return
        running = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(450)
            } catch (_: InterruptedException) {
            }
        }
        engine.micLevel = 0f
    }

    companion object {
        private const val TAG = "PocketLinkAudio"
    }
}
