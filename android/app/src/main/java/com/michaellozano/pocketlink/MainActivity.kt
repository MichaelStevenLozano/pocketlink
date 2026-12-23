package com.michaellozano.pocketlink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.michaellozano.pocketlink.ui.AspectRatioFrameLayout
import com.michaellozano.pocketlink.ui.DashboardLayout
import com.michaellozano.pocketlink.ui.LinkLineView
import com.michaellozano.pocketlink.ui.Palette
import com.michaellozano.pocketlink.ui.PillSwitch
import com.michaellozano.pocketlink.ui.WaveformView
import com.michaellozano.pocketlink.ui.applyStyle
import com.michaellozano.pocketlink.ui.dp
import com.michaellozano.pocketlink.ui.enableLightSystemBars
import com.michaellozano.pocketlink.ui.ripple
import com.michaellozano.pocketlink.ui.roundedBg
import kotlin.math.max

/**
 * Tablero principal de PocketLink en el teléfono.
 *
 * La interfaz se construye una sola vez con vistas nativas ligeras y un ViewGroup adaptable:
 * al girar el teléfono nada se recrea, la vista previa de cámara sigue viva y el diseño pasa
 * de una columna a dos columnas.
 */
class MainActivity : android.app.Activity(), LinkEngine.Listener {

    private lateinit var engine: LinkEngine
    private lateinit var prefs: Prefs
    private lateinit var dashboard: DashboardLayout
    private lateinit var scrollView: ScrollView
    private val mainHandler = Handler(Looper.getMainLooper())

    // Cabecera
    private lateinit var statusPill: TextView
    private val pillConnectedBg: GradientDrawable by lazy { roundedBg(this, intArrayOf(Palette.COBALT), 999f) }
    private val pillPairingBg: GradientDrawable by lazy { roundedBg(this, intArrayOf(Palette.BUTTER), 999f) }
    private val pillIdleBg: GradientDrawable by lazy { roundedBg(this, intArrayOf(0x1417191F), 999f) }

    // Héroe
    private lateinit var linkLine: LinkLineView

    // Banner de permisos
    private lateinit var permissionBanner: LinearLayout
    private lateinit var permissionText: TextView

    // Micrófono
    private lateinit var micSwitch: PillSwitch
    private lateinit var micStatus: TextView
    private lateinit var waveform: WaveformView

    // Cámara
    private lateinit var cameraSwitch: PillSwitch
    private lateinit var cameraStatus: TextView
    private lateinit var cameraPreview: TextureView
    private lateinit var previewOverlay: LinearLayout
    private lateinit var previewOverlayTitle: TextView
    private lateinit var previewOverlayHint: TextView
    private lateinit var lensChip: Button
    private lateinit var qualityChip: Button
    private var previewTexture: SurfaceTexture? = null
    private var lastAppliedPreviewRev = -1
    private var lastCameraOn = false

    // Dictado
    private lateinit var dictateButton: Button
    private lateinit var dictateStatus: TextView
    private lateinit var dictationSetupRow: LinearLayout
    private val dictateBgNormal: Drawable by lazy {
        ripple(roundedBg(this, intArrayOf(Palette.COBALT), 16f, strokeWidthDp = 1f, strokeColor = 0x14000000), 0x40FFFFFF)
    }
    private val dictateBgActive: Drawable by lazy {
        ripple(roundedBg(this, intArrayOf(Palette.INK), 16f), 0x33FFFFFF)
    }
    private val dictateBgDisabled: Drawable by lazy {
        roundedBg(this, intArrayOf(0x1417191F), 16f)
    }
    private var dictateStyleKey = -1

    // Estado
    private var lastState = EngineState()
    private var lastNoticeSeq = 0L
    private var pairingDialog: PairingDialog? = null

    // ------------------------------------------------------------------ ciclo de vida
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.navigationBarColor = Color.TRANSPARENT
        } else {
            window.navigationBarColor = Palette.PAPER
        }
        enableLightSystemBars(window)
        engine = (application as PocketLinkApp).engine
        prefs = Prefs(this)
        buildUi()
        setContentView(scrollView)
        applySystemInsets()
        updatePermissionUi()
        if (!prefs.onboardingRequested) {
            prefs.onboardingRequested = true
            window.decorView.post { requestRuntimePermissions(askNotifications = true) }
        }
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
        engine.start()
        ensureLinkService()
        updateDictationSetupRow(engine.state)
        render(engine.state)
    }

    override fun onResume() {
        super.onResume()
        if (::dictationSetupRow.isInitialized) updateDictationSetupRow(engine.state)
    }

    override fun onStop() {
        engine.removeListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        pairingDialog?.dismissQuietly()
        pairingDialog = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        dashboard.requestLayout()
        window.decorView.post {
            updatePreviewTransform()
            updateDictationSetupRow(engine.state)
        }
        engine.onDisplayRotationChanged()
    }

    override fun onEngineState(state: EngineState) {
        render(state)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            updatePermissionUi()
            ensureLinkService()
            render(engine.state)
            updateDictationSetupRow(engine.state)
        }
    }

    // ------------------------------------------------------------------ permisos y servicio
    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestRuntimePermissions(askNotifications: Boolean) {
        val missing = ArrayList<String>()
        if (!hasMicPermission()) missing.add(Manifest.permission.RECORD_AUDIO)
        if (!hasCameraPermission()) missing.add(Manifest.permission.CAMERA)
        if (askNotifications && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    private fun buildFgsTypes(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        var types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (hasMicPermission()) types = types or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (hasCameraPermission()) types = types or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        return types
    }

    private fun ensureLinkService() {
        val intent = android.content.Intent(this, LinkService::class.java)
            .setAction(LinkService.ACTION_START)
            .putExtra(LinkService.EXTRA_TYPES, buildFgsTypes())
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar LinkService", e)
        }
    }

    private fun updatePermissionUi() {
        if (!::permissionBanner.isInitialized) return
        val missingMic = !hasMicPermission()
        val missingCam = !hasCameraPermission()
        if (missingMic || missingCam) {
            permissionText.text = when {
                missingMic && missingCam -> "Concede micrófono y cámara para usar tu teléfono con el PC."
                missingMic -> "Concede el permiso de micrófono para usarlo desde tu PC."
                else -> "Concede el permiso de cámara para usarla como webcam."
            }
            permissionBanner.visibility = View.VISIBLE
        } else {
            permissionBanner.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------ construcción de la interfaz
    private fun buildUi() {
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            background = roundedBg(
                this@MainActivity,
                intArrayOf(0xFFF8F4EC.toInt(), 0xFFEFE8DB.toInt()),
                radiusDp = 0f,
                orientation = GradientDrawable.Orientation.TOP_BOTTOM
            )
        }
        dashboard = DashboardLayout(this)
        val header = buildHeader()
        val hero = buildHero()
        val banner = buildPermissionBanner()
        val mic = buildMicCard()
        val camera = buildCameraCard()
        val dictation = buildDictationCard()
        val footer = buildFooter()
        // El orden coincide con DashboardLayout.CHILD_*
        dashboard.addView(header)
        dashboard.addView(hero)
        dashboard.addView(banner)
        dashboard.addView(mic)
        dashboard.addView(camera)
        dashboard.addView(dictation)
        dashboard.addView(footer)
        scrollView.addView(
            dashboard,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    private fun applySystemInsets() {
        if (Build.VERSION.SDK_INT < 30) return
        // El ScrollView recorta el contenido bajo la barra de estado (nada se ve por detrás
        // de los iconos al hacer scroll); el DashboardLayout solo gestiona los laterales.
        scrollView.clipToPadding = true
        dashboard.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val d = v as DashboardLayout
            scrollView.setPadding(0, bars.top, 0, bars.bottom)
            val changed = d.insetTop != 0 || d.insetBottom != 0 || d.insetLeft != bars.left || d.insetRight != bars.right
            if (changed) {
                d.insetTop = 0
                d.insetBottom = 0
                d.insetLeft = bars.left
                d.insetRight = bars.right
                d.requestLayout()
            }
            insets
        }
        dashboard.requestApplyInsets()
    }

    private fun buildHeader(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = FrameLayout(this).apply {
            background = roundedBg(this@MainActivity, intArrayOf(Palette.COBALT), 10f)
            layoutParams = LinearLayout.LayoutParams(dp(33), dp(33))
        }
        logo.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_link)
            setColorFilter(Palette.CREAM, android.graphics.PorterDuff.Mode.SRC_IN)
            layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
        })
        val wordmark = TextView(this).apply {
            text = "PocketLink"
            applyStyle(R.font.bricolage_semibold, 20f, Palette.INK)
            includeFontPadding = false
        }
        row.addView(logo)
        row.addView(wordmark, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(9)
        })
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        statusPill = TextView(this).apply {
            text = "Buscando PC"
            applyStyle(R.font.archivo_semibold, 12f, Palette.INK_SECONDARY)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = pillIdleBg
        }
        row.addView(statusPill)
        return row
    }

    private fun buildHero(): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Tu teléfono, enchufado a tu PC."
            applyStyle(R.font.bricolage_semibold, 33f, Palette.INK)
            letterSpacing = -0.012f
            setLineSpacing(0f, 0.98f)
            includeFontPadding = false
        }
        val subtitle = TextView(this).apply {
            text = "Micrófono, cámara y dictado para tu portátil. Se conecta solo por USB o Wi-Fi."
            applyStyle(R.font.archivo_regular, 14f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.22f)
        }
        linkLine = LinkLineView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(62)).apply {
                topMargin = dp(6)
            }
        }
        box.addView(title)
        box.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(7)
        })
        box.addView(linkLine)
        return box
    }

    private fun buildPermissionBanner(): LinearLayout {
        permissionBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(this@MainActivity, intArrayOf(Palette.BUTTER), 20f, strokeWidthDp = 1f, strokeColor = 0x1F17191F)
            setPadding(dp(16), dp(11), dp(11), dp(11))
            visibility = View.GONE
        }
        permissionText = TextView(this).apply {
            applyStyle(R.font.archivo_medium, 12.5f, Palette.INK)
            setLineSpacing(0f, 1.12f)
            text = "Concede micrófono y cámara para usar tu teléfono con el PC."
        }
        val btn = Button(this).apply {
            text = "Permisos"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 12.5f, Palette.CREAM)
            background = ripple(roundedBg(this@MainActivity, intArrayOf(Palette.INK), 13f), 0x40FFFFFF)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(40)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { requestRuntimePermissions(askNotifications = true) }
        }
        permissionBanner.addView(permissionText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        permissionBanner.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        return permissionBanner
    }

    private fun newCard(startColor: Int, endColor: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                this@MainActivity,
                intArrayOf(startColor, endColor),
                28f,
                strokeWidthDp = 1f,
                strokeColor = Palette.CARD_STROKE
            )
            setPadding(dp(18), dp(15), dp(18), dp(14))
            clipToOutline = true
        }

    private fun buildCardHeader(iconRes: Int, titleText: String, subtitleText: String, switch: PillSwitch?): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val disc = FrameLayout(this).apply {
            background = roundedBg(this@MainActivity, intArrayOf(Palette.INK), 16f)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        disc.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(Palette.CREAM, android.graphics.PorterDuff.Mode.SRC_IN)
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        row.addView(disc)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        val title = TextView(this).apply {
            text = titleText
            applyStyle(R.font.bricolage_semibold, 20f, Palette.INK)
            includeFontPadding = false
        }
        val sub = TextView(this).apply {
            text = subtitleText
            applyStyle(R.font.archivo_regular, 12.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.12f)
            setPadding(0, dp(2), 0, 0)
        }
        texts.addView(title)
        texts.addView(sub)
        row.addView(texts)
        if (switch != null) {
            row.addView(switch, LinearLayout.LayoutParams(dp(60), dp(48)).apply { marginStart = dp(2) })
        }
        return row
    }

    private fun buildMicCard(): LinearLayout {
        val card = newCard(Palette.CARD_MIC_START, Palette.CARD_MIC_END)
        micSwitch = PillSwitch(this).apply {
            accentColor = Palette.COBALT
            contentDescription = "Activar micrófono del teléfono"
            setOnCheckedChangeListener { on -> engine.setMicFromUi(on) }
        }
        card.addView(buildCardHeader(R.drawable.ic_mic, "Micrófono", "El micro de tu teléfono, en tu PC.", micSwitch))
        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(11)
            }
        }
        waveform = WaveformView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(28))
            setLevelProvider { engine.micLevel }
        }
        micStatus = TextView(this).apply {
            applyStyle(R.font.archivo_medium, 12.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.12f)
        }
        foot.addView(waveform)
        foot.addView(micStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(9)
        })
        card.addView(foot)
        return card
    }

    private fun makeChip(text: String, iconRes: Int): Button {
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 12.5f, Palette.INK)
            background = ripple(
                roundedBg(this@MainActivity, intArrayOf(0xD9FFFFFF.toInt()), 12f, strokeWidthDp = 1f, strokeColor = 0x2417191F),
                0x2617191F
            )
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(38)
            setPadding(dp(10), 0, dp(12), 0)
            includeFontPadding = false
            if (iconRes != 0) {
                val d = resources.getDrawable(iconRes, theme).mutate()
                d.setBounds(0, 0, dp(15), dp(15))
                d.setTint(Palette.INK)
                setCompoundDrawables(d, null, null, null)
                compoundDrawablePadding = dp(5)
            }
        }
    }

    private fun buildCameraCard(): LinearLayout {
        val card = newCard(Palette.CARD_CAM_START, Palette.CARD_CAM_END)
        cameraSwitch = PillSwitch(this).apply {
            accentColor = Palette.CORAL
            contentDescription = "Activar cámara del teléfono como webcam"
            setOnCheckedChangeListener { on -> engine.setCameraFromUi(on) }
        }
        card.addView(buildCardHeader(R.drawable.ic_camera, "Cámara", "La cámara de tu teléfono como webcam.", cameraSwitch))

        val previewContainer = AspectRatioFrameLayout(this).apply {
            background = roundedBg(this@MainActivity, intArrayOf(Palette.INK), 20f)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(11)
            }
        }
        cameraPreview = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    previewTexture = st
                    engine.setPreviewTexture(st)
                    updatePreviewTransform()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    updatePreviewTransform()
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    val active = engine.state.cameraOn || engine.state.cameraReady
                    if (previewTexture === st) {
                        previewTexture = null
                        engine.setPreviewTexture(null)
                    }
                    if (active) {
                        // Mantener viva la textura el tiempo necesario para cerrar la sesión de cámara.
                        mainHandler.postDelayed({
                            try {
                                st.release()
                            } catch (_: Exception) {
                            }
                        }, 900)
                        return false
                    }
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
                if (r - l != or - ol) updatePreviewTransform()
            }
        }
        previewContainer.addView(cameraPreview)

        previewOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg(this@MainActivity, intArrayOf(Palette.INK), 20f)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true
            isFocusable = true
            contentDescription = "Vista previa de la cámara"
            setOnClickListener { if (cameraSwitch.isEnabled) cameraSwitch.performClick() }
        }
        previewOverlay.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_camera)
            setColorFilter(Palette.CREAM, android.graphics.PorterDuff.Mode.SRC_IN)
            alpha = 0.92f
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
        })
        previewOverlayTitle = TextView(this).apply {
            text = "Vista previa de la cámara"
            applyStyle(R.font.archivo_semibold, 13.5f, Palette.CREAM)
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, 0)
        }
        previewOverlayHint = TextView(this).apply {
            text = "Toca aquí o usa el interruptor para empezar."
            applyStyle(R.font.archivo_regular, 11.5f, 0x99F4F0E6.toInt())
            gravity = Gravity.CENTER
            textAlignment = TextView.TEXT_ALIGNMENT_CENTER
            setLineSpacing(0f, 1.12f)
            setPadding(dp(18), dp(3), dp(18), 0)
        }
        previewOverlay.addView(previewOverlayTitle)
        previewOverlay.addView(previewOverlayHint)
        previewContainer.addView(previewOverlay)

        previewOverlay.setBackground(roundedBg(this@MainActivity, intArrayOf(Palette.INK), 20f))
        card.addView(previewContainer)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        lensChip = makeChip("Trasera", R.drawable.ic_flip).apply {
            setOnClickListener { engine.rotateCameraLens() }
            contentDescription = "Cambiar entre cámara trasera y delantera"
        }
        qualityChip = makeChip("720p", 0).apply {
            setOnClickListener { engine.cycleCameraQuality() }
            contentDescription = "Cambiar calidad de vídeo entre 720p y 480p"
        }
        cameraStatus = TextView(this).apply {
            applyStyle(R.font.archivo_medium, 12f, Palette.INK_SECONDARY)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            textAlignment = TextView.TEXT_ALIGNMENT_VIEW_END
            setLineSpacing(0f, 1.08f)
            maxLines = 2
        }
        controls.addView(lensChip)
        controls.addView(qualityChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(7)
        })
        controls.addView(cameraStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        card.addView(controls)
        return card
    }

    private fun buildKeycaps(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = listOf("Ctrl", "Alt", "M")
        labels.forEachIndexed { index, label ->
            if (index > 0) {
                box.addView(TextView(this).apply {
                    text = "+"
                    applyStyle(R.font.archivo_medium, 11f, 0x8C17191F.toInt())
                    setPadding(dp(3), 0, dp(3), 0)
                    includeFontPadding = false
                })
            }
            box.addView(TextView(this).apply {
                text = label
                applyStyle(R.font.archivo_semibold, 11f, Palette.INK)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(7), dp(5), dp(7), dp(5))
                background = roundedBg(this@MainActivity, intArrayOf(Palette.PAPER), 8f, strokeWidthDp = 1f, strokeColor = 0x2E17191F)
            })
        }
        box.contentDescription = "Atajo en tu PC: Ctrl, Alt, M"
        return box
    }

    private fun buildDictationCard(): LinearLayout {
        val card = newCard(Palette.CARD_DICT_START, Palette.CARD_DICT_END)
        card.addView(buildCardHeader(R.drawable.ic_keyboard, "Dictado", "Habla y aparece escrito donde tengas el cursor.", null))

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        dictateButton = Button(this).apply {
            text = "Dictar ahora"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 14f, Palette.CREAM)
            gravity = Gravity.CENTER
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(50)
            setPadding(dp(12), 0, dp(12), 0)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            setOnClickListener { onDictateClicked() }
        }
        actionRow.addView(dictateButton, LinearLayout.LayoutParams(0, dp(50), 1f))
        actionRow.addView(buildKeycaps(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(10)
        })
        card.addView(actionRow)

        dictateStatus = TextView(this).apply {
            applyStyle(R.font.archivo_medium, 12.5f, Palette.INK_SECONDARY)
            setLineSpacing(0f, 1.12f)
        }
        card.addView(dictateStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        dictationSetupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(this@MainActivity, intArrayOf(0x0F17191F), 14f)
            setPadding(dp(12), dp(5), dp(6), dp(5))
            visibility = View.GONE
        }
        val setupText = TextView(this).apply {
            text = "Abre Gboard solo al dictar"
            applyStyle(R.font.archivo_medium, 12f, Palette.INK_SECONDARY)
        }
        val setupBtn = Button(this).apply {
            text = "Configurar"
            isAllCaps = false
            applyStyle(R.font.archivo_semibold, 12f, Palette.INK)
            background = ripple(
                roundedBg(this@MainActivity, intArrayOf(0xCCFFFFFF.toInt()), 11f, strokeWidthDp = 1f, strokeColor = 0x2617191F),
                0x2617191F
            )
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(36)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { DictationSetupDialog(this@MainActivity).show() }
        }
        dictationSetupRow.addView(setupText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dictationSetupRow.addView(setupBtn)
        card.addView(dictationSetupRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(9)
        })
        return card
    }

    private fun buildFooter(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(this).apply {
            text = "Se conecta solo por USB o Wi-Fi"
            applyStyle(R.font.archivo_regular, 11.5f, 0xB37B7E86.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME}"
            applyStyle(R.font.archivo_medium, 11.5f, 0xB37B7E86.toInt())
        })
        return row
    }

    // ------------------------------------------------------------------ render
    private fun render(state: EngineState) {
        lastState = state
        val connected = state.connected

        // Diálogo de vinculación
        val pairing = state.pairing
        if (state.status == ConnectionStatus.PAIRING && pairing != null) {
            val dlg = pairingDialog
            if (dlg == null || !dlg.isShowing()) {
                pairingDialog?.dismissQuietly()
                pairingDialog = PairingDialog(
                    this,
                    pairing,
                    onCancel = { engine.cancelPairing() },
                    onSubmit = { code -> engine.submitPairingCode(code) }
                ).also { it.show() }
            } else {
                dlg.update(pairing)
            }
        } else if (pairingDialog != null) {
            pairingDialog?.dismissQuietly()
            pairingDialog = null
        }

        // Avisos del motor (toasts)
        if (state.notice != null && state.noticeSeq > lastNoticeSeq) {
            lastNoticeSeq = state.noticeSeq
            Toast.makeText(applicationContext, state.notice, Toast.LENGTH_LONG).show()
        }

        // Píldora de estado
        when {
            connected -> {
                val transport = if (state.transport == "usb") "USB" else "Wi-Fi"
                statusPill.text = "Conectado · $transport"
                statusPill.setTextColor(Palette.CREAM)
                statusPill.background = pillConnectedBg
            }
            state.status == ConnectionStatus.PAIRING -> {
                statusPill.text = "Vinculando…"
                statusPill.setTextColor(Palette.INK)
                statusPill.background = pillPairingBg
            }
            else -> {
                statusPill.text = "Buscando PC"
                statusPill.setTextColor(Palette.INK_SECONDARY)
                statusPill.background = pillIdleBg
            }
        }
        linkLine.setConnected(connected)

        // Micrófono
        val micAllowed = connected && hasMicPermission() && (state.audioVirtualAvailable || state.micOn)
        micSwitch.setChecked(state.micOn)
        micSwitch.isEnabled = micAllowed
        waveform.setActive(state.micOn && connected)
        when {
            !connected -> setStyledText(micStatus, "Conecta tu PC para usarlo como micrófono.", Palette.INK_SECONDARY)
            !hasMicPermission() -> setStyledText(micStatus, "Concede el permiso de micrófono para empezar.", WARN)
            !state.audioVirtualAvailable && !state.micOn -> setStyledText(micStatus, "El micrófono virtual no está listo en tu PC.", WARN)
            state.micOn -> setStyledText(micStatus, "En vivo · ya suena en tu PC.", Palette.INK)
            else -> setStyledText(micStatus, "Listo como «PocketLink Micrófono» en tu PC.", Palette.INK_SECONDARY)
        }

        // Cámara
        val camAllowed = connected && hasCameraPermission() && (state.cameraVirtualAvailable || state.cameraOn)
        cameraSwitch.setChecked(state.cameraOn)
        cameraSwitch.isEnabled = camAllowed
        val chipsEnabled = connected && state.cameraVirtualAvailable
        lensChip.isEnabled = chipsEnabled
        qualityChip.isEnabled = chipsEnabled
        lensChip.alpha = if (chipsEnabled) 1f else 0.42f
        qualityChip.alpha = if (chipsEnabled) 1f else 0.42f
        lensChip.text = if (state.cameraLens == "front") "Delantera" else "Trasera"
        qualityChip.text = if (state.cameraQuality == "sd") "480p" else "720p"
        when {
            !connected -> setStyledText(cameraStatus, "Sin conexión", Palette.INK_SECONDARY)
            !hasCameraPermission() -> setStyledText(cameraStatus, "Falta permiso", WARN)
            !state.cameraVirtualAvailable -> setStyledText(cameraStatus, "Falta cámara virtual", WARN)
            state.cameraOn && !state.cameraReady -> setStyledText(cameraStatus, "Iniciando…", Palette.INK_SECONDARY)
            state.cameraOn -> setStyledText(cameraStatus, "En vivo", Palette.INK)
            else -> setStyledText(cameraStatus, "Lista", Palette.INK_SECONDARY)
        }
        previewOverlay.visibility = if (state.cameraOn) View.GONE else View.VISIBLE
        if (!state.cameraOn) {
            when {
                !connected -> {
                    previewOverlayTitle.text = "Vista previa de la cámara"
                    previewOverlayHint.text = "Conecta tu PC para usarla como webcam."
                }
                !state.cameraVirtualAvailable -> {
                    previewOverlayTitle.text = "Cámara virtual no disponible"
                    previewOverlayHint.text = "Activa v4l2loopback en tu PC y vuelve a intentarlo."
                }
                !hasCameraPermission() -> {
                    previewOverlayTitle.text = "Permiso de cámara pendiente"
                    previewOverlayHint.text = "Pulsa «Permisos» arriba para concederlo."
                }
                else -> {
                    previewOverlayTitle.text = "Vista previa de la cámara"
                    previewOverlayHint.text = "Toca aquí o usa el interruptor para empezar."
                }
            }
        }
        if (cameraPreview.width > 0 && (state.previewRevision != lastAppliedPreviewRev || state.cameraOn != lastCameraOn)) {
            updatePreviewTransform()
        }
        lastCameraOn = state.cameraOn

        // Dictado
        val phase = state.dictationPhase
        val active = state.dictationOn || phase == "listening"
        val starting = phase == "starting"
        val canDictate = connected && (state.dictationInputAvailable || active) && !starting
        val styleKey = when {
            active -> 1
            canDictate -> 0
            else -> 2
        }
        if (styleKey != dictateStyleKey) {
            dictateStyleKey = styleKey
            when (styleKey) {
                1 -> {
                    dictateButton.background = dictateBgActive
                    dictateButton.setTextColor(Palette.CREAM)
                    dictateButton.compoundDrawableTintList = ColorStateList.valueOf(Palette.CREAM)
                }
                0 -> {
                    dictateButton.background = dictateBgNormal
                    dictateButton.setTextColor(Palette.CREAM)
                    dictateButton.compoundDrawableTintList = ColorStateList.valueOf(Palette.CREAM)
                }
                else -> {
                    dictateButton.background = dictateBgDisabled
                    dictateButton.setTextColor(0x6617191F)
                    dictateButton.compoundDrawableTintList = ColorStateList.valueOf(0x6617191F)
                }
            }
        }
        dictateButton.isEnabled = canDictate
        dictateButton.text = when {
            active -> "Detener dictado"
            starting -> "Preparando…"
            else -> "Dictar ahora"
        }
        when {
            !connected -> setStyledText(dictateStatus, "Conecta tu PC para dictar.", Palette.INK_SECONDARY)
            active -> setStyledText(dictateStatus, "Escuchando en tu teléfono. Pulsa «Listo» al terminar.", Palette.INK)
            starting -> setStyledText(dictateStatus, "Abriendo Gboard en tu teléfono…", Palette.INK_SECONDARY)
            !state.dictationInputAvailable -> setStyledText(
                dictateStatus,
                "La inserción de texto no está lista en tu PC. Revisa /dev/uinput y wl-copy.",
                WARN
            )
            else -> setStyledText(dictateStatus, "Escribe donde tengas el cursor y pulsa «Dictar ahora».", Palette.INK_SECONDARY)
        }
        updateDictationSetupRow(state)
    }

    private fun setStyledText(view: TextView, text: String, color: Int) {
        if (view.text?.toString() != text) view.text = text
        if (view.currentTextColor != color) view.setTextColor(color)
    }

    private fun updateDictationSetupRow(state: EngineState) {
        if (!::dictationSetupRow.isInitialized) return
        val idle = !state.dictationOn && state.dictationPhase == "idle"
        val needsSetup = state.connected && idle &&
            (!GboardAccessibilityService.isEnabled(this) || !Settings.canDrawOverlays(this))
        dictationSetupRow.visibility = if (needsSetup) View.VISIBLE else View.GONE
    }

    private fun onDictateClicked() {
        val st = engine.state
        if (st.dictationOn || st.dictationPhase == "listening") {
            engine.stopDictationRequestedByPhone()
        } else if (st.connected) {
            engine.startLocalDictation()
        }
    }

    // ------------------------------------------------------------------ vista previa
    private fun updatePreviewTransform() {
        val w = cameraPreview.width
        val h = cameraPreview.height
        if (w == 0 || h == 0) return
        val info = engine.previewInfo()
        val bw = info.bufferWidth.toFloat().coerceAtLeast(1f)
        val bh = info.bufferHeight.toFloat().coerceAtLeast(1f)
        val vw = w.toFloat()
        val vh = h.toFloat()
        val rot = ((info.rotationDegrees % 360) + 360) % 360
        val scale = if (rot == 90 || rot == 270) max(vw / bh, vh / bw) else max(vw / bw, vh / bh)
        val preScaleX = vw / bw
        val preScaleY = vh / bh
        val matrix = Matrix()
        matrix.setScale(scale / preScaleX, scale / preScaleY, vw / 2f, vh / 2f)
        if (rot != 0) matrix.postRotate(rot.toFloat(), vw / 2f, vh / 2f)
        if (info.mirror) matrix.postScale(-1f, 1f, vw / 2f, vh / 2f)
        cameraPreview.setTransform(matrix)
        lastAppliedPreviewRev = lastState.previewRevision
    }

    companion object {
        private const val TAG = "PocketLinkMain"
        private const val REQ_PERMISSIONS = 4780
        private val WARN = 0xFF9A3A1F.toInt()
    }
}
