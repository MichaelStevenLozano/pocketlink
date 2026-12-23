package com.michaellozano.pocketlink.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.widget.ImageView
import android.widget.TextView

object Palette {
    const val PAPER = 0xFFF4F0E6.toInt()
    const val PAPER_CARD = 0xFFFBF8F1.toInt()
    const val INK = 0xFF17191F.toInt()
    const val INK_SECONDARY = 0xFF5B5E66.toInt()
    const val COBALT = 0xFF2E4BFF.toInt()
    const val CORAL = 0xFFFF6B45.toInt()
    const val BUTTER = 0xFFF6D96B.toInt()
    const val MINT = 0xFFBFE5CE.toInt()
    const val CARD_MIC_START = 0xFFFFFFFF.toInt()
    const val CARD_MIC_END = 0xFFE7ECFF.toInt()
    const val CARD_CAM_START = 0xFFFFFFFF.toInt()
    const val CARD_CAM_END = 0xFFFFE5DC.toInt()
    const val CARD_DICT_START = 0xFFFFFFFF.toInt()
    const val CARD_DICT_END = 0xFFFAEDC7.toInt()
    const val CARD_STROKE = 0x1A17191F
    const val CREAM = 0xFFF4F0E6.toInt()
    const val CREAM_MUTED = 0xB8F4F0E6.toInt()
    const val INK_MUTED = 0x8F17191F.toInt()
}

fun Context.dp(value: Number): Int = (value.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun Context.dpF(value: Number): Float = value.toFloat() * resources.displayMetrics.density

fun roundedBg(
    context: Context,
    colors: IntArray,
    radiusDp: Number,
    orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR,
    strokeWidthDp: Number = 0f,
    strokeColor: Int = 0,
    radii: FloatArray? = null
): GradientDrawable {
    val d = GradientDrawable()
    if (colors.size >= 2) {
        d.colors = colors
        d.orientation = orientation
    } else {
        d.setColor(colors.firstOrNull() ?: Palette.PAPER)
    }
    if (radii != null) d.cornerRadii = radii else d.cornerRadius = context.dpF(radiusDp)
    if (strokeWidthDp.toFloat() > 0f) d.setStroke(context.dp(strokeWidthDp), strokeColor)
    return d
}

fun ripple(bg: Drawable, rippleColor: Int): Drawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), bg, null)

fun TextView.applyStyle(fontRes: Int, sizeSp: Float, color: Int, letterSpacingEm: Float = 0f) {
    typeface = resources.getFont(fontRes)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (letterSpacingEm != 0f) letterSpacing = letterSpacingEm
}

fun Context.tintedIcon(resId: Int, sizeDp: Number, tint: Int): ImageView =
    ImageView(this).apply {
        setImageResource(resId)
        setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = android.view.ViewGroup.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

fun enableLightSystemBars(window: Window) {
    @Suppress("DEPRECATION")
    window.decorView.systemUiVisibility =
        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        // insetsController solo existe cuando la decor view ya está creada; se aplica en cuanto se pueda.
        window.decorView.post {
            window.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        }
    }
}
