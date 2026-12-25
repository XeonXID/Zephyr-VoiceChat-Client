
package id.zephyrnet.voicechat

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import id.zephyrnet.voicechat.audio.PcmAudioEngine
import id.zephyrnet.voicechat.audio.AudioDeviceOption
import id.zephyrnet.voicechat.overlay.VoiceOverlayManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VoiceUiState(
    val connected: Boolean = false,
    val player: String = "No Minecraft player linked",
    val status: String = "Gateway not connected",
    val muted: Boolean = false,
    val deafened: Boolean = false,
    val audioActive: Boolean = false,
    val overlayActive: Boolean = false,
    val inputDevices: List<AudioDeviceOption> = emptyList(),
    val outputDevices: List<AudioDeviceOption> = emptyList(),
    val selectedInputId: Int? = null,
    val selectedOutputId: Int? = null
)

class VoiceForegroundService : Service() {

    companion object {
        const val ACTION_CONNECT =
            "id.zephyrnet.voicechat.CONNECT"

        const val ACTION_RESUME =
            "id.zephyrnet.voicechat.RESUME"

        const val ACTION_DISCONNECT =
            "id.zephyrnet.voicechat.DISCONNECT"

        const val ACTION_LEAVE_SESSION =
            "id.zephyrnet.voicechat.LEAVE_SESSION"

        const val ACTION_MUTE =
            "id.zephyrnet.voicechat.MUTE"

        const val ACTION_DEAFEN =
            "id.zephyrnet.voicechat.DEAFEN"

        const val ACTION_SHOW_OVERLAY =
            "id.zephyrnet.voicechat.SHOW_OVERLAY"

        const val ACTION_SELECT_INPUT =
            "id.zephyrnet.voicechat.SELECT_INPUT"

        const val ACTION_SELECT_OUTPUT =
            "id.zephyrnet.voicechat.SELECT_OUTPUT"

        const val ACTION_TEST_SPEAKER =
            "id.zephyrnet.voicechat.TEST_SPEAKER"

        private const val CHANNEL_ID = "zephyr_voice"
        private const val NOTIFICATION_ID = 1001

        private const val PREFS = "zephyr_voice_session"
        private const val TOKEN_KEY = "session_token"

        private val _state = MutableStateFlow(VoiceUiState())
        val state = _state.asStateFlow()

        fun start(context: Context, code: String) {
            val intent = Intent(
                context,
                VoiceForegroundService::class.java
            ).apply {
                action = ACTION_CONNECT
                putExtra("pair_code", code)
            }

            startServiceCompat(context, intent)
        }

        fun resumeSavedSession(context: Context) {
            val intent = Intent(
                context,
                VoiceForegroundService::class.java
            ).apply {
                action = ACTION_RESUME
            }

            startServiceCompat(context, intent)
        }

        fun command(context: Context, action: String, deviceId: Int? = null) {
            val intent = Intent(
                context,
                VoiceForegroundService::class.java
            ).setAction(action).apply {
                if (deviceId != null) putExtra("device_id", deviceId)
            }

            startServiceCompat(context, intent)
        }

        private fun startServiceCompat(
            context: Context,
            intent: Intent
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var gateway: VoiceGatewayClient? = null
    private var audio: PcmAudioEngine? = null
    private var overlay: VoiceOverlayManager? = null

    private var muted = false
    private var deafened = false
    private var connecting = false
    private var shuttingDown = false

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()
        startAsForeground()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_CONNECT -> {
                val code = intent.getStringExtra("pair_code").orEmpty()
                connect(code)
            }

            ACTION_RESUME -> {
                val token = savedToken()

                if (token.isNullOrBlank()) {
                    updateStatus("Tidak ada sesi tersimpan · lakukan Pair")
                } else {
                    resume(token)
                }
            }

            ACTION_DISCONNECT -> {
                disconnectAndStop()
            }

            ACTION_LEAVE_SESSION -> {
                leaveSessionAndStop()
            }

            ACTION_MUTE -> {
                setMuted(!muted)
            }

            ACTION_DEAFEN -> {
                setDeafened(!deafened)
            }

            ACTION_SHOW_OVERLAY -> {
                showOverlay()
            }

            ACTION_SELECT_INPUT -> {
                intent.getIntExtra("device_id", -1).takeIf { it >= 0 }?.let(::selectInput)
            }

            ACTION_SELECT_OUTPUT -> {
                intent.getIntExtra("device_id", -1).takeIf { it >= 0 }?.let(::selectOutput)
            }

            ACTION_TEST_SPEAKER -> {
                audio?.testSpeaker() ?: updateStatus("Audio belum aktif")
            }

            null -> {
                // Android may recreate a START_STICKY service.
                val token = savedToken()

                if (
                    !token.isNullOrBlank() &&
                    gateway == null &&
                    !connecting
                ) {
                    resume(token)
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Zephyr VoiceChat",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Zephyr voice connection"
            setShowBadge(false)
        }

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun startAsForeground() {
        val notification = notification("Menyiapkan voice session…")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(
                NOTIFICATION_ID,
                notification
            )
        }
    }

    private fun notification(message: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
                }
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Zephyr VoiceChat")
            .setContentText(message)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateStatus(message: String) {
        _state.value = _state.value.copy(status = message)

        mainHandler.post {
            try {
                getSystemService(NotificationManager::class.java)
                    .notify(
                        NOTIFICATION_ID,
                        notification(message)
                    )
            } catch (t: Throwable) {
                Log.w("ZephyrService", "Notification update failed", t)
            }

            overlay?.updateState(_state.value)
        }
    }

    private fun savedToken(): String? {
        return getSharedPreferences(PREFS, MODE_PRIVATE)
            .getString(TOKEN_KEY, null)
    }

    private fun saveToken(token: String?) {
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .apply {
                if (token.isNullOrBlank()) {
                    remove(TOKEN_KEY)
                } else {
                    putString(TOKEN_KEY, token)
                }
            }
            .apply()
    }

    private fun connect(code: String) {
        if (connecting || _state.value.connected) {
            updateStatus("Koneksi sedang aktif atau diproses")
            return
        }

        if (code.isBlank()) {
            updateStatus("Masukkan kode pairing Minecraft")
            return
        }

        // A new pairing code starts a new pairing attempt.
        saveToken(null)

        muted = false
        deafened = false
        shuttingDown = false

        _state.value = VoiceUiState(
            status = "Menghubungkan ke Gateway…"
        )

        startGateway(code, null)
    }

    private fun resume(token: String) {
        if (connecting || _state.value.connected) return

        muted = false
        deafened = false
        shuttingDown = false

        _state.value = VoiceUiState(
            status = "Memulihkan sesi Gateway…"
        )

        startGateway("", token)
    }

    private fun startGateway(
        code: String,
        token: String?
    ) {
        if (
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            connecting = false
            updateStatus("Izin microphone belum diberikan")
            return
        }

        connecting = true

        // Stop any old local connection without deleting its saved token.
        gateway?.disconnectPreservingSession()
        gateway = null

        audio?.stop()
        audio = null

        releaseWakeLock()

        val audioManager =
            getSystemService(AUDIO_SERVICE) as AudioManager

        val engine = PcmAudioEngine(
            audioManager = audioManager,
            onCapturedFrame = { frame ->
                gateway?.sendAudioFrame(frame)
            },
            onStatus = { message ->
                updateStatus(message)
            }
        )

        audio = engine

        val client = VoiceGatewayClient(
            onStatus = { message ->
                Log.i("ZephyrGateway", message)

                if (
                    message.contains("Sesi tidak dapat dipulihkan", true) ||
                    message.contains("Pairing gagal:", true)
                ) {
                    saveToken(null)
                    connecting = false
                }

                if (
                    message.startsWith("Koneksi gagal:", true) &&
                    !message.contains("mencoba sambung ulang", true)
                ) {
                    connecting = false
                }

                updateStatus(message)
            },

            onPaired = { player, newToken ->
                connecting = false

                if (!newToken.isNullOrBlank()) {
                    saveToken(newToken)
                } else if (token != null) {
                    // Keep the existing token when resuming if the
                    // Gateway does not send a replacement token.
                    saveToken(token)
                }

                val started = engine.start()

                if (started) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }

                engine.setMuted(muted)
                engine.setDeafened(deafened)

                gateway?.sendToggle("browser_mute", muted)
                gateway?.sendToggle("browser_deafen", deafened)

                _state.value = _state.value.copy(
                    connected = true,
                    player = player,
                    muted = muted,
                    deafened = deafened,
                    audioActive = started,
                    inputDevices = engine.getInputDevices(),
                    outputDevices = engine.getOutputDevices(),
                    selectedInputId = engine.getSelectedInputId(),
                    selectedOutputId = engine.getSelectedOutputId(),
                    status = if (started) {
                        "Terhubung · audio aktif"
                    } else {
                        "Terhubung · audio gagal dimulai"
                    }
                )

                updateStatus(_state.value.status)
                showOverlayIfAllowed()
            },

            onAudioOut = { pcm, gain ->
                engine.enqueuePlayback(pcm, gain)
            },

            onDisconnected = {
                // Stop local audio while the Gateway is disconnected.
                engine.stop()
                releaseWakeLock()

                mainHandler.post {
                    _state.value = _state.value.copy(
                        connected = false,
                        player = "No Minecraft player linked",
                        audioActive = false
                    )

                    overlay?.updateState(_state.value)
                }
            }
        )

        gateway = client
        client.connectAndPair(code, token)
    }

    private fun refreshAudioDevices() {
        val engine = audio
        _state.value = _state.value.copy(
            inputDevices = engine?.getInputDevices().orEmpty(),
            outputDevices = engine?.getOutputDevices().orEmpty(),
            selectedInputId = engine?.getSelectedInputId(),
            selectedOutputId = engine?.getSelectedOutputId()
        )
        overlay?.updateState(_state.value)
    }

    private fun selectInput(id: Int) {
        val engine = audio ?: return updateStatus("Audio belum aktif")
        if (engine.selectInputDevice(id)) refreshAudioDevices()
    }

    private fun selectOutput(id: Int) {
        val engine = audio ?: return updateStatus("Audio belum aktif")
        if (engine.selectOutputDevice(id)) refreshAudioDevices()
    }

    private fun setMuted(value: Boolean) {
        muted = value

        audio?.setMuted(value)
        gateway?.sendToggle("browser_mute", value)

        _state.value = _state.value.copy(
            muted = value
        )

        updateStatus(
            if (value) {
                "Microphone muted"
            } else {
                "Microphone active"
            }
        )
    }

    private fun setDeafened(value: Boolean) {
        deafened = value

        audio?.setDeafened(value)
        gateway?.sendToggle("browser_deafen", value)

        _state.value = _state.value.copy(
            deafened = value
        )

        updateStatus(
            if (value) {
                "Audio output disabled"
            } else {
                "Audio output active"
            }
        )
    }

    private fun showOverlayIfAllowed() {
        if (overlay == null) {
            overlay = VoiceOverlayManager(
                context = this,

                onMute = {
                    setMuted(!muted)
                },

                onDeafen = {
                    setDeafened(!deafened)
                },

                onClose = {
                    _state.value = _state.value.copy(
                        overlayActive = false
                    )
                },

                onConnect = { code ->
                    connect(code)
                },

                onDisconnect = {
                    disconnectAndStop()
                },

                onSelectInput = { id -> selectInput(id) },
                onSelectOutput = { id -> selectOutput(id) },
                onTestSpeaker = { audio?.testSpeaker() }
            )
        }

        val manager = overlay ?: return

        if (!manager.hasPermission()) {
            updateStatus("Izinkan Display over other apps")
            return
        }

        manager.updateState(_state.value)
        manager.show()

        _state.value = _state.value.copy(
            overlayActive = true
        )
    }

    private fun showOverlay() {
        if (!_state.value.connected) {
            updateStatus("Hubungkan Minecraft terlebih dahulu")
            return
        }

        showOverlayIfAllowed()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return

        val powerManager =
            getSystemService(POWER_SERVICE) as PowerManager

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "ZephyrVoiceChat:AudioSession"
        ).apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (t: Throwable) {
            Log.w("ZephyrService", "Wake lock release failed", t)
        }

        wakeLock = null
    }

    /**
     * Normal disconnect:
     * - Closes WebSocket.
     * - Preserves the session token.
     * - Stops microphone and speaker engine.
     * - Hides overlay.
     * - Releases wake lock.
     * - Stops foreground service.
     */
    private fun disconnectAndStop() {
        if (shuttingDown) return
        shuttingDown = true
        connecting = false

        gateway?.disconnectPreservingSession()
        gateway = null

        audio?.stop()
        audio = null

        releaseWakeLock()

        overlay?.hide()
        overlay = null

        muted = false
        deafened = false

        _state.value = VoiceUiState(
            status = if (savedToken().isNullOrBlank()) {
                "Terputus"
            } else {
                "Terputus · sesi tersimpan"
            }
        )

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Explicitly leave the Minecraft session.
     * This is different from normal disconnect.
     */
    private fun leaveSessionAndStop() {
        if (shuttingDown) return
        shuttingDown = true
        connecting = false

        gateway?.leaveSession()
        gateway = null

        audio?.stop()
        audio = null

        releaseWakeLock()

        overlay?.hide()
        overlay = null

        saveToken(null)

        muted = false
        deafened = false

        _state.value = VoiceUiState(
            status = "Keluar dari sesi Minecraft"
        )

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        connecting = false

        // If the Android service is destroyed unexpectedly,
        // close the local connection but preserve the saved token.
        gateway?.disconnectPreservingSession()
        gateway = null

        audio?.stop()
        audio = null

        releaseWakeLock()

        overlay?.hide()
        overlay = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
