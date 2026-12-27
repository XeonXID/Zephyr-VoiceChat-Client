package id.zephyrnet.voicechat.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import id.zephyrnet.voicechat.R
import id.zephyrnet.voicechat.VoiceGatewayClient
import id.zephyrnet.voicechat.VoiceUiState
import id.zephyrnet.voicechat.audio.AudioDeviceOption
import id.zephyrnet.voicechat.audio.AudioSettings
import id.zephyrnet.voicechat.audio.AecMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class VoiceOverlayManager(
    private val context: Context,
    private val onMute: () -> Unit,
    private val onDeafen: () -> Unit,
    private val onClose: () -> Unit,
    private val onConnect: (String) -> Unit,
    private val onDisconnect: () -> Unit,
    private val onSelectInput: (Int) -> Unit,
    private val onSelectOutput: (Int) -> Unit,
    private val onTestSpeaker: () -> Unit,
    private val onAudioSettingsChanged: (AudioSettings) -> Unit
) {
    private enum class Mode { BUBBLE, QUICK, PANEL }

    companion object {
        private const val PREFS = "zephyr_overlay_v2"
        private const val QUICK_TIMEOUT = 4_500L

        private const val BG = 0xFF141920.toInt()
        private const val CARD = 0xFF212A34.toInt()
        private const val CARD_HI = 0xFF2C3745.toInt()
        private const val LIME = 0xFFC7FF45.toInt()
        private const val MUTED = 0xFF8E98A5.toInt()
        private const val DANGER = 0xFFE85B5B.toInt()
        private const val WHITE = Color.WHITE
    }

    private val wm =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val prefs =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val handler = Handler(Looper.getMainLooper())  
    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var mode = Mode.BUBBLE
    private var state = VoiceUiState()
    private var micLevel = 0f
    private var micSpeaking = false
    private var audioSettingsGroup: LinearLayout? = null
    private var micThresholdLabel: TextView? = null
    private var micThresholdSeek: SeekBar? = null
    private var micGainLabel: TextView? = null
    private var micGainSeek: SeekBar? = null
    private var noiseThresholdLabel: TextView? = null
    private var noiseThresholdSeek: SeekBar? = null
    private var noiseGateButton: TextView? = null
    private var aecModeButton: TextView? = null
    private var animating = false
    private val bubbleSize get() = dp(60)
    private val quickHeight get() = dp(60)
    private val quickWidth get() = dp(200)
    private val quickBtnSize get() = dp(40)
    private var bubbleView: BubbleView? = null
    private var quickPill: LinearLayout? = null
    private var quickButtonsContainer: LinearLayout? = null
    private var quickMicIcon: ImageView? = null
    private var quickAudioIcon: ImageView? = null
    private var panelBody: LinearLayout? = null
    private var statusView: TextView? = null
    private var playerView: TextView? = null
    private var pairingGroup: LinearLayout? = null
    private var controlsGroup: LinearLayout? = null
    private var codeInput: EditText? = null
    private var connectBtn: Button? = null
    private var micToggle: TextView? = null
    private var audioToggle: TextView? = null
    private var inputDeviceView: TextView? = null
    private var outputDeviceView: TextView? = null
    private var disconnectBtn: Button? = null
    private var leaveBtn: Button? = null
    private var testSpeakerBtn: Button? = null

    private val quickCollapse = Runnable {
        if (mode == Mode.QUICK && !animating) {
            collapseToBubbleAnimated()
        }
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)

    fun updateMicLevel(level: Float, speaking: Boolean) {
        micLevel = level.coerceIn(0f, 1f)
        micSpeaking = speaking
        bubbleView?.setLevel(
            micLevel,
            state.connected && !state.muted && micSpeaking
        )
    }

    fun updateState(newState: VoiceUiState) {
        state = newState

        bubbleView?.setLevel(
            micLevel,
            newState.connected && !newState.muted && micSpeaking
        )

        quickMicIcon?.let { icon ->
            icon.setImageResource(
                if (newState.muted) R.drawable.ic_mic_off
                else R.drawable.ic_mic_on
            )
            icon.setColorFilter(if (newState.muted) MUTED else LIME)
            icon.background = rounded(
                if (newState.muted) CARD_HI else CARD, dp(12)
            )
        }
        quickAudioIcon?.let { icon ->
            icon.setImageResource(
                if (newState.deafened) R.drawable.ic_volume_off
                else R.drawable.ic_volume_on
            )
            icon.setColorFilter(if (newState.deafened) MUTED else LIME)
            icon.background = rounded(
                if (newState.deafened) CARD_HI else CARD, dp(12)
            )
        }

        statusView?.text = newState.status

        playerView?.text = if (newState.connected) {
            newState.player
        } else {
            "Belum terhubung ke Minecraft"
        }

        pairingGroup?.visibility =
            if (newState.connected) View.GONE else View.VISIBLE
        controlsGroup?.visibility =
            if (newState.connected) View.VISIBLE else View.GONE

        micToggle?.let {
            it.text = "MIC\n${if (newState.muted) "OFF" else "ON"}"
            it.setTextColor(if (newState.muted) MUTED else LIME)
        }
        audioToggle?.let {
            it.text = "AUDIO\n${if (newState.deafened) "OFF" else "ON"}"
            it.setTextColor(if (newState.deafened) MUTED else LIME)
        }

        inputDeviceView?.text = deviceLabel(
            newState.inputDevices,
            newState.selectedInputId,
            "MIC"
        )
        outputDeviceView?.text = deviceLabel(
            newState.outputDevices,
            newState.selectedOutputId,
            "OUT"
        )

        testSpeakerBtn?.isEnabled = newState.audioActive
        updateAudioSettingsViews(newState.audioSettings)
        inputDeviceView?.isEnabled =
            newState.audioActive && newState.inputDevices.isNotEmpty()
        outputDeviceView?.isEnabled =
            newState.audioActive && newState.outputDevices.isNotEmpty()
        disconnectBtn?.isEnabled = newState.connected
        leaveBtn?.isEnabled = newState.connected
    }

    private fun deviceLabel(
        devices: List<AudioDeviceOption>,
        selectedId: Int?,
        prefix: String
    ): String {
        val selected = devices.firstOrNull { it.id == selectedId }
            ?: devices.firstOrNull()
        return if (selected == null) "$prefix: Default"
        else "$prefix: ${selected.label}"
    }

    @Suppress("DEPRECATION")
    fun show() {
        if (root != null || !hasPermission()) return
        buildAndAdd()
    }

    fun hide() {
        save()
        handler.removeCallbacks(quickCollapse)
        animating = false
        removeView()
        params = null
        mode = Mode.BUBBLE
    }

    fun showPanel() {
        setMode(Mode.PANEL)
    }

    private fun createWindowParams(w: Int, h: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w, h,
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", dp(12))
            y = prefs.getInt("y", dp(120))
            softInputMode =
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
    }

    private fun buildAndAdd() {
        removeView()

        val view: View
        val w: Int
        val h: Int

        when (mode) {
            Mode.BUBBLE -> {
                view = createBubble()
                w = bubbleSize
                h = bubbleSize
            }
            Mode.QUICK -> {
                view = createQuickPill()
                w = quickWidth
                h = quickHeight
            }
            Mode.PANEL -> {
                val v = createPanel()
                val widthSpec = View.MeasureSpec.makeMeasureSpec(
                    dp(304), View.MeasureSpec.EXACTLY
                )
                val heightSpec = View.MeasureSpec.makeMeasureSpec(
                    0, View.MeasureSpec.UNSPECIFIED
                )
                v.measure(widthSpec, heightSpec)
                val natural = v.measuredHeight
                val capped = natural.coerceIn(
                    dp(140), screenHeight() - dp(90)
                )
                view = v
                w = dp(304)
                h = capped
            }
        }

        val p = createWindowParams(w, h)
        params = p

        try {
            wm.addView(view, p)
            root = view
            updateState(state)
            resetQuickTimer()
        } catch (_: Exception) {
            root = null
            params = null
        }
    }

    private fun createBubble(): View {
        val bubble = BubbleView(context).apply {
            setLevel(micLevel, state.connected && !state.muted && micSpeaking)
        }
        bubbleView = bubble

        attachBubbleTouch(
            bubble,
            onClick = { setMode(Mode.PANEL) },
            onLongClick = {
                if (state.connected) setMode(Mode.QUICK)
                else setMode(Mode.PANEL)
            }
        )

        return bubble
    }

    private inner class BubbleView(context: Context) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BG
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(3f)
            color = MUTED
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(6f)
            color = LIME
            alpha = 0
        }
        private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED
            style = Paint.Style.FILL
        }
        private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MUTED
            style = Paint.Style.STROKE
            strokeWidth = dpF(2f)
            strokeCap = Paint.Cap.ROUND
        }

        private var active = false
        private var level = 0f

        fun setLevel(l: Float, isActive: Boolean) {
            val nl = l.coerceIn(0f, 1f)
            if (abs(nl - level) < 0.02f && active == isActive) return
            level = nl
            active = isActive
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val stroke = ringPaint.strokeWidth
            val baseR = min(cx, cy) - stroke - dpF(2f)

            if (active) {
                val glowR = baseR + dpF(2f) + level * dpF(5f)
                glowPaint.alpha = (30 + (level * 150)).toInt()
                    .coerceIn(0, 200)
                canvas.drawCircle(cx, cy, glowR, glowPaint)
            }

            canvas.drawCircle(cx, cy, baseR, bgPaint)

            if (active) {
                val a = (90 + level * 165).toInt().coerceIn(0, 255)
                ringPaint.color = Color.argb(a, 199, 255, 69)
            } else {
                ringPaint.color = MUTED
            }
            canvas.drawCircle(cx, cy, baseR, ringPaint)

            val iconColor = if (active) LIME else MUTED
            iconFill.color = iconColor
            iconStroke.color = iconColor

            val bodyW = baseR * 0.42f
            val bodyH = baseR * 0.58f
            val bodyTop = cy - bodyH * 0.72f
            val bodyBottom = bodyTop + bodyH
            val bodyRect = RectF(
                cx - bodyW / 2f,
                bodyTop,
                cx + bodyW / 2f,
                bodyBottom
            )
            canvas.drawRoundRect(
                bodyRect, bodyW / 2f, bodyW / 2f, iconFill
            )

            val arcRect = RectF(
                cx - bodyW * 0.92f,
                cy - bodyH * 0.30f,
                cx + bodyW * 0.92f,
                cy + bodyH * 0.60f
            )
            canvas.drawArc(arcRect, 0f, 180f, false, iconStroke)

            canvas.drawLine(
                cx, arcRect.bottom - dpF(1f),
                cx, arcRect.bottom + dpF(4f), iconStroke
            )
            canvas.drawLine(
                cx - bodyW * 0.55f,
                arcRect.bottom + dpF(4f),
                cx + bodyW * 0.55f,
                arcRect.bottom + dpF(4f), iconStroke
            )
        }
    }

    private fun createQuickPill(): View {
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(BG, dp(30))
            elevation = dp(12).toFloat()
            clipChildren = true
            clipToPadding = true
        }
        quickPill = pill
        val indicator = BubbleView(context).apply {
            setLevel(micLevel, state.connected && !state.muted && micSpeaking)
        }
        bubbleView = indicator
        pill.addView(
            indicator,
            LinearLayout.LayoutParams(bubbleSize, bubbleSize)
        )

        val btnContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0f
        }
        quickButtonsContainer = btnContainer

        val micBtn = quickIconButton(
            R.drawable.ic_mic_on,
            if (state.muted) MUTED else LIME
        ) {
            onMute()
            resetQuickTimer()
        }
        quickMicIcon = micBtn
        btnContainer.addView(
            micBtn,
            LinearLayout.LayoutParams(quickBtnSize, quickBtnSize).apply {
                marginStart = dp(2)
            }
        )

        val audioBtn = quickIconButton(
            R.drawable.ic_volume_on,
            if (state.deafened) MUTED else LIME
        ) {
            onDeafen()
            resetQuickTimer()
        }
        quickAudioIcon = audioBtn
        btnContainer.addView(
            audioBtn,
            LinearLayout.LayoutParams(quickBtnSize, quickBtnSize).apply {
                marginStart = dp(2)
            }
        )

        val disconnectBtn = quickIconButton(
            R.drawable.ic_close,
            DANGER
        ) {
            onDisconnect()
        }
        btnContainer.addView(
            disconnectBtn,
            LinearLayout.LayoutParams(quickBtnSize, quickBtnSize).apply {
                marginStart = dp(2)
            }
        )

        pill.addView(
            btnContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        attachBubbleTouch(
            indicator,
            onClick = { collapseToBubbleAnimated() },
            onLongClick = { setMode(Mode.PANEL) }
        )

        return pill
    }

    private fun quickIconButton(
        iconRes: Int,
        tint: Int,
        action: () -> Unit
    ) = ImageView(context).apply {
        setImageResource(iconRes)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = rounded(CARD, dp(12))
        isClickable = true
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            action()
        }
    }

    private fun createPanel(): View {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(BG, dp(24))
            elevation = dp(14).toFloat()
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val logo = ImageView(context).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Zephyr VoiceChat"
        }
        header.addView(
            logo,
            LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(8)
            }
        )

        val title = text("ZEPHYR VOICE", 14f, LIME, true)
        header.addView(title, LinearLayout.LayoutParams(0, dp(40), 1f))

        header.addView(iconButton("−") { setMode(Mode.BUBBLE) })
        header.addView(iconButton("×") {
            hide()
            onClose()
        })

        panel.addView(header)
        attachDrag(header)

        statusView = text(state.status, 12f, MUTED).apply {
            setPadding(0, dp(8), 0, dp(2))
        }
        panel.addView(statusView)

        playerView = text(
            if (state.connected) state.player
            else "Belum terhubung ke Minecraft",
            13f, WHITE, true
        ).apply {
            setPadding(0, 0, 0, dp(8))
        }
        panel.addView(playerView)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        panelBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        pairingGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val pairingLabel = text("PAIRING CODE", 11f, MUTED, true)
        pairingGroup?.addView(pairingLabel)

        codeInput = EditText(context).apply {
            hint = "ABC123"
            isSingleLine = true
            textSize = 16f
            setTextColor(WHITE)
            setHintTextColor(MUTED)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = rounded(CARD, dp(12))
            filters = arrayOf(android.text.InputFilter.LengthFilter(12))
            minHeight = dp(48)

            setOnFocusChangeListener { _, focused ->
                setWindowFocusable(focused)
            }
        }
        pairingGroup?.addView(
            codeInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(6) }
        )

        connectBtn = Button(context).apply {
            text = "CONNECT"
            setTextColor(Color.BLACK)
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            setBackgroundColor(LIME)
            setOnClickListener {
                val code = codeInput?.text?.toString()?.trim().orEmpty()
                if (code.length < 6) {
                    statusView?.text =
                        "Kode pairing minimal 6 karakter"
                } else {
                    hideKeyboard()
                    setWindowFocusable(false)
                    onConnect(code)
                    statusView?.text = "Menghubungkan ke Gateway…"
                }
            }
        }
        pairingGroup?.addView(
            connectBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(10) }
        )

        pairingGroup?.addView(text(
            "Gateway: ${VoiceGatewayClient.GATEWAY_URL}",
            10f, MUTED
        ).apply { setPadding(0, dp(8), 0, 0) })

        panelBody?.addView(pairingGroup)
        controlsGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val toggleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        micToggle = toggleButton("MIC") { onMute() }
        audioToggle = toggleButton("AUDIO") { onDeafen() }

        toggleRow.addView(
            micToggle,
            LinearLayout.LayoutParams(0, dp(64), 1f).apply {
                marginEnd = dp(5)
            }
        )
        toggleRow.addView(
            audioToggle,
            LinearLayout.LayoutParams(0, dp(64), 1f).apply {
                marginStart = dp(5)
            }
        )
        controlsGroup?.addView(toggleRow)

        inputDeviceView = deviceButton("MIC: Default") { cycleInput() }
        controlsGroup?.addView(
            inputDeviceView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(10) }
        )

        outputDeviceView = deviceButton("OUT: Default") { cycleOutput() }
        controlsGroup?.addView(
            outputDeviceView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(6) }
        )

        testSpeakerBtn = Button(context).apply {
            text = "TEST SPEAKER"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            setBackgroundColor(LIME)
            setOnClickListener { onTestSpeaker() }
        }
        controlsGroup?.addView(
            testSpeakerBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(10) }
        )

        disconnectBtn = Button(context).apply {
            text = "DISCONNECT · KEEP SESSION"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DANGER)
            setBackgroundColor(CARD_HI)
            setOnClickListener { onDisconnect() }
        }
        controlsGroup?.addView(
            disconnectBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(10) }
        )

        leaveBtn = Button(context).apply {
            text = "LEAVE SESSION"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(WHITE)
            setBackgroundColor(DANGER)
            setOnClickListener { onDisconnect() }
        }
        leaveBtn?.visibility = View.GONE
        controlsGroup?.addView(leaveBtn)

        panelBody?.addView(controlsGroup)
        panelBody?.addView(createAudioSettingsSection())

        scroll.addView(panelBody)
        panel.addView(scroll)

        return panel
    }

    private fun createAudioSettingsSection(): LinearLayout {
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(8))
            background = rounded(CARD, dp(14))
        }
        audioSettingsGroup = section

        section.addView(text("AUDIO SETTINGS", 12f, LIME, true))
        section.addView(text(
            "Mic threshold: batas minimum suara yang dikirim.",
            10f, MUTED
        ).apply { setPadding(0, dp(5), 0, 0) })

        micThresholdLabel = text("", 11f, WHITE, true)
        section.addView(micThresholdLabel)
        micThresholdSeek = SeekBar(context).apply {
            max = 149
            progress = ((state.audioSettings.micThreshold - 0.001f) / 0.149f * 149f)
                .toInt().coerceIn(0, 149)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    micThresholdLabel?.text = "Mic threshold: %.3f".format(0.001f + progress / 1000f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val value = 0.001f + (seekBar?.progress ?: 24) / 1000f
                    onAudioSettingsChanged(state.audioSettings.copy(micThreshold = value))
                }
            })
        }
        section.addView(micThresholdSeek)

        micGainLabel = text("", 11f, WHITE, true)
        section.addView(micGainLabel)
        micGainSeek = SeekBar(context).apply {
            max = 150
            progress = ((state.audioSettings.micGain - 0.5f) * 100f)
                .toInt().coerceIn(0, 150)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    micGainLabel?.text = "Mic gain: %.2f×".format(0.5f + progress / 100f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val value = 0.5f + (seekBar?.progress ?: 50) / 100f
                    onAudioSettingsChanged(state.audioSettings.copy(micGain = value))
                }
            })
        }
        section.addView(micGainSeek)

        val noiseButton = deviceButton("NOISE GATE: ${if (state.audioSettings.noiseGateEnabled) "ON" else "OFF"}") {
            val settings = state.audioSettings
            if (!settings.noiseGateEnabled) {
                AlertDialog.Builder(context)
                    .setTitle("Enable noise gate?")
                    .setMessage("Noise gate dapat memotong suara pelan. Sebaiknya gunakan mic external atau headset agar suara tidak terlalu kecil.")
                    .setNegativeButton("CANCEL", null)
                    .setPositiveButton("ENABLE") { _, _ ->
                        onAudioSettingsChanged(state.audioSettings.copy(noiseGateEnabled = true))
                    }
                    .show()
            } else {
                onAudioSettingsChanged(settings.copy(noiseGateEnabled = false))
            }
        }
        noiseGateButton = noiseButton
        section.addView(noiseButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(6) })

        noiseThresholdLabel = text("", 11f, WHITE, true)
        section.addView(noiseThresholdLabel)
        noiseThresholdSeek = SeekBar(context).apply {
            max = 95
            progress = ((state.audioSettings.noiseGateThreshold - 0.005f) / 0.001f)
                .toInt().coerceIn(0, 95)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    noiseThresholdLabel?.text = "Noise threshold: %.3f".format(0.005f + progress / 1000f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val value = 0.005f + (seekBar?.progress ?: 10) / 1000f
                    onAudioSettingsChanged(state.audioSettings.copy(noiseGateThreshold = value))
                }
            })
        }
        section.addView(noiseThresholdSeek)

        val aecButton = deviceButton("AEC: ${state.audioSettings.aecMode.name}") {
            if (state.audioSettings.aecMode == AecMode.OFF) {
                AlertDialog.Builder(context)
                    .setTitle("Enable echo cancellation?")
                    .setMessage("AEC dapat mengurangi echo, tetapi dapat membuat suara lebih kecil pada beberapa perangkat. Gunakan headset jika memungkinkan. Perubahan mode memerlukan restart audio.")
                    .setNegativeButton("CANCEL", null)
                    .setPositiveButton("ENABLE AUTO") { _, _ ->
                        onAudioSettingsChanged(state.audioSettings.copy(aecMode = AecMode.AUTO))
                    }
                    .show()
            } else {
                onAudioSettingsChanged(state.audioSettings.copy(aecMode = AecMode.OFF))
            }
        }
        aecModeButton = aecButton
        section.addView(aecButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(6) })

        updateAudioSettingsViews(state.audioSettings)
        return section
    }

    private fun updateAudioSettingsViews(settings: AudioSettings) {
        micThresholdLabel?.text = "Mic threshold: %.3f".format(settings.micThreshold)
        micGainLabel?.text = "Mic gain: %.2f×".format(settings.micGain)
        noiseThresholdLabel?.text = "Noise threshold: %.3f".format(settings.noiseGateThreshold)
        noiseGateButton?.text = "NOISE GATE: ${if (settings.noiseGateEnabled) "ON" else "OFF"}"
        aecModeButton?.text = "AEC: ${settings.aecMode.name}"
        micThresholdSeek?.progress = ((settings.micThreshold - 0.001f) * 1000f).toInt().coerceIn(0, 149)
        micGainSeek?.progress = ((settings.micGain - 0.5f) * 100f).toInt().coerceIn(0, 150)
        noiseThresholdSeek?.progress = ((settings.noiseGateThreshold - 0.005f) * 1000f).toInt().coerceIn(0, 95)
    }

    private fun toggleButton(
        label: String,
        action: () -> Unit
    ) = TextView(context).apply {
        text = "$label\nOFF"
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(LIME)
        background = rounded(CARD, dp(14))
        isClickable = true
        setOnClickListener {
            action()
            resetQuickTimer()
        }
    }

    private fun deviceButton(
        label: String,
        action: () -> Unit
    ) = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER_VERTICAL
        setTextColor(WHITE)
        setPadding(dp(12), 0, dp(12), 0)
        background = rounded(CARD, dp(12))
        setOnClickListener { action() }
    }

    private fun cycleInput() {
        val devices = state.inputDevices
        if (devices.isEmpty()) return
        val idx = devices.indexOfFirst { it.id == state.selectedInputId }
        val next = devices[if (idx < 0) 0 else (idx + 1) % devices.size]
        onSelectInput(next.id)
    }

    private fun cycleOutput() {
        val devices = state.outputDevices
        if (devices.isEmpty()) return
        val idx = devices.indexOfFirst { it.id == state.selectedOutputId }
        val next = devices[if (idx < 0) 0 else (idx + 1) % devices.size]
        onSelectOutput(next.id)
    }

    private fun text(
        value: String,
        size: Float,
        color: Int,
        bold: Boolean = false
    ) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun iconButton(
        symbol: String,
        action: () -> Unit
    ) = TextView(context).apply {
        text = symbol
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(WHITE)
        minWidth = dp(38)
        minHeight = dp(38)
        background = rounded(CARD, dp(12))
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
        }

    private fun setWindowFocusable(focusable: Boolean) {
        val p = params ?: return
        val v = root ?: return
        if (focusable) {
            p.flags = p.flags and
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            p.flags = p.flags or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            p.flags = p.flags or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
    }

    private fun hideKeyboard() {
        val input = context.getSystemService(
            Context.INPUT_METHOD_SERVICE
        ) as InputMethodManager
        codeInput?.let {
            input.hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
    }

    private fun resetQuickTimer() {
        handler.removeCallbacks(quickCollapse)
        if (mode == Mode.QUICK && !animating) {
            handler.postDelayed(quickCollapse, QUICK_TIMEOUT)
        }
    }

    private fun setMode(next: Mode) {
        if (mode == next || animating) return

        if (mode == Mode.BUBBLE && next == Mode.QUICK) {
            showQuickAnimated()
            return
        }
        if (mode == Mode.QUICK && next == Mode.BUBBLE) {
            collapseToBubbleAnimated()
            return
        }

        save()
        handler.removeCallbacks(quickCollapse)
        mode = next
        buildAndAdd()
    }

    private fun showQuickAnimated() {
        if (mode == Mode.QUICK || animating) return
        if (!state.connected) {
            setMode(Mode.PANEL)
            return
        }

        save()
        handler.removeCallbacks(quickCollapse)
        animating = true
        mode = Mode.QUICK

        removeView()
        val pill = createQuickPill()
        val p = createWindowParams(bubbleSize, quickHeight)
        params = p

        try {
            wm.addView(pill, p)
            root = pill
            updateState(state)
            quickButtonsContainer?.alpha = 0f

            val startW = bubbleSize
            val endW = quickWidth

            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    p.width = (startW + (endW - startW) * f).toInt()
                    quickButtonsContainer?.alpha = f
                    updateLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        animating = false
                        resetQuickTimer()
                    }
                })
                start()
            }
        } catch (_: Exception) {
            animating = false
            mode = Mode.BUBBLE
            root = null
            params = null
        }
    }

    private fun collapseToBubbleAnimated() {
        if (mode != Mode.QUICK || animating) return

        val p = params ?: return
        val view = root ?: return
        handler.removeCallbacks(quickCollapse)
        animating = true

        val startW = p.width
        val startAlpha = quickButtonsContainer?.alpha ?: 1f

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = AccelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                p.width = (startW + (bubbleSize - startW) * f).toInt()
                quickButtonsContainer?.alpha = startAlpha * (1 - f)
                updateLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animating = false
                    mode = Mode.BUBBLE
                    buildAndAdd()
                }
            })
            start()
        }
    }

    private fun attachDrag(view: View) {
        view.setOnTouchListener(DragTouchListener())
    }

    private fun attachBubbleTouch(
        view: View,
        onClick: (() -> Unit)? = null,
        onLongClick: (() -> Unit)? = null
    ) {
        view.setOnTouchListener(DragTouchListener(onClick, onLongClick))
    }

    private inner class DragTouchListener(
        private val onClick: (() -> Unit)? = null,
        private val onLongClick: (() -> Unit)? = null
    ) : View.OnTouchListener {

        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longPressed = false
        private var v: View? = null

        private val longPressRunnable = Runnable {
            longPressed = true
            v?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongClick?.invoke()
        }

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val p = params ?: return false
            v = view

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = p.x
                    startY = p.y
                    moved = false
                    longPressed = false
                    if (onLongClick != null) {
                        handler.postDelayed(longPressRunnable, 380)
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        if (!longPressed) {
                            handler.removeCallbacks(longPressRunnable)
                        }
                        moved = true
                        p.x = (startX + dx.toInt())
                            .coerceIn(0, max(0, screenWidth() - p.width))
                        p.y = (startY + dy.toInt())
                            .coerceIn(0, max(0, screenHeight() - p.height))
                        updateLayout()
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) {
                        onClick?.invoke()
                    }
                    save()
                    if (mode == Mode.QUICK) resetQuickTimer()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    save()
                    return true
                }
            }
            return false
        }
    }

    private fun updateLayout() {
        try {
            val view = root ?: return
            val p = params ?: return
            wm.updateViewLayout(view, p)
        } catch (_: Exception) {}
    }

    private fun save() {
        val p = params ?: return
        prefs.edit()
            .putInt("x", p.x)
            .putInt("y", p.y)
            .apply()
    }

    private fun removeView() {
        root?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        root = null
        bubbleView = null
        quickPill = null
        quickButtonsContainer = null
        quickMicIcon = null
        quickAudioIcon = null
        panelBody = null
        statusView = null
        playerView = null
        pairingGroup = null
        controlsGroup = null
        codeInput = null
        connectBtn = null
        micToggle = null
        audioToggle = null
        inputDeviceView = null
        outputDeviceView = null
        disconnectBtn = null
        leaveBtn = null
        testSpeakerBtn = null
    }

    private fun screenWidth() =
        context.resources.displayMetrics.widthPixels

    private fun screenHeight() =
        context.resources.displayMetrics.heightPixels

    private fun dp(value: Int) =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    private fun dpF(value: Float) =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )
}