package com.michaellozano.pocketlink

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Pulsa el micrófono de Gboard por nosotros cuando se abre la pantalla de dictado.
 *
 * Estrategia:
 *  1. Busca en las ventanas de accesibilidad el botón de dictado por voz de Gboard
 *     (por id, descripción o texto) y lo pulsa.
 *  2. Si el nodo existe pero no admite clic, toca su centro con un gesto.
 *  3. Si Gboard no expone el botón en el árbol, toca la esquina superior derecha de su
 *     barra de herramientas (donde Gboard dibuja el micrófono) mediante un gesto.
 */
class GboardAccessibilityService : AccessibilityService() {

    private data class Candidate(val node: AccessibilityNodeInfo?, val bounds: Rect?, val reason: String)

    private val handler = Handler(Looper.getMainLooper())
    private var attemptId = 0
    private var attemptCallback: ((Boolean) -> Unit)? = null
    private var attemptCount = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Servicio de accesibilidad conectado")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No necesitamos reaccionar a eventos: consultamos el árbol cuando hace falta.
    }

    override fun onInterrupt() {
        handler.removeCallbacksAndMessages(null)
        attemptCallback = null
    }

    private fun requestVoiceTyping(callback: (Boolean) -> Unit) {
        handler.removeCallbacksAndMessages(null)
        attemptId++
        val id = attemptId
        attemptCount = 0
        attemptCallback = callback
        handler.postDelayed({ attempt(id) }, 260)
    }

    private fun finish(id: Int, success: Boolean) {
        if (id != attemptId) return
        handler.removeCallbacksAndMessages(null)
        val callback = attemptCallback
        attemptCallback = null
        callback?.invoke(success)
    }

    private fun attempt(id: Int) {
        if (id != attemptId) return
        attemptCount++

        val candidate = findVoiceCandidate()
        if (candidate != null) {
            var clicked = false
            var node: AccessibilityNodeInfo? = candidate.node
            var depth = 0
            while (node != null && depth < 4 && !clicked) {
                if (node.isClickable && node.isEnabled) {
                    clicked = try {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } catch (_: Exception) {
                        false
                    }
                }
                if (clicked) break
                node = try {
                    node.parent
                } catch (_: Exception) {
                    null
                }
                depth++
            }
            if (!clicked && candidate.bounds != null && candidate.bounds.width() > 0) {
                clicked = tapPoint(candidate.bounds.exactCenterX(), candidate.bounds.exactCenterY())
            }
            if (clicked) {
                Log.i(TAG, "Micrófono de Gboard pulsado (${candidate.reason}, intento $attemptCount)")
                finish(id, true)
                return
            }
        }

        if (attemptCount >= MAX_ATTEMPTS) {
            val imeWindow = gboardImeWindow()
            if (imeWindow != null) {
                val bounds = Rect()
                imeWindow.getBoundsInScreen(bounds)
                val x = bounds.right - dp(24)
                val y = bounds.top + dp(22)
                val ok = tapPoint(x.toFloat(), y.toFloat())
                Log.i(TAG, "Gesto de respaldo sobre Gboard bounds=$bounds tap=($x,$y) ok=$ok")
                finish(id, ok)
            } else {
                Log.i(TAG, "No se encontró la ventana de Gboard tras $attemptCount intentos")
                finish(id, false)
            }
            return
        }
        handler.postDelayed({ attempt(id) }, 240)
    }

    private fun findVoiceCandidate(): Candidate? {
        val windows: List<AccessibilityWindowInfo> = try {
            windows ?: return null
        } catch (_: Exception) {
            return null
        }
        for (window in windows) {
            val root = try {
                window.root
            } catch (_: Exception) {
                null
            } ?: continue
            val pkg = root.packageName?.toString() ?: continue
            val isIme = try {
                window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } catch (_: Exception) {
                false
            }
            if (!isIme && pkg != GBOARD_PACKAGE) continue
            if (pkg != GBOARD_PACKAGE) continue
            val candidate = searchTree(root)
            if (candidate != null) return candidate
        }
        return null
    }

    private fun searchTree(root: AccessibilityNodeInfo): Candidate? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var best: Candidate? = null
        while (queue.isNotEmpty() && visited < 1200) {
            val node = queue.removeFirst()
            visited++
            val id = (node.viewIdResourceName ?: "").lowercase()
            val desc = (node.contentDescription?.toString() ?: "").lowercase()
            val text = (node.text?.toString() ?: "").lowercase()
            val haystack = "$id $desc $text"
            if (haystack.isNotBlank() && (haystack.contains("voice") || haystack.contains("dictat") || haystack.contains("voz") ||
                        haystack.contains("mic") || haystack.contains("hablar") || haystack.contains("speech"))
            ) {
                val isSettings = haystack.contains("setting") || haystack.contains("ajuste") || haystack.contains("preference")
                val strongId = id.startsWith(GBOARD_PACKAGE) && (id.contains("voice") || id.contains("mic") || id.contains("dictat") || id.contains("speech"))
                val strongDesc = !isSettings && (desc.contains("voice typing") || desc.contains("voice input") ||
                        desc.contains("dictar") || desc.contains("dictado") || desc.contains("microphone") ||
                        desc.contains("micrófono") || desc == "voz" || desc.contains("voice"))
                if (!isSettings && (strongId || strongDesc)) {
                    val bounds = Rect()
                    try {
                        node.getBoundsInScreen(bounds)
                    } catch (_: Exception) {
                    }
                    // Evitamos botones gigantes (p. ej. una tarjeta entera) o invisibles.
                    if (bounds.width() in 1..dp(220) && bounds.height() in 1..dp(220)) {
                        Log.i(TAG, "Candidato Gboard: id=$id desc='$desc' text='$text' clickable=${node.isClickable} bounds=$bounds")
                        val candidate = Candidate(node, Rect(bounds), if (strongId) "id" else "desc")
                        if (node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                            return candidate
                        }
                        if (best == null) best = candidate
                    }
                }
            }
            val childCount = try {
                node.childCount
            } catch (_: Exception) {
                0
            }
            for (i in 0 until childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                }
                if (child != null) queue.add(child)
            }
        }
        return best
    }

    private fun gboardImeWindow(): AccessibilityWindowInfo? {
        val ws = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return null
        for (w in ws) {
            try {
                if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val pkg = w.root?.packageName?.toString()
                if (pkg == GBOARD_PACKAGE) return w
                // En algunos dispositivos root puede ser null; si el título sugiere Gboard, sirve igual.
                val title = w.title?.toString()?.lowercase() ?: ""
                if (title.contains("gboard") || title.contains("google")) return w
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun tapPoint(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 55)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo enviar el gesto", e)
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val TAG = "PocketLinkA11y"
        private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
        private const val MAX_ATTEMPTS = 8

        @Volatile
        private var instance: GboardAccessibilityService? = null

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, GboardAccessibilityService::class.java)
            val enabled = try {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            } catch (_: Exception) {
                0
            }
            if (enabled != 1) return false
            val services = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return services.split(':').any { entry ->
                val comp = ComponentName.unflattenFromString(entry.trim())
                comp != null && comp.packageName == expected.packageName && comp.className == expected.className
            }
        }

        /** Devuelve false si el servicio no está activo; si true, callback llegará en el hilo principal. */
        fun requestVoiceTyping(callback: (Boolean) -> Unit): Boolean {
            val service = instance ?: return false
            service.requestVoiceTyping(callback)
            return true
        }
    }
}
