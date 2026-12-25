
package id.zephyrnet.voicechat.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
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
    private enum class Mode { PANEL, BALL, EDGE }

    companion object {
        private const val PREFS = "zephyr_overlay"
        private const val DELAY = 60_000L

        private const val BG = 0xFF171C23.toInt()
        private const val CARD = 0xFF252D38.toInt()
        private const val LIME = 0xFFC7FF45.toInt()
        private const val MUTED = 0xFFADB6C2.toInt()
        private const val WHITE = Color.WHITE
    }

    private val wm =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val prefs =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val handler = Handler(Looper.getMainLooper())

    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null

    private var mode = runCatching {
        Mode.valueOf(prefs.getString("mode", "PANEL") ?: "PANEL")
    }.getOrDefault(Mode.PANEL)

    private var state = VoiceUiState()

    private var panelWidth = prefs.getInt("width", dp(300))
    private var panelHeight = prefs.getInt("height", dp(430))

    private var statusView: TextView? = null
    private var playerView: TextView? = null
    private var micView: TextView? = null
    private var audioView: TextView? = null
    private var inputDeviceView: TextView? = null
    private var outputDeviceView: TextView? = null
    private var connectView: Button? = null
    private var codeInput: EditText? = null
    private var disconnectView: Button? = null
    private var testSpeakerView: Button? = null
    private var body: LinearLayout? = null

    private val autoHide = Runnable {
        when (mode) {
            Mode.PANEL -> setMode(Mode.BALL)
            Mode.BALL -> setMode(Mode.EDGE)
            Mode.EDGE -> Unit
        }
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)

    fun updateState(newState: VoiceUiState) {
        state = newState

        statusView?.text = newState.status

        playerView?.text = if (newState.connected) {
            "Player: ${newState.player}"
        } else {
            "Belum terhubung ke Minecraft"
        }

        micView?.let {
            it.text = "MIC\n${if (newState.muted) "OFF" else "ON"}"
            it.setTextColor(if (newState.muted) MUTED else LIME)
        }

        audioView?.let {
            it.text = "AUDIO\n${if (newState.deafened) "OFF" else "ON"}"
            it.setTextColor(if (newState.deafened) MUTED else LIME)
        }

        inputDeviceView?.text = selectedDeviceLabel(
            newState.inputDevices,
            newState.selectedInputId,
            "MIC"
        )

        outputDeviceView?.text = selectedDeviceLabel(
            newState.outputDevices,
            newState.selectedOutputId,
            "OUT"
        )

        connectView?.visibility =
            if (newState.connected) View.GONE else View.VISIBLE

        codeInput?.visibility =
            if (newState.connected) View.GONE else View.VISIBLE

        disconnectView?.visibility =
            if (newState.connected) View.VISIBLE else View.GONE

        testSpeakerView?.isEnabled = newState.audioActive
        inputDeviceView?.isEnabled = newState.audioActive &&
            newState.inputDevices.isNotEmpty()
        outputDeviceView?.isEnabled = newState.audioActive &&
            newState.outputDevices.isNotEmpty()

        if (root != null) resetTimer()
    }

    private fun selectedDeviceLabel(
        devices: List<AudioDeviceOption>,
        selectedId: Int?,
        prefix: String
    ): String {
        val selected = devices.firstOrNull { it.id == selectedId }
            ?: devices.firstOrNull()

        return if (selected == null) {
            "$prefix: Default"
        } else {
            "$prefix: ${selected.label}"
        }
    }

    @Suppress("DEPRECATION")
    fun show() {
        if (root != null || !hasPermission()) return

        val maxW = max(dp(220), screenWidth() - dp(16))
        val maxH = max(dp(180), screenHeight() - dp(48))

        panelWidth = panelWidth.coerceIn(dp(220), min(dp(420), maxW))
        panelHeight = panelHeight.coerceIn(dp(300), min(dp(560), maxH))

        val isPanel = mode == Mode.PANEL

        val p = WindowManager.LayoutParams(
            if (isPanel) panelWidth else dp(60),
            if (isPanel) panelHeight else dp(60),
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
            y = prefs.getInt("y", dp(100))
            softInputMode =
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        params = p

        val view = when (mode) {
            Mode.PANEL -> createPanel()
            Mode.BALL -> createBall()
            Mode.EDGE -> createEdge()
        }

        try {
            wm.addView(view, p)
            root = view

            if (mode == Mode.EDGE) positionAtEdge()

            updateState(state)
            resetTimer()
        } catch (_: Exception) {
            root = null
            params = null
        }
    }

    private fun createPanel(): View {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rounded(BG, dp(22))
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
            LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginEnd = dp(8)
            }
        )

        val brand = text("ZEPHYR VOICE", 14f, LIME, true)
        header.addView(
            brand,
            LinearLayout.LayoutParams(0, dp(42), 1f)
        )

        header.addView(iconButton("−") {
            setMode(Mode.BALL)
        })

        header.addView(iconButton("×") {
            hide()
            onClose()
        })

        panel.addView(header)
        attachDrag(header)

        statusView = text(state.status, 12f, MUTED).apply {
            setPadding(0, dp(7), 0, dp(5))
        }
        panel.addView(statusView)

        playerView = text(
            if (state.connected) "Player: ${state.player}"
            else "Belum terhubung ke Minecraft",
            12f,
            WHITE,
            true
        )
        panel.addView(playerView)

        val scroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }

        codeInput = EditText(context).apply {
            hint = "Masukkan pairing code"
            isSingleLine = true
            textSize = 15f
            setTextColor(WHITE)
            setHintTextColor(MUTED)
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(CARD, dp(12))
            filters = arrayOf(
                android.text.InputFilter.LengthFilter(12)
            )

            setOnFocusChangeListener { _, focused ->
                setWindowFocusable(focused)
            }
        }

        connectView = Button(context).apply {
            text = "CONNECT"
            setTextColor(Color.BLACK)
            isAllCaps = false
            setBackgroundColor(LIME)

            setOnClickListener {
                val code = codeInput?.text?.toString()?.trim().orEmpty()

                if (code.length < 6) {
                    statusView?.text = "Kode pairing minimal 6 karakter"
                } else {
                    hideKeyboard()
                    setWindowFocusable(false)
                    onConnect(code)
                    statusView?.text = "Menghubungkan ke Gateway…"
                }

                resetTimer()
            }
        }

        disconnectView = Button(context).apply {
            text = "DISCONNECT"
            isAllCaps = false
            setTextColor(WHITE)
            setBackgroundColor(0xFF9D3434.toInt())

            setOnClickListener {
                onDisconnect()
                resetTimer()
            }
        }

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        micView = control("MIC", state.muted)
        audioView = control("AUDIO", state.deafened)

        micView?.setOnClickListener {
            onMute()
            resetTimer()
        }

        audioView?.setOnClickListener {
            onDeafen()
            resetTimer()
        }

        controls.addView(
            micView,
            LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                marginEnd = dp(4)
            }
        )

        controls.addView(
            audioView,
            LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                marginStart = dp(4)
            }
        )

        inputDeviceView = deviceButton("MIC: Default") {
            cycleInputDevice()
        }

        outputDeviceView = deviceButton("OUT: Default") {
            cycleOutputDevice()
        }

        testSpeakerView = Button(context).apply {
            text = "TEST SPEAKER"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setBackgroundColor(LIME)
            setOnClickListener {
                onTestSpeaker()
                resetTimer()
            }
        }

        body?.addView(codeInput)
        body?.addView(connectView)
        body?.addView(disconnectView)
        body?.addView(controls)
        body?.addView(inputDeviceView)
        body?.addView(outputDeviceView)
        body?.addView(testSpeakerView)

        scroll.addView(body)

        panel.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        val footer = text("Drag header · Resize below", 10f, MUTED)
        footer.setPadding(0, dp(7), 0, 0)
        panel.addView(footer)

        val resize = TextView(context).apply {
            text = "⤡"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(LIME)
            background = rounded(CARD, dp(10))
            minHeight = dp(34)
        }

        panel.addView(
            resize,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(34)
            )
        )

        attachResize(resize)

        return panel
    }

    private fun cycleInputDevice() {
        val devices = state.inputDevices
        if (devices.isEmpty()) return

        val currentIndex = devices.indexOfFirst {
            it.id == state.selectedInputId
        }

        val next = devices[
            if (currentIndex < 0) 0 else (currentIndex + 1) % devices.size
        ]

        onSelectInput(next.id)
        resetTimer()
    }

    private fun cycleOutputDevice() {
        val devices = state.outputDevices
        if (devices.isEmpty()) return

        val currentIndex = devices.indexOfFirst {
            it.id == state.selectedOutputId
        }

        val next = devices[
            if (currentIndex < 0) 0 else (currentIndex + 1) % devices.size
        ]

        onSelectOutput(next.id)
        resetTimer()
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
        minHeight = dp(44)
        background = rounded(CARD, dp(12))
        setOnClickListener {
            action()
        }
    }

    private fun createBall(): View =
        TextView(context).apply {
            text = "V"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            background = rounded(LIME, dp(40))
            elevation = dp(12).toFloat()
            setOnClickListener {
                setMode(Mode.PANEL)
            }
            attachDrag(this)
        }

    private fun createEdge(): View =
        TextView(context).apply {
            text = "‹"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(LIME)
            background = rounded(BG, dp(14))
            elevation = dp(12).toFloat()
            setOnClickListener {
                setMode(Mode.PANEL)
            }
            attachDrag(this)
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
        textSize = 22f
        gravity = Gravity.CENTER
        setTextColor(WHITE)
        minWidth = dp(40)
        minHeight = dp(40)
        background = rounded(CARD, dp(12))
        setOnClickListener {
            action()
            resetTimer()
        }
    }

    private fun control(
        label: String,
        disabled: Boolean
    ) = TextView(context).apply {
        text = "$label\n${if (disabled) "OFF" else "ON"}"
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(if (disabled) MUTED else LIME)
        background = rounded(CARD, dp(14))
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

    private fun resetTimer() {
        handler.removeCallbacks(autoHide)

        if (root != null && mode != Mode.EDGE) {
            handler.postDelayed(autoHide, DELAY)
        }
    }

    private fun setMode(next: Mode) {
        if (mode == next) return

        save()
        mode = next

        prefs.edit()
            .putString("mode", mode.name)
            .apply()

        removeView()
        params = null
        show()
    }

    private fun attachDrag(view: View) {
        view.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f
            var sy = 0f
            var ix = 0
            var iy = 0
            var moved = false

            override fun onTouch(
                v: View,
                event: MotionEvent
            ): Boolean {
                val p = params ?: return false

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = event.rawX
                        sy = event.rawY
                        ix = p.x
                        iy = p.y
                        moved = false
                        handler.removeCallbacks(autoHide)
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - sx).toInt()
                        val dy = (event.rawY - sy).toInt()

                        if (abs(dx) > dp(4) || abs(dy) > dp(4)) {
                            moved = true
                        }

                        if (moved) {
                            p.x = (ix + dx).coerceIn(
                                0,
                                max(0, screenWidth() - p.width)
                            )

                            p.y = (iy + dy).coerceIn(
                                0,
                                max(0, screenHeight() - p.height)
                            )

                            updateLayout()
                        }

                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!moved) v.performClick()
                        save()
                        resetTimer()
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        resetTimer()
                        return true
                    }
                }

                return false
            }
        })
    }

    private fun attachResize(view: View) {
        view.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f
            var sy = 0f
            var startW = 0
            var startH = 0

            override fun onTouch(
                v: View,
                event: MotionEvent
            ): Boolean {
                val p = params ?: return false

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = event.rawX
                        sy = event.rawY
                        startW = p.width
                        startH = p.height
                        handler.removeCallbacks(autoHide)
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val maxW = max(dp(220), screenWidth() - p.x)
                        val maxH = max(dp(300), screenHeight() - p.y)

                        p.width = (
                            startW + (event.rawX - sx).toInt()
                        ).coerceIn(
                            dp(220),
                            min(dp(420), maxW)
                        )

                        p.height = (
                            startH + (event.rawY - sy).toInt()
                        ).coerceIn(
                            dp(300),
                            min(dp(560), maxH)
                        )

                        panelWidth = p.width
                        panelHeight = p.height

                        updateLayout()
                        return true
                    }

                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> {
                        save()
                        resetTimer()
                        return true
                    }
                }

                return false
            }
        })
    }

    private fun positionAtEdge() {
        val p = params ?: return

        p.x = max(0, screenWidth() - dp(30))
        p.y = p.y.coerceIn(
            dp(20),
            max(dp(20), screenHeight() - dp(100))
        )

        updateLayout()
    }

    private fun rounded(
        color: Int,
        radius: Int
    ) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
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
            .putInt("width", panelWidth)
            .putInt("height", panelHeight)
            .putString("mode", mode.name)
            .apply()
    }

    private fun removeView() {
        handler.removeCallbacks(autoHide)

        root?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }

        root = null
        statusView = null
        playerView = null
        micView = null
        audioView = null
        inputDeviceView = null
        outputDeviceView = null
        connectView = null
        codeInput = null
        disconnectView = null
        testSpeakerView = null
        body = null
    }

    fun hide() {
        save()
        removeView()
        params = null
    }

    fun showPanel() {
        setMode(Mode.PANEL)
    }

    private fun screenWidth() =
        context.resources.displayMetrics.widthPixels

    private fun screenHeight() =
        context.resources.displayMetrics.heightPixels

    private fun dp(value: Int) =
        (value * context.resources.displayMetrics.density).toInt()
}
