package com.michaellozano.pocketlink

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.michaellozano.pocketlink.ui.Palette
import com.michaellozano.pocketlink.ui.applyStyle
import com.michaellozano.pocketlink.ui.dp
import com.michaellozano.pocketlink.ui.dpF
import com.michaellozano.pocketlink.ui.enableLightSystemBars
import com.michaellozano.pocketlink.ui.ripple
import com.michaellozano.pocketlink.ui.roundedBg
import android.window.OnBackInvokedDispatcher

/**
 * Pantalla de dictado: se superpone ligeramente al tablero (translúcida) para que la cámara
 * y la vista previa sigan vivas, muestra un campo de texto enfocado con Gboard y reenvía cada
 * cambio al PC, que lo escribe en la ventana activa.
 */
class DictationActivity : Activity() {

    private lateinit var engine: LinkEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var panel: LinearLayout
    private lateinit var editText: EditText
    private lateinit var stateLabel: TextView
    private lateinit var hintLabel: TextView
    private var handled = false
    private var suppressCallback = false
    private var latestText = ""
    private var started = false
    private var autoTriggered = false
    private var keyboardRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        enableLightSystemBars(window)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                finishWithDone()
            }
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0x9917191F.toInt())
            fitsSystemWindows = false
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                this@DictationActivity,
                intArrayOf(Palette.PAPER),
                radiusDp = 0f,
                radii = floatArrayOf(0f, 0f, 0f, 0f, dpF(30), dpF(30), dpF(30), dpF(30))
            )
            setPadding(dp(22), dp(14), dp(22), dp(20))
            elevation = dpF(10)
        }
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Cabecera: estado + título + acciones
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Palette.CORAL)
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
        }
        stateLabel = TextView(this).apply {
            text = "Abriendo Gboard…"
            applyStyle(R.font.archivo_medium, 12.5f, Palette.INK_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(7)
            }
        }
        stateRow.addView(dot)
        stateRow.addView(stateLabel)
        val title = TextView(this).apply {
            text = "Habla ahora"
            applyStyle(R.font.bricolage_semibold, 25f, Palette.INK)
            includeFontPadding = false
        }
        titleCol.addView(stateRow)
        titleCol.addView(title)

        val cancelBtn = Button(this).apply {
            text = "Cancelar"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 13.5f, Palette.INK_SECONDARY)
            background = ripple(roundedBg(this@DictationActivity, intArrayOf(Color.TRANSPARENT), 14f), 0x2617191F)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(46)
            minimumHeight = dp(46)
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { finishWithCancel() }
        }
        val doneBtn = Button(this).apply {
            text = "Listo"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 14f, Palette.CREAM)
            background = ripple(roundedBg(this@DictationActivity, intArrayOf(Palette.COBALT), 15f, strokeWidthDp = 1f, strokeColor = 0x14000000), 0x40FFFFFF)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(46)
            minimumHeight = dp(46)
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { finishWithDone() }
        }
        header.addView(titleCol)
        header.addView(cancelBtn)
        header.addView(doneBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4)
        })
        panel.addView(header)

        // Campo de texto donde Gboard inserta el dictado
        editText = EditText(this).apply {
            background = roundedBg(
                this@DictationActivity,
                intArrayOf(0xCCFFFFFF.toInt()),
                radiusDp = 16f,
                strokeWidthDp = 1f,
                strokeColor = 0x1F17191F
            )
            applyStyle(R.font.archivo_regular, 19f, Palette.INK)
            hint = "Lo que dictas aparece aquí…"
            setHintTextColor(0x6617191F)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setSingleLine(false)
            setHorizontallyScrolling(false)
            maxLines = 4
            minHeight = dp(88)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = true
            isFocusableInTouchMode = true
            setShowSoftInputOnFocus(true)
            setSelectAllOnFocus(false)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString() ?: ""
                if (text == latestText) return
                latestText = text
                engine.sendDictationUpdate(text)
            }
        })
        panel.addView(editText)

        hintLabel = TextView(this).apply {
            text = "Gboard se abre automáticamente. Si no, toca su micrófono."
            applyStyle(R.font.archivo_regular, 12f, 0xB35B5E66.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(9)
            }
        }
        panel.addView(hintLabel)
        setContentView(root)

        // Relleno superior según la barra de estado / recorte de pantalla
        val baseTop = dp(14)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val top = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
            panel.setPadding(dp(22), baseTop + top, dp(22), dp(20))
            insets
        }
        root.requestApplyInsets()

        engine = (application as PocketLinkApp).engine
        engine.bindDictationActivity(this, intent.getIntExtra(EXTRA_TOKEN, -1))
        if (isFinishing) return

        editText.requestFocus()
        mainHandler.postDelayed({ showKeyboard() }, 130)
        mainHandler.postDelayed({ showKeyboard() }, 380)
        mainHandler.postDelayed({ attemptAutoVoiceTyping() }, 520)
    }

    override fun onStart() {
        super.onStart()
        started = true
    }

    override fun onStop() {
        super.onStop()
        started = false
        if (!handled && !suppressCallback) {
            mainHandler.postDelayed({
                if (!started && !handled && !suppressCallback && !isFinishing) finishWithDone()
            }, 450)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !keyboardRequested && !handled && !isFinishing) {
            mainHandler.postDelayed({ showKeyboard() }, 80)
        }
    }

    private fun showKeyboard() {
        if (handled || isFinishing) return
        if (!editText.hasFocus()) editText.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val shown = imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        if (shown) keyboardRequested = true
    }

    private fun attemptAutoVoiceTyping() {
        if (handled || isFinishing || autoTriggered) return
        autoTriggered = true
        if (!GboardAccessibilityService.isEnabled(this)) {
            stateLabel.text = "Toca el micrófono de Gboard"
            hintLabel.text = "El auto-dictado está desactivado. Toca el micrófono de Gboard; el texto llegará igual a tu PC."
            return
        }
        stateLabel.text = "Abriendo el micrófono de Gboard…"
        val requested = GboardAccessibilityService.requestVoiceTyping { success ->
            if (isFinishing || isDestroyed) return@requestVoiceTyping
            if (success) {
                stateLabel.text = "Escuchando con Gboard"
                hintLabel.text = "Habla con naturalidad. Pulsa «Listo» al terminar."
            } else {
                stateLabel.text = "Toca el micrófono de Gboard"
                hintLabel.text = "No se encontró el botón automáticamente. Toca el micrófono en Gboard; el texto llegará igual a tu PC."
            }
        }
        if (!requested) {
            stateLabel.text = "Toca el micrófono de Gboard"
            hintLabel.text = "Toca el micrófono en Gboard; el texto llegará igual a tu PC."
        }
    }

    fun finishWithDone() {
        if (handled) return
        handled = true
        engine.onDictationFinished(this, latestText, cancelled = false)
        finish()
    }

    fun finishWithCancel() {
        if (handled) return
        handled = true
        engine.onDictationFinished(this, latestText, cancelled = true)
        finish()
    }

    fun finishSilently() {
        suppressCallback = true
        handled = true
        finish()
    }

    companion object {
        const val EXTRA_TOKEN = "dictation_token"
    }

    @Deprecated("Compatibilidad con Android 8–12")
    override fun onBackPressed() {
        finishWithDone()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (::engine.isInitialized) {
            if (!handled && !suppressCallback) {
                handled = true
                engine.onDictationFinished(this, latestText, cancelled = false)
            }
            engine.unbindDictationActivity(this)
        }
        super.onDestroy()
    }
}
