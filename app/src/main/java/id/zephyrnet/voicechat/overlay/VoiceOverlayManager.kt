package id.zephyrnet.voicechat.overlay

import android.content.Context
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
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import id.zephyrnet.voicechat.R
import id.zephyrnet.voicechat.VoiceGatewayClient
import id.zephyrnet.voicechat.VoiceUiState
import id.zephyrnet.voicechat.audio.AudioDeviceOption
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
    private val onTestSpeaker: () -> Unit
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
    private val bubbleSize get() = dp(60)
    private val quickHeight get() = dp(60)
    private var bubbleView: BubbleView? = null
    private var quickPill: LinearLayout? = null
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
    private var quickMic: TextView? = null
    private var quickAudio: TextView? = null

    private val quickCollapse = Runnable {
        if (mode == Mode.QUICK) setMode(Mode.BUBBLE)
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)

    fun updateMicLevel(level: Float) {
        micLevel = level.coerceIn(0f, 1f)
        bubbleView?.setLevel(
            micLevel,
            state.connected && !state.muted
        )
    }

    fun updateState(newState: VoiceUiState) {
        state = newState
        bubbleView?.setLevel(
            micLevel,
            newState.connected && !newState.muted
        )

        quickMic?.let {
            it.text = "MIC"
            it.setTextColor(if (newState.muted) MUTED else LIME)
            it.background = rounded(
                if (newState.muted) CARD_HI else CARD, dp(14)
            )
        }
        quickAudio?.let {
            it.text = "AUD"
            it.setTextColor(if (newState.deafened) MUTED else LIME)
            it.background = rounded(
                if (newState.deafened) CARD_HI else CARD, dp(14)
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
        removeView()
        params = null
        handler.removeCallbacks(quickCollapse)
    }

    fun showPanel() {
        setMode(Mode.PANEL)
    }

    private fun buildAndAdd() {
        removeView()

        val (view, w, h) = when (mode) {
            Mode.BUBBLE -> Triple(createBubble(), bubbleSize, bubbleSize)
            Mode.QUICK -> {
                val v = createQuickPill()
                Triple(v, dp(196), quickHeight)
            }
            Mode.PANEL -> {
                val v = createPanel()
                val widthSpec = View.MeasureSpec.makeMeasureSpec(
                    dp(304),
                    View.MeasureSpec.EXACTLY
                )
                val heightSpec = View.MeasureSpec.makeMeasureSpec(
                    0,
                    View.MeasureSpec.UNSPECIFIED
                )
                v.measure(widthSpec, heightSpec)
                val natural = v.measuredHeight
                val capped = natural.coerceIn(
                    dp(140),
                    screenHeight() - dp(90)
                )
                Triple(v, dp(304), capped)
            }
        }

        val p = WindowManager.LayoutParams(
            w,
            h,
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
            setLevel(micLevel, state.connected && !state.muted)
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
            setOnTouchListener(DragTouchListener {})
        }
        quickPill = pill

        quickMic = quickButton("MIC") {
            onMute()
            resetQuickTimer()
            updateState(state)
        }
        quickAudio = quickButton("AUD") {
            onDeafen()
            resetQuickTimer()
            updateState(state)
        }
        val endBtn = quickButton("END", danger = true) {
            onDisconnect()
        }

        pill.addView(
            quickMic,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(4)
            }
        )
        pill.addView(
            quickAudio,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(4)
            }
        )
        pill.addView(
            endBtn,
            LinearLayout.LayoutParams(0, dp(48), 1f)
        )

        pill.setOnClickListener {
            setMode(Mode.BUBBLE)
        }

        return pill
    }

    private fun quickButton(
        label: String,
        danger: Boolean = false,
        action: () -> Unit
    ) = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(if (danger) DANGER else LIME)
        background = rounded(if (danger) CARD else CARD_HI, dp(14))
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

        inputDeviceView = deviceButton("MIC: Default") {
            cycleInput()
        }
        controlsGroup?.addView(
            inputDeviceView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { topMargin = dp(10) }
        )

        outputDeviceView = deviceButton("OUT: Default") {
            cycleOutput()
        }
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
            setOnClickListener {
                onTestSpeaker()
            }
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
            setOnClickListener {
                onDisconnect()
            }
        }
        leaveBtn?.visibility = View.GONE

        controlsGroup?.addView(leaveBtn)

        panelBody?.addView(controlsGroup)

        scroll.addView(panelBody)
        panel.addView(scroll)

        return panel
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
        try {
            wm.updateViewLayout(v, p)
        } catch (_: Exception) {
        }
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
        if (mode == Mode.QUICK) {
            handler.postDelayed(quickCollapse, QUICK_TIMEOUT)
        }
    }

    private fun setMode(next: Mode) {
        if (mode == next) return
        save()
        handler.removeCallbacks(quickCollapse)
        mode = next
        buildAndAdd()
    }

    private fun attachDrag(view: View) {
        view.setOnTouchListener(DragTouchListener {})
    }

    private inner class DragTouchListener(
        private val onClick: (() -> Unit)? = null
    ) : View.OnTouchListener {

        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longPressed = false

        private val longPressRunnable = Runnable {
            longPressed = true
            v?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            pendingLongClick?.invoke()
        }

        private var v: View? = null
        private var pendingLongClick: (() -> Unit)? = null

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
                    pendingLongClick = currentLongClick
                    if (pendingLongClick != null) {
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

    private var currentLongClick: (() -> Unit)? = null

    private fun attachBubbleTouch(
        view: View,
        onClick: () -> Unit,
        onLongClick: () -> Unit
    ) {
        currentLongClick = onLongClick
        view.setOnTouchListener(DragTouchListener(onClick))
    }

    private fun updateLayout() {
        try {
            val view = root ?: return
            val p = params ?: return
            wm.updateViewLayout(view, p)
        } catch (_: Exception) {
        }
    }

    private fun save() {
        val p = params ?: return
        prefs.edit()
            .putInt("x", p.x)
            .putInt("y", p.y)
            .apply()
    }

    private fun removeView() {
        handler.removeCallbacks(quickCollapse)
        root?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        root = null
        bubbleView = null
        quickPill = null
        quickMic = null
        quickAudio = null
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
        currentLongClick = null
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