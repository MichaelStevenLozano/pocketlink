package com.michaellozano.pocketlink

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.michaellozano.pocketlink.ui.Palette
import com.michaellozano.pocketlink.ui.applyStyle
import com.michaellozano.pocketlink.ui.dp
import com.michaellozano.pocketlink.ui.ripple
import com.michaellozano.pocketlink.ui.roundedBg

/** Diálogo para introducir el código de 6 dígitos que muestra el PC. */
class PairingDialog(
    private val activity: Activity,
    firstRequest: PairingRequest,
    private val onCancel: () -> Unit,
    private val onSubmit: (String) -> Unit
) {
    private val dialog = Dialog(activity)
    private lateinit var codeInput: EditText
    private lateinit var errorLabel: TextView
    private lateinit var submitBtn: Button
    private lateinit var titleLabel: TextView
    private var shownSeq: Long = firstRequest.attemptSeq
    private var suppressCancel = false
    private var submitting = false

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(false)
        build()
        dialog.setOnCancelListener { if (!suppressCancel) onCancel() }
        update(firstRequest)
    }

    private fun build() {
        val ctx = activity
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(ctx, intArrayOf(Palette.PAPER), 28f)
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(20))
        }
        val kicker = TextView(ctx).apply {
            text = "Vincular teléfono y PC"
            applyStyle(R.font.archivo_medium, 12.5f, Palette.INK_SECONDARY)
        }
        titleLabel = TextView(ctx).apply {
            applyStyle(R.font.bricolage_semibold, 24f, Palette.INK)
            setLineSpacing(0f, 1.0f)
            setPadding(0, ctx.dp(2), 0, 0)
        }
        val body = TextView(ctx).apply {
            text = "Escribe el código de 6 dígitos que aparece en la pantalla de tu PC."
            applyStyle(R.font.archivo_regular, 13.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.18f)
            setPadding(0, ctx.dp(8), 0, ctx.dp(14))
        }
        codeInput = EditText(ctx).apply {
            filters = arrayOf(InputFilter.LengthFilter(6))
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            applyStyle(R.font.bricolage_bold, 28f, Palette.INK)
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
            background = roundedBg(
                ctx, intArrayOf(0xCCFFFFFF.toInt()), 16f, strokeWidthDp = 1f, strokeColor = 0x3317191F
            )
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            setSelectAllOnFocus(false)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submit()
                    true
                } else {
                    false
                }
            }
        }
        codeInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (submitting) return
                if (errorLabel.visibility == View.VISIBLE) {
                    errorLabel.visibility = View.GONE
                }
            }
        })
        errorLabel = TextView(ctx).apply {
            applyStyle(R.font.archivo_medium, 12.5f, 0xFF9A3A1F.toInt())
            visibility = View.GONE
            setPadding(0, ctx.dp(8), 0, 0)
        }
        val buttons = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(16), 0, 0)
        }
        val cancelBtn = Button(ctx).apply {
            text = "Cancelar"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 13.5f, Palette.INK_SECONDARY)
            background = ripple(roundedBg(ctx, intArrayOf(Color.TRANSPARENT), 14f), 0x2617191F)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = ctx.dp(46)
            setPadding(ctx.dp(14), 0, ctx.dp(14), 0)
            setOnClickListener {
                if (!submitting) {
                    dialog.dismiss()
                    onCancel()
                }
            }
        }
        submitBtn = Button(ctx).apply {
            text = "Vincular"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 14f, Palette.CREAM)
            background = ripple(roundedBg(ctx, intArrayOf(Palette.COBALT), 15f), 0x40FFFFFF)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = ctx.dp(46)
            setPadding(ctx.dp(20), 0, ctx.dp(20), 0)
            setOnClickListener { submit() }
        }
        buttons.addView(cancelBtn)
        buttons.addView(submitBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(6)
        })

        panel.addView(kicker)
        panel.addView(titleLabel)
        panel.addView(body)
        panel.addView(codeInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(errorLabel)
        panel.addView(buttons)

        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val metrics = ctx.resources.displayMetrics
            setLayout((metrics.widthPixels * 0.88f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun submit() {
        if (submitting) return
        val code = codeInput.text?.toString()?.filter { it.isDigit() } ?: ""
        if (code.length != 6) {
            errorLabel.text = "El código tiene 6 dígitos."
            errorLabel.visibility = View.VISIBLE
            return
        }
        submitting = true
        errorLabel.visibility = View.GONE
        submitBtn.isEnabled = false
        submitBtn.text = "Comprobando…"
        onSubmit(code)
    }

    fun update(request: PairingRequest) {
        titleLabel.text = request.pcName.ifBlank { "Tu PC" }
        if (request.attemptSeq != shownSeq) {
            shownSeq = request.attemptSeq
            submitting = false
            submitBtn.isEnabled = true
            submitBtn.text = "Vincular"
            val error = request.error
            if (!error.isNullOrBlank()) {
                errorLabel.text = error
                errorLabel.visibility = View.VISIBLE
                codeInput.requestFocus()
                codeInput.selectAll()
            } else {
                errorLabel.visibility = View.GONE
            }
        }
    }

    fun show() {
        if (dialog.isShowing) return
        dialog.show()
        codeInput.requestFocus()
        codeInput.postDelayed({
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(codeInput, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    fun dismissQuietly() {
        suppressCancel = true
        try {
            dialog.dismiss()
        } catch (_: Exception) {
        }
    }

    fun isShowing(): Boolean = dialog.isShowing
}

/** Pequeño asistente para activar accesibilidad y el inicio sobre otras apps. */
class DictationSetupDialog(private val activity: Activity) {
    private val dialog = Dialog(activity)

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val ctx = activity
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(ctx, intArrayOf(Palette.PAPER), 28f)
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(20))
        }
        val title = TextView(ctx).apply {
            text = "Dictado automático"
            applyStyle(R.font.bricolage_semibold, 23f, Palette.INK)
        }
        val body = TextView(ctx).apply {
            text = "Para que Gboard se abra solo cuando pulsas el atajo en tu PC, activa estas dos opciones de PocketLink:"
            applyStyle(R.font.archivo_regular, 13.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.18f)
            setPadding(0, ctx.dp(6), 0, ctx.dp(14))
        }
        panel.addView(title)
        panel.addView(body)

        val accessibility = GboardAccessibilityService.isEnabled(ctx)
        val overlay = Settings.canDrawOverlays(ctx)
        panel.addView(
            stepRow(
                ctx,
                "Servicio de accesibilidad",
                if (accessibility) "Activado" else "Necesario para pulsar el micrófono de Gboard",
                accessibility,
                "Abrir"
            ) { openAccessibilitySettings() }
        )
        panel.addView(
            stepRow(
                ctx,
                "Mostrar sobre otras apps",
                if (overlay) "Activado" else "Permite abrir el dictado desde tu PC con la pantalla bloqueada",
                overlay,
                "Abrir"
            ) { openOverlaySettings() }
        )
        val note = TextView(ctx).apply {
            text = "La primera vez, Gboard pedirá permiso para usar el micrófono: acéptalo. La app ya tiene el suyo."
            applyStyle(R.font.archivo_regular, 12f, 0xB35B5E66.toInt())
            setLineSpacing(0f, 1.15f)
            setPadding(0, ctx.dp(12), 0, 0)
        }
        panel.addView(note)
        val close = Button(ctx).apply {
            text = "Cerrar"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 14f, Palette.CREAM)
            background = ripple(roundedBg(ctx, intArrayOf(Palette.INK), 15f), 0x40FFFFFF)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = ctx.dp(46)
            setPadding(ctx.dp(22), 0, ctx.dp(22), 0)
            setOnClickListener { dialog.dismiss() }
        }
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, ctx.dp(16), 0, 0)
            addView(close)
        }
        panel.addView(footer)
        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val metrics = ctx.resources.displayMetrics
            setLayout((metrics.widthPixels * 0.9f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun stepRow(
        ctx: Context,
        title: String,
        subtitle: String,
        done: Boolean,
        action: String,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(ctx, intArrayOf(0xCCFFFFFF.toInt()), 16f, strokeWidthDp = 1f, strokeColor = 0x1A17191F)
            setPadding(ctx.dp(14), ctx.dp(11), ctx.dp(10), ctx.dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ctx.dp(9)
            }
        }
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val t = TextView(ctx).apply {
            text = title
            applyStyle(R.font.archivo_semibold, 13.5f, Palette.INK)
        }
        val s = TextView(ctx).apply {
            text = subtitle
            applyStyle(R.font.archivo_regular, 11.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.1f)
        }
        texts.addView(t)
        texts.addView(s)
        val btn = Button(ctx).apply {
            text = if (done) "Hecho" else action
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 12f, if (done) Palette.INK_SECONDARY else Palette.CREAM)
            background = ripple(
                roundedBg(ctx, intArrayOf(if (done) Color.TRANSPARENT else Palette.COBALT), 12f),
                0x2617191F
            )
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = ctx.dp(38)
            setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
            isEnabled = !done
            setOnClickListener { onClick() }
        }
        row.addView(texts)
        row.addView(btn)
        return row
    }

    private fun openAccessibilitySettings() {
        try {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
        }
        dialog.dismiss()
    }

    private fun openOverlaySettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
        } catch (_: Exception) {
        }
        dialog.dismiss()
    }

    fun show() {
        dialog.show()
    }
}
