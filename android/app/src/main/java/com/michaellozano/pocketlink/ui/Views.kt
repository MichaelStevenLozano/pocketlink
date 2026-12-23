package com.michaellozano.pocketlink.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Interruptor tipo píldora, dibujado a medida para mantener el APK ligero y el estilo propio. */
class PillSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var accentColor: Int = Palette.COBALT
        set(value) {
            field = value
            invalidate()
        }

    private var checked = false
    private var fraction = 0f
    private var animator: ValueAnimator? = null
    private var listener: ((Boolean) -> Unit)? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val argb = ArgbEvaluator()
    private val trackRect = RectF()
    private val thumbRect = RectF()

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        minimumWidth = context.dp(60)
        minimumHeight = context.dp(48)
    }

    fun setOnCheckedChangeListener(block: ((Boolean) -> Unit)?) {
        listener = block
    }

    fun isChecked(): Boolean = checked

    fun setChecked(value: Boolean, animate: Boolean = true) {
        if (checked == value && ((value && fraction == 1f) || (!value && fraction == 0f))) return
        checked = value
        animator?.cancel()
        val target = if (value) 1f else 0f
        if (!animate || !isLaidOut) {
            fraction = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 190
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun performClick(): Boolean {
        val handled = super.performClick()
        if (!isEnabled) return handled
        val next = !checked
        setChecked(next, animate = true)
        listener?.invoke(next)
        return true
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.42f
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checked
        if (isEnabled) info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.className = "android.widget.Switch"
        event.isChecked = checked
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val trackW = dp(52f)
        val trackH = dp(32f)
        val left = (w - trackW) / 2f
        val top = (h - trackH) / 2f
        trackRect.set(left, top, left + trackW, top + trackH)
        val offColor = 0x2417191F
        val trackColor = argb.evaluate(fraction, offColor, accentColor) as Int
        paint.style = Paint.Style.FILL
        paint.color = trackColor
        canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, paint)
        // Borde sutil para que la pista apagada se lea sobre fondos claros.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = argb.evaluate(fraction, 0x2617191F, accentColor) as Int
        canvas.drawRoundRect(trackRect, trackH / 2f, trackH / 2f, paint)

        val thumbD = dp(26f)
        val margin = dp(3f)
        val travel = trackW - thumbD - margin * 2f
        val cx = left + margin + thumbD / 2f + travel * fraction
        val cy = top + trackH / 2f
        // Sombra suave
        paint.style = Paint.Style.FILL
        paint.color = 0x3317191F
        canvas.drawCircle(cx, cy + dp(1.2f), thumbD / 2f + dp(0.4f), paint)
        paint.color = 0xFFFBF8F1.toInt()
        canvas.drawCircle(cx, cy, thumbD / 2f, paint)
        thumbRect.set(cx - thumbD / 2f, cy - thumbD / 2f, cx + thumbD / 2f, cy + thumbD / 2f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = 0x1F17191F
        canvas.drawCircle(cx, cy, thumbD / 2f, paint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}

/** Vúmetro animado del micrófono; solo se anima cuando el micrófono transmite. */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var active = false
    private var phase = 0f
    private var lastFrameNs = 0L
    private var levelProvider: (() -> Float)? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val patterns = floatArrayOf(0.45f, 0.82f, 0.58f, 1.0f, 0.68f)
    private val barRect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setLevelProvider(provider: () -> Float) {
        levelProvider = provider
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        removeCallbacks(ticker)
        if (active) {
            lastFrameNs = System.nanoTime()
            postOnAnimation(ticker)
        } else {
            phase = 0f
            invalidate()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!active || !isAttachedToWindow) return
            val now = System.nanoTime()
            val dt = (now - lastFrameNs).coerceIn(0L, 100_000_000L) / 1e9f
            lastFrameNs = now
            phase += dt * 4.0f
            invalidate()
            postOnAnimation(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) {
            lastFrameNs = System.nanoTime()
            postOnAnimation(ticker)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val barW = 4f * d
        val gap = 3f * d
        val total = 5 * barW + 4 * gap
        val x0 = (width - total) / 2f
        val cy = height / 2f
        val level = (levelProvider?.invoke() ?: 0f).coerceIn(0f, 1f)
        for (i in 0 until 5) {
            val pat = patterns[i]
            val barH: Float
            val alpha: Int
            if (active) {
                val wave = 0.62f + 0.38f * sin(phase + i * 1.05f)
                val amp = 0.16f + level * 0.95f
                barH = 4f * d + 21f * d * min(1f, amp * pat * wave)
                alpha = 255
            } else {
                barH = floatArrayOf(5f, 9f, 6.5f, 11f, 7.5f)[i] * d
                alpha = 82
            }
            val x = x0 + i * (barW + gap)
            barRect.set(x, cy - barH / 2f, x + barW, cy + barH / 2f)
            paint.color = Palette.COBALT
            paint.alpha = alpha
            canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, paint)
        }
        paint.alpha = 255
    }
}

/** Ilustración del enlace teléfono ↔ PC. Se anima solo mientras busca al teléfono. */
class LinkLineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var connected = false
    private var attached = false
    private var phase = 0f
    private var lastFrameNs = 0L
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val curve = Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setConnected(value: Boolean) {
        if (connected == value) return
        connected = value
        removeCallbacks(ticker)
        if (value) {
            phase = 0f
        } else if (attached) {
            lastFrameNs = System.nanoTime()
            postOnAnimation(ticker)
        }
        invalidate()
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (connected || !attached) return
            val now = System.nanoTime()
            val dt = (now - lastFrameNs).coerceIn(0L, 100_000_000L) / 1e9f
            lastFrameNs = now
            phase = (phase + dt / 2.6f) % 1f
            invalidate()
            postOnAnimation(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (!connected) {
            lastFrameNs = System.nanoTime()
            postOnAnimation(ticker)
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun roundRect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, paint: Paint) {
        rect.set(l, t, r, b)
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    private fun bezier(t: Float, x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float): Pair<Float, Float> {
        val u = 1f - t
        val x = u * u * u * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t * x3
        val y = u * u * u * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t * y3
        return x to y
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < dp(120f) || h < dp(24f)) return
        val cy = h / 2f

        // Teléfono (nodo coral)
        val pw = dp(30f)
        val ph = dp(46f)
        val px = dp(4f)
        val py = cy - ph / 2f
        fill.color = Palette.CORAL
        roundRect(canvas, px, py, px + pw, py + ph, dp(9f), fill)
        stroke.color = Palette.INK
        stroke.strokeWidth = dp(2f)
        roundRect(canvas, px, py, px + pw, py + ph, dp(9f), stroke)
        fill.color = Palette.CREAM
        canvas.drawCircle(px + pw / 2f, py + ph - dp(7f), dp(1.8f), fill)

        // Portátil (nodo tinta)
        val lw = dp(54f)
        val lh = dp(34f)
        val lx = w - dp(4f) - lw
        val ly = cy - dp(25f)
        stroke.color = Palette.INK
        stroke.strokeWidth = dp(2.2f)
        roundRect(canvas, lx, ly, lx + lw, ly + lh, dp(6f), stroke)
        fill.color = Palette.COBALT
        roundRect(canvas, lx + dp(7f), ly + dp(7f), lx + lw - dp(7f), ly + lh - dp(7f), dp(3f), fill)
        stroke.color = Palette.INK
        stroke.strokeWidth = dp(2.4f)
        canvas.drawLine(lx - dp(7f), cy + dp(15f), lx + lw + dp(9f), cy + dp(15f), stroke)

        // Curva de enlace
        val x0 = px + pw + dp(4f)
        val y0 = cy - dp(2f)
        val x3 = lx - dp(12f)
        val y3 = cy - dp(2f)
        val x1 = w * 0.30f
        val y1 = cy - dp(30f)
        val x2 = w * 0.64f
        val y2 = cy - dp(30f)
        curve.reset()
        curve.moveTo(x0, y0)
        curve.cubicTo(x1, y1, x2, y2, x3, y3)

        if (connected) {
            stroke.color = Palette.COBALT
            stroke.strokeWidth = dp(2.6f)
            stroke.pathEffect = null
            canvas.drawPath(curve, stroke)
            val (mx, my) = bezier(0.5f, x0, y0, x1, y1, x2, y2, x3, y3)
            fill.color = Palette.PAPER
            canvas.drawCircle(mx, my, dp(6.4f), fill)
            fill.color = Palette.CORAL
            canvas.drawCircle(mx, my, dp(4.3f), fill)
        } else {
            stroke.color = Palette.COBALT
            stroke.alpha = 100
            stroke.strokeWidth = dp(2.2f)
            stroke.pathEffect = DashPathEffect(floatArrayOf(dp(3.5f), dp(6.5f)), phase * dp(24f))
            canvas.drawPath(curve, stroke)
            stroke.alpha = 255
            stroke.pathEffect = null
            val t = phase
            val (mx, my) = bezier(t, x0, y0, x1, y1, x2, y2, x3, y3)
            val fade = sin(PI * t).toFloat().coerceIn(0f, 1f)
            fill.color = Palette.CORAL
            fill.alpha = (60 + 195 * fade).toInt().coerceIn(0, 255)
            canvas.drawCircle(mx, my, dp(4.6f), fill)
            fill.alpha = 255
        }
    }
}

/** Contenedor con relación de aspecto fija (16:9 por defecto). */
class AspectRatioFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : android.widget.FrameLayout(context, attrs) {
    var aspectRatio: Float = 16f / 9f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (width / aspectRatio).toInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
    }
}

/**
 * Diseño adaptable sin recrear vistas:
 *  - Retrato: una columna (cabecera, héroe, banner, micrófono, cámara, dictado, pie).
 *  - Horizontal: cabecera arriba; izquierda [héroe, micrófono, dictado], derecha [cámara, pie].
 * Las vistas hijas nunca se desprenden, así que la vista previa de cámara sobrevive a la rotación.
 */
class DashboardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {

    var insetTop = 0
    var insetBottom = 0
    var insetLeft = 0
    var insetRight = 0

    var isLandscapeLayout: Boolean = false
        private set

    private val rects = Array(CHILD_COUNT) { Rect() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && width > dp(560)
        isLandscapeLayout = landscape
        val marginH = dp(if (landscape) 20 else 18)
        val left = insetLeft + marginH
        val right = width - insetRight - marginH
        val contentW = (right - left).coerceAtLeast(0)
        val top = insetTop + dp(if (landscape) 10 else 8)
        val bottomPad = insetBottom + dp(26)
        for (r in rects) r.setEmpty()

        fun visible(index: Int): Boolean = getChildAt(index).visibility != View.GONE

        fun measureChildAt(index: Int, childWidth: Int): Int {
            if (!visible(index)) return 0
            val child = getChildAt(index)
            child.measure(
                MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            )
            return child.measuredHeight
        }

        fun place(index: Int, l: Int, t: Int, r: Int, b: Int) {
            if (visible(index)) rects[index].set(l, t, r, b)
        }

        var totalHeight: Int
        if (!landscape) {
            val gap = dp(13)
            var y = top
            val headerH = measureChildAt(CHILD_HEADER, contentW)
            place(CHILD_HEADER, left, y, right, y + headerH)
            y += headerH + dp(9)

            val heroH = measureChildAt(CHILD_HERO, contentW)
            place(CHILD_HERO, left, y, right, y + heroH)
            y += heroH + gap

            if (visible(CHILD_BANNER)) {
                val bannerH = measureChildAt(CHILD_BANNER, contentW)
                place(CHILD_BANNER, left, y, right, y + bannerH)
                y += bannerH + gap
            }

            val micH = measureChildAt(CHILD_MIC, contentW)
            place(CHILD_MIC, left, y, right, y + micH)
            y += micH + dp(12)

            val camH = measureChildAt(CHILD_CAMERA, contentW)
            place(CHILD_CAMERA, left, y, right, y + camH)
            y += camH + dp(12)

            val dictH = measureChildAt(CHILD_DICTATION, contentW)
            place(CHILD_DICTATION, left, y, right, y + dictH)
            y += dictH + dp(14)

            val footerH = measureChildAt(CHILD_FOOTER, contentW)
            place(CHILD_FOOTER, left, y, right, y + footerH)
            y += footerH
            totalHeight = y + bottomPad
        } else {
            var y = top
            val headerH = measureChildAt(CHILD_HEADER, contentW)
            place(CHILD_HEADER, left, y, right, y + headerH)
            y += headerH + dp(8)
            if (visible(CHILD_BANNER)) {
                val bannerH = measureChildAt(CHILD_BANNER, contentW)
                place(CHILD_BANNER, left, y, right, y + bannerH)
                y += bannerH + dp(12)
            }
            val gap = dp(16)
            val leftW = ((contentW - gap) * 0.52f).toInt()
            val rightW = contentW - gap - leftW
            val rightX = left + leftW + gap

            var ly = y
            val heroH = measureChildAt(CHILD_HERO, leftW)
            place(CHILD_HERO, left, ly, left + leftW, ly + heroH)
            ly += heroH + dp(12)
            val micH = measureChildAt(CHILD_MIC, leftW)
            place(CHILD_MIC, left, ly, left + leftW, ly + micH)
            ly += micH + dp(12)
            val dictH = measureChildAt(CHILD_DICTATION, leftW)
            place(CHILD_DICTATION, left, ly, left + leftW, ly + dictH)
            ly += dictH

            var ry = y
            val camH = measureChildAt(CHILD_CAMERA, rightW)
            place(CHILD_CAMERA, rightX, ry, rightX + rightW, ry + camH)
            ry += camH + dp(12)
            val footerH = measureChildAt(CHILD_FOOTER, rightW)
            place(CHILD_FOOTER, rightX, ry, rightX + rightW, ry + footerH)
            ry += footerH
            totalHeight = max(ly, ry) + bottomPad
        }
        setMeasuredDimension(width, totalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount.coerceAtMost(CHILD_COUNT)) {
            val rect = rects[i]
            if (rect.isEmpty) {
                getChildAt(i).layout(0, 0, 0, 0)
            } else {
                getChildAt(i).layout(rect.left, rect.top, rect.right, rect.bottom)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        const val CHILD_HEADER = 0
        const val CHILD_HERO = 1
        const val CHILD_BANNER = 2
        const val CHILD_MIC = 3
        const val CHILD_CAMERA = 4
        const val CHILD_DICTATION = 5
        const val CHILD_FOOTER = 6
        const val CHILD_COUNT = 7
    }
}
