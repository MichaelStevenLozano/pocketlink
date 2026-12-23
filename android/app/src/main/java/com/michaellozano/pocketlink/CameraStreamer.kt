package com.michaellozano.pocketlink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import kotlin.math.abs

/**
 * Cámara del teléfono -> MediaCodec (H.264 por hardware) -> WebSocket.
 *
 * - Un HandlerThread serializa las operaciones de Camera2.
 * - Un hilo dedicado extrae los fotogramas H.264 del codificador.
 * - La vista previa es opcional: si la app pasa a segundo plano se sigue emitiendo vídeo.
 */
class CameraStreamer(private val context: Context, private val engine: LinkEngine) {

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handlerThread = HandlerThread("pocketlink-camera").apply { start() }
    private val handler = Handler(handlerThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var generation = 0

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var drainThread: Thread? = null

    @Volatile
    private var drainRunning = false

    private var previewTexture: SurfaceTexture? = null
    private var requestedLens = "back"
    private var requestedQuality = "hd"
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var continuousAf = false
    private var fpsRange: Range<Int> = Range(30, 30)

    @Volatile
    private var sensorOrientation: Int = 90

    @Volatile
    private var configBytes: ByteArray = ByteArray(0)
    private val configLock = Any()

    @Volatile
    private var closed = false

    @Volatile
    var streamWidth: Int = 1280
        private set

    @Volatile
    var streamHeight: Int = 720
        private set

    @Volatile
    var serverRotation: Int = 90
        private set

    @Volatile
    var active: Boolean = false
        private set

    fun currentGeneration(): Int = generation

    // ------------------------------------------------------------------ API principal
    fun start(lens: String, quality: String, texture: SurfaceTexture?) {
        requestedLens = lens
        requestedQuality = quality
        handler.post {
            if (!closed) startInternal(lens, quality, texture)
        }
    }

    fun stop() {
        handler.post { stopInternalLocked() }
    }

    fun close() {
        closed = true
        handler.post { stopInternalLocked() }
        handlerThread.quitSafely()
    }

    /** Recalcula la rotación tras girar el teléfono y avisa al motor. */
    fun updateRotation() {
        handler.post { refreshRotation(notify = true) }
    }

    fun previewInfo(): PreviewInfo {
        val rot = computeServerRotation(sensorOrientation, displayRotationDegrees())
        return PreviewInfo(streamWidth, streamHeight, rot, requestedLens == "front")
    }

    // ------------------------------------------------------------------ apertura
    @SuppressLint("MissingPermission")
    private fun startInternal(lensWanted: String, quality: String, texture: SurfaceTexture?) {
        stopInternalLocked()
        if (closed) return
        val gen = ++generation
        requestedLens = lensWanted
        requestedQuality = quality
        previewTexture = texture

        val wantedFacing = if (lensWanted == "front") CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = pickCameraId(wantedFacing)
        if (cameraId == null) {
            failAndCleanup(gen, if (lensWanted == "front") "Este teléfono no tiene cámara frontal" else "No se encontró la cámara trasera")
            return
        }
        val chars: CameraCharacteristics = try {
            manager.getCameraCharacteristics(cameraId)
        } catch (e: Exception) {
            failAndCleanup(gen, "No se pudo consultar la cámara: ${e.message}")
            return
        }
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        lensFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: wantedFacing
        val size = chooseSize(chars, quality)
        streamWidth = size.first
        streamHeight = size.second
        fpsRange = chooseFpsRange(chars, 30)
        continuousAf = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
        refreshRotation(notify = false)
        val generationAtStart = gen
        mainHandler.post { if (generationAtStart == generation) engine.onCameraPreviewChanged(generationAtStart) }

        try {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (gen != generation || closed) {
                            try {
                                camera.close()
                            } catch (_: Exception) {
                            }
                            return
                        }
                        cameraDevice = camera
                        try {
                            createEncoderAndSession(gen, camera)
                        } catch (e: Exception) {
                            Log.w(TAG, "No se pudo preparar el codificador", e)
                            failAndCleanup(gen, "No se pudo iniciar el codificador de vídeo: ${e.message ?: "error"}")
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        if (gen != generation) {
                            try {
                                camera.close()
                            } catch (_: Exception) {
                            }
                            return
                        }
                        failAndCleanup(gen, "La cámara se desconectó")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        if (gen != generation) {
                            try {
                                camera.close()
                            } catch (_: Exception) {
                            }
                            return
                        }
                        failAndCleanup(gen, "Error de la cámara ($error)")
                    }
                },
                handler
            )
        } catch (e: SecurityException) {
            failAndCleanup(gen, "Permiso de cámara denegado")
        } catch (e: Exception) {
            failAndCleanup(gen, "No se pudo abrir la cámara: ${e.message ?: "error"}")
        }
    }

    private fun pickCameraId(wantedFacing: Int): String? {
        var fallback: String? = null
        for (id in manager.cameraIdList) {
            try {
                val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                if (facing == wantedFacing) return id
                if (facing == CameraCharacteristics.LENS_FACING_BACK || facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    if (fallback == null) fallback = id
                }
            } catch (_: Exception) {
            }
        }
        return fallback
    }

    private fun chooseSize(chars: CameraCharacteristics, quality: String): Pair<Int, Int> {
        val desired = if (quality == "sd") Pair(640, 480) else Pair(1280, 720)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        var sizes: List<Size> = map?.getOutputSizes(MediaCodec::class.java)?.toList() ?: emptyList()
        if (sizes.isEmpty()) {
            sizes = map?.getOutputSizes(ImageFormat.PRIVATE)?.toList() ?: emptyList()
        }
        if (sizes.isEmpty()) return desired
        val exact = sizes.firstOrNull { it.width == desired.first && it.height == desired.second }
        if (exact != null) return Pair(exact.width, exact.height)
        val targetArea = desired.first.toLong() * desired.second
        val targetAspect = desired.first.toFloat() / desired.second
        val aligned = sizes.filter { it.width % 16 == 0 && it.height % 16 == 0 }
        val pool = aligned.ifEmpty { sizes }
        val best = pool.minByOrNull { s ->
            val aspectDiff = abs(s.width.toFloat() / s.height - targetAspect)
            val areaDiff = abs(s.width.toLong() * s.height - targetArea).toDouble() / targetArea
            4.0 * aspectDiff + areaDiff
        } ?: return desired
        return if (best.width % 16 == 0 && best.height % 16 == 0) Pair(best.width, best.height) else desired
    }

    private fun chooseFpsRange(chars: CameraCharacteristics, fps: Int): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        if (ranges == null || ranges.isEmpty()) return Range(fps, fps)
        return ranges.filter { it.upper == fps }.maxByOrNull { it.lower }
            ?: ranges.minByOrNull { abs(it.upper - fps) }
            ?: Range(fps, fps)
    }

    private fun createEncoderAndSession(gen: Int, camera: CameraDevice) {
        val width = streamWidth
        val height = streamHeight
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (requestedQuality == "sd") 1_200_000 else 3_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = codec.createInputSurface()
        codec.start()
        encoder = codec
        encoderSurface = input
        synchronized(configLock) { configBytes = ByteArray(0) }

        val targets = ArrayList<Surface>(2)
        targets.add(input)
        val texture = previewTexture
        if (texture != null) {
            try {
                val ps = Surface(texture)
                previewSurface = ps
                targets.add(ps)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo usar la vista previa", e)
            }
        }

        drainRunning = true
        val dt = Thread({ drainLoop(codec, gen) }, "pocketlink-encoder").apply { isDaemon = true }
        drainThread = dt
        dt.start()

        @Suppress("DEPRECATION")
        camera.createCaptureSession(
            targets,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != generation || closed) {
                        try {
                            s.close()
                        } catch (_: Exception) {
                        }
                        return
                    }
                    session = s
                    try {
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        builder.addTarget(input)
                        previewSurface?.let { builder.addTarget(it) }
                        builder.set(CaptureRequest.CONTROL_MODE, android.hardware.camera2.CameraMetadata.CONTROL_MODE_AUTO)
                        builder.set(CaptureRequest.CONTROL_AE_MODE, android.hardware.camera2.CameraMetadata.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                        if (continuousAf) {
                            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                        s.setRepeatingRequest(builder.build(), null, handler)
                        active = true
                        refreshRotation(notify = false)
                        val rotation = serverRotation
                        mainHandler.post {
                            if (gen == generation) engine.onCameraReady(gen, width, height, rotation, requestedLens, requestedQuality)
                        }
                    } catch (e: Exception) {
                        failAndCleanup(gen, "No se pudo iniciar la cámara: ${e.message ?: "error"}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    failAndCleanup(gen, "La cámara rechazó la configuración de vídeo")
                }
            },
            handler
        )
    }

    // ------------------------------------------------------------------ codificador
    private fun drainLoop(codec: MediaCodec, gen: Int) {
        val info = MediaCodec.BufferInfo()
        try {
            while (drainRunning && gen == generation && !closed) {
                val index = try {
                    codec.dequeueOutputBuffer(info, 10_000)
                } catch (e: IllegalStateException) {
                    break
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val merged = mergeCodecConfig(codec.outputFormat)
                    if (merged.isNotEmpty()) synchronized(configLock) { configBytes = merged }
                } else if (index >= 0) {
                    val out = codec.getOutputBuffer(index)
                    if (out != null && info.size > 0) {
                        out.position(info.offset)
                        val data = ByteArray(info.size)
                        out.get(data, 0, info.size)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            synchronized(configLock) { configBytes = data.copyOf() }
                        } else if (gen == generation) {
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            var payload = data
                            if (key) {
                                val cfg = synchronized(configLock) { configBytes }
                                if (cfg.isNotEmpty() && !containsSps(data)) payload = cfg + data
                            }
                            engine.sendVideoFrame(if (key) 1 else 0, info.presentationTimeUs, payload)
                        }
                    }
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            if (gen == generation && !closed) {
                Log.w(TAG, "Error extrayendo vídeo", e)
                mainHandler.post { if (gen == generation) engine.onCameraError("Se perdió el vídeo de la cámara") }
            }
        }
    }

    private fun mergeCodecConfig(format: MediaFormat): ByteArray {
        var out = ByteArray(0)
        for (name in arrayOf("csd-0", "csd-1")) {
            val buf = format.getByteBuffer(name) ?: continue
            val dup = buf.duplicate()
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            out += arr
        }
        return out
    }

    /** ¿El primer NAL útil (ignorando AUD/SEI) ya es un SPS? */
    private fun containsSps(data: ByteArray): Boolean {
        var i = 0
        var checked = 0
        while (i + 4 <= data.size && checked < 4) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                val startLen = when {
                    data[i + 2].toInt() == 1 -> 3
                    data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                    else -> 0
                }
                if (startLen > 0 && i + startLen < data.size) {
                    val type = data[i + startLen].toInt() and 0x1F
                    if (type == 7) return true
                    if (type != 9 && type != 6) return false
                    checked++
                    i += startLen + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    // ------------------------------------------------------------------ rotación
    private fun displayRotationDegrees(): Int {
        return try {
            when (displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun computeServerRotation(sensorOrientationDeg: Int, displayDeg: Int): Int =
        ((sensorOrientationDeg + displayDeg) % 360 + 360) % 360

    private fun refreshRotation(notify: Boolean) {
        val newRotation = computeServerRotation(sensorOrientation, displayRotationDegrees())
        val changed = newRotation != serverRotation || notify
        serverRotation = newRotation
        if (notify && changed && active && !closed) {
            // Fuerza un keyframe para que el nuevo pipeline de ffmpeg arranque de inmediato.
            try {
                encoder?.setParameters(android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            } catch (_: Exception) {
            }
            val gen = generation
            mainHandler.post { if (gen == generation) engine.onCameraPreviewChanged(gen) }
        }
    }

    // ------------------------------------------------------------------ limpieza
    private fun stopInternalLocked() {
        generation++
        active = false
        drainRunning = false
        val gen = generation

        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        val codec = encoder
        encoder = null
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        val dt = drainThread
        drainThread = null
        if (dt != null && dt !== Thread.currentThread()) {
            try {
                dt.join(260)
            } catch (_: InterruptedException) {
            }
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        try {
            encoderSurface?.release()
        } catch (_: Exception) {
        }
        encoderSurface = null
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        previewTexture = null
        synchronized(configLock) { configBytes = ByteArray(0) }
        if (gen != generation) return
    }

    private fun failAndCleanup(gen: Int, message: String) {
        if (gen != generation) return
        stopInternalLocked()
        mainHandler.post { engine.onCameraError(message) }
    }

    companion object {
        private const val TAG = "PocketLinkCamera"
    }
}
