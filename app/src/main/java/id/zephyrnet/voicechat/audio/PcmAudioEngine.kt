package id.zephyrnet.voicechat.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class AudioDeviceOption(
    val id: Int,
    val label: String,
    val type: Int
)

class PcmAudioEngine(
    private val audioManager: AudioManager,
    private val onCapturedFrame: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onMicLevel: (Float, Boolean) -> Unit = { _, _ -> },
    initialSettings: AudioSettings = AudioSettings()
) {
    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_BYTES = 1_920
        private const val TAG = "ZephyrAudio"

        private const val JITTER_BUFFER_SEC = 0.060
        private const val JITTER_RESET_SEC = 0.040
        private const val JITTER_LAG_THRESHOLD_SEC = 0.100
    }

    private data class PlaybackPacket(
        val pcm: ByteArray,
        val testTone: Boolean = false
    )

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val deafened = AtomicBoolean(false)
    private val playbackQueue = ArrayBlockingQueue<PlaybackPacket>(24)

    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var selectedInputId: Int? = null
    @Volatile private var selectedOutputId: Int? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var autoGainControl: AutomaticGainControl? = null
    @Volatile private var hardwareAecActive = false
    @Volatile private var hardwareNsActive = false
    @Volatile private var hardwareAgcActive = false
    @Volatile private var softwareAec: SoftwareAec? = null
    @Volatile private var softwareAecActive = false
    @Volatile private var halfDuplexActive = false
    @Volatile private var lastPlaybackMs = 0L
    @Volatile private var nextPlayTimeSec = 0.0
    @Volatile private var originalAudioMode: Int = AudioManager.MODE_NORMAL
    private val micGain = AtomicReference(1.0f)
    private val micThreshold = AtomicReference(0.025f)
    private val noiseGateEnabled = AtomicBoolean(false)
    private val noiseGateThreshold = AtomicReference(0.015f)
    private val halfDuplexTailMs = AtomicLong(150L)
    private val agcEnabled = AtomicBoolean(false)
    @Volatile private var ngGain = 1.0f
    @Volatile private var currentSettings: AudioSettings = initialSettings

    init {
        applySettings(initialSettings)
    }

    /**
     * Apply live settings. Bisa dipanggil kapan saja saat running.
     *
     * Perubahan yang berlaku LIVE (tidak perlu reconnect):
     *  - micGain, noiseGateEnabled, noiseGateThreshold
     *  - halfDuplexTailMs, softwareAecDelayMs
     *  - agcEnabled (live enable/disable hardware AGC)
     *
     * Perubahan yang butuh RECONNECT (restart service):
     *  - aecMode (butuh re-init audio session)
     */
    fun applySettings(s: AudioSettings) {
        currentSettings = s

        micGain.set(s.micGain.coerceIn(0.1f, 3.0f))
        micThreshold.set(s.micThreshold.coerceIn(0.001f, 0.5f))
        noiseGateEnabled.set(s.noiseGateEnabled)
        noiseGateThreshold.set(s.noiseGateThreshold.coerceIn(0.001f, 0.2f))
        halfDuplexTailMs.set(s.halfDuplexTailMs.toLong().coerceIn(20L, 500L))
        agcEnabled.set(s.agcEnabled)
        softwareAec?.delaySamples = s.softwareAecDelayMs * SAMPLE_RATE / 1000

        try {
            val ns = noiseSuppressor
            if (s.noiseGateEnabled) {
                if (ns == null && recorder != null && recorder!!.audioSessionId > 0) {
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(recorder!!.audioSessionId)
                        noiseSuppressor?.enabled = true
                        hardwareNsActive = noiseSuppressor?.enabled == true
                    }
                } else if (ns != null) {
                    ns.enabled = true
                    hardwareNsActive = ns.enabled
                }
            } else {
                ns?.enabled = false
                hardwareNsActive = false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Live noise suppressor toggle failed", t)
        }

        try {
            val agc = autoGainControl
            if (s.agcEnabled) {
                if (agc == null && recorder != null && recorder!!.audioSessionId > 0) {
                    if (AutomaticGainControl.isAvailable()) {
                        autoGainControl = AutomaticGainControl.create(
                            recorder!!.audioSessionId
                        )
                        autoGainControl?.enabled = true
                        hardwareAgcActive = autoGainControl?.enabled == true
                    }
                } else if (agc != null) {
                    agc.enabled = true
                    hardwareAgcActive = agc.enabled
                }
            } else {
                agc?.enabled = false
                hardwareAgcActive = false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Live AGC toggle failed", t)
        }

        Log.i(
            TAG,
            "applySettings: micGain=${s.micGain} micThreshold=${s.micThreshold} " +
                "ng=${s.noiseGateEnabled} ngThreshold=${s.noiseGateThreshold} " +
                "aecMode=${s.aecMode} agc=${s.agcEnabled}"
        )
    }

    fun getInputDevices(): List<AudioDeviceOption> = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource }
            .map { AudioDeviceOption(it.id, deviceLabel(it, true), it.type) }
    } catch (_: SecurityException) { emptyList() }

    fun getOutputDevices(): List<AudioDeviceOption> = try {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink }
            .map { AudioDeviceOption(it.id, deviceLabel(it, false), it.type) }
    } catch (_: SecurityException) { emptyList() }

    private fun deviceLabel(d: AudioDeviceInfo, input: Boolean): String {
        val name = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in microphone"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone loudspeaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                if (input) "Wired headset microphone" else "Wired headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                if (input) "Bluetooth microphone" else "Bluetooth headset"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth audio"
            AudioDeviceInfo.TYPE_USB_HEADSET ->
                if (input) "USB headset microphone" else "USB headset"
            else -> d.productName?.toString()?.takeIf { it.isNotBlank() }
                ?: if (input) "Microphone" else "Audio output"
        }
        val product = d.productName?.toString()
            ?.takeIf { it.isNotBlank() && it != name }
        return if (product != null) "$name · $product" else name
    }

    fun getSelectedInputId(): Int? = selectedInputId
    fun getSelectedOutputId(): Int? = selectedOutputId

    fun selectInputDevice(id: Int?): Boolean {
        val device = getInputDevices().firstOrNull { it.id == id }
        if (id != null && device == null) {
            onStatus("Microphone tidak tersedia"); return false
        }
        val nativeDevice = if (id == null) null else
            findDevice(id, AudioManager.GET_DEVICES_INPUTS)
        if (id != null && nativeDevice == null) {
            onStatus("Microphone tidak ditemukan"); return false
        }
        val success = try {
            if (nativeDevice == null) recorder?.setPreferredDevice(null) ?: true
            else recorder?.setPreferredDevice(nativeDevice) ?: true
        } catch (t: Throwable) { Log.e(TAG, "Input routing failed", t); false }

        if (success) {
            selectedInputId = id
            onStatus("Input: ${device?.label ?: "Default microphone"}")
        } else onStatus("Gagal memilih microphone")
        return success
    }

    fun selectOutputDevice(id: Int?): Boolean {
        val device = getOutputDevices().firstOrNull { it.id == id }
        if (id != null && device == null) {
            onStatus("Speaker tidak tersedia"); return false
        }
        val nativeDevice = if (id == null) null else
            findDevice(id, AudioManager.GET_DEVICES_OUTPUTS)
        if (id != null && nativeDevice == null) {
            onStatus("Speaker tidak ditemukan"); return false
        }
        val success = try {
            if (nativeDevice == null) track?.setPreferredDevice(null) ?: true
            else track?.setPreferredDevice(nativeDevice) ?: true
        } catch (t: Throwable) { Log.e(TAG, "Output routing failed", t); false }

        if (success) {
            selectedOutputId = id
            onStatus("Output: ${device?.label ?: "Default speaker"}")
        } else onStatus("Gagal memilih speaker")
        return success
    }

    private fun findDevice(id: Int, flag: Int): AudioDeviceInfo? = try {
        audioManager.getDevices(flag).firstOrNull { it.id == id }
    } catch (_: SecurityException) { null }

    fun start(): Boolean {
        if (running.get()) return true
        val minIn = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        val minOut = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        if (minIn <= 0 || minOut <= 0) {
            onStatus("Audio device does not support 48 kHz PCM"); return false
        }

        var input: AudioRecord? = null
        var output: AudioTrack? = null

        return try {
            originalAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            input = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn * 4, FRAME_BYTES * 4))

            if (input.state != AudioRecord.STATE_INITIALIZED) {
                input.release()
                audioManager.mode = originalAudioMode
                onStatus("Microphone initialization failed"); return false
            }

            val settings = currentSettings
            val aecMode = settings.aecMode
            val hardwareAllowed = when (aecMode) {
                AecMode.AUTO, AecMode.HARDWARE -> true
                AecMode.SOFTWARE, AecMode.HALF_DUPLEX, AecMode.OFF -> false
            }

            enableHardwareEffects(
                sessionId = input.audioSessionId,
                enableAec = hardwareAllowed,
                enableAgc = settings.agcEnabled,
                enableNoiseSuppression = settings.noiseGateEnabled
            )

            when (aecMode) {
                AecMode.AUTO -> {
                    if (!hardwareAecActive) {
                        enableSoftwareAec(settings.softwareAecDelayMs)
                    }
                }
                AecMode.HARDWARE -> {
                    if (!hardwareAecActive) {
                        Log.w(TAG, "HARDWARE AEC requested but not available — fallback SW")
                        onStatus("Hardware AEC unavailable — fallback to software")
                        enableSoftwareAec(settings.softwareAecDelayMs)
                    }
                }
                AecMode.SOFTWARE -> {
                    disableHardwareAec()
                    enableSoftwareAec(settings.softwareAecDelayMs)
                }
                AecMode.HALF_DUPLEX -> {
                    disableHardwareAec()
                    halfDuplexActive = true
                    Log.i(TAG, "Half-duplex mode active (tail=${settings.halfDuplexTailMs}ms)")
                }
                AecMode.OFF -> {
                    disableHardwareAec()
                    Log.i(TAG, "AEC mode OFF — no echo cancellation")
                }
            }

            output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(maxOf(minOut * 6, FRAME_BYTES * 6))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (output.state != AudioTrack.STATE_INITIALIZED) {
                disableHardwareEffects()
                input.release(); output.release()
                audioManager.mode = originalAudioMode
                onStatus("Speaker/headset output initialization failed")
                return false
            }

            recorder = input
            track = output
            selectedInputId?.let { selectInputDevice(it) }
            selectedOutputId?.let { selectOutputDevice(it) }

            playbackQueue.clear()
            nextPlayTimeSec = 0.0
            lastPlaybackMs = 0L
            ngGain = 1.0f
            running.set(true)

            input.startRecording()
            output.play()

            startCaptureLoop(input)
            startPlaybackLoop(output)

            val modes = buildString {
                append("48kHz PCM")
                append(" · ")
                when {
                    hardwareAecActive -> append("AEC=HW")
                    softwareAecActive -> append("AEC=SW")
                    halfDuplexActive -> append("AEC=HalfDup")
                    else -> append("AEC=Off")
                }
                append(" · NS=")
                append(if (hardwareNsActive) "HW" else "Gate")
                append(" · AGC=")
                append(if (hardwareAgcActive) "HW" else "Off")
                append(" · gain=${"%.2f".format(micGain.get())}×")
            }
            onStatus("Audio engine: $modes")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Audio start failed", t)
            running.set(false)
            disableHardwareEffects()
            try { input?.release() } catch (_: Throwable) {}
            try { output?.release() } catch (_: Throwable) {}
            recorder = null; track = null
            try { audioManager.mode = originalAudioMode } catch (_: Throwable) {}
            onStatus("Audio start failed: ${t.message ?: "device error"}")
            false
        }
    }

    private fun enableHardwareEffects(
        sessionId: Int,
        enableAec: Boolean,
        enableAgc: Boolean,
        enableNoiseSuppression: Boolean
    ) {
        if (enableAec) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(sessionId)
                    echoCanceler?.enabled = true
                    hardwareAecActive = echoCanceler?.enabled == true
                    Log.i(TAG, "HW AEC: available=true enabled=$hardwareAecActive")
                } else {
                    hardwareAecActive = false
                    Log.w(TAG, "HW AEC: not available")
                }
            } catch (t: Throwable) {
                hardwareAecActive = false
                Log.e(TAG, "HW AEC create failed", t)
            }
        } else {
            hardwareAecActive = false
            Log.i(TAG, "HW AEC: skipped (mode disallows)")
        }

        try {
            if (enableNoiseSuppression && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)
                noiseSuppressor?.enabled = true
                hardwareNsActive = noiseSuppressor?.enabled == true
                Log.i(TAG, "HW NS: enabled=$hardwareNsActive")
            } else {
                hardwareNsActive = false
                Log.i(TAG, "HW NS: off (setting or unavailable)")
            }
        } catch (t: Throwable) {
            hardwareNsActive = false
            Log.e(TAG, "HW NS create failed", t)
        }

        if (enableAgc) {
            try {
                if (AutomaticGainControl.isAvailable()) {
                    autoGainControl = AutomaticGainControl.create(sessionId)
                    autoGainControl?.enabled = true
                    hardwareAgcActive = autoGainControl?.enabled == true
                    Log.i(TAG, "HW AGC: enabled=$hardwareAgcActive")
                } else {
                    hardwareAgcActive = false
                    Log.w(TAG, "HW AGC: not available")
                }
            } catch (t: Throwable) {
                hardwareAgcActive = false
                Log.e(TAG, "HW AGC create failed", t)
            }
        } else {
            hardwareAgcActive = false
            Log.i(TAG, "HW AGC: off (setting)")
        }
    }

    private fun disableHardwareAec() {
        try { echoCanceler?.enabled = false } catch (_: Throwable) {}
        try { echoCanceler?.release() } catch (_: Throwable) {}
        echoCanceler = null
        hardwareAecActive = false
    }

    private fun disableHardwareEffects() {
        disableHardwareAec()
        try { noiseSuppressor?.enabled = false } catch (_: Throwable) {}
        try { noiseSuppressor?.release() } catch (_: Throwable) {}
        noiseSuppressor = null
        try { autoGainControl?.enabled = false } catch (_: Throwable) {}
        try { autoGainControl?.release() } catch (_: Throwable) {}
        autoGainControl = null
        hardwareNsActive = false
        hardwareAgcActive = false
    }

    private fun enableSoftwareAec(delayMs: Int) {
        softwareAec = SoftwareAec(
            sampleRate = SAMPLE_RATE,
            filterLength = 512,
            delayMs = delayMs
        )
        softwareAecActive = true
        Log.i(TAG, "Software AEC active (delay=${delayMs}ms)")
    }

    private fun startCaptureLoop(input: AudioRecord) {
        captureThread = Thread({
            val frame = ByteArray(FRAME_BYTES)

            try {
                while (running.get()) {
                    var filled = 0
                    while (filled < frame.size && running.get()) {
                        val count = input.read(
                            frame, filled, frame.size - filled,
                            AudioRecord.READ_BLOCKING)
                        if (count > 0) filled += count
                        else if (count < 0) {
                            Log.w(TAG, "AudioRecord.read error=$count"); break
                        }
                    }
                    if (filled != frame.size) continue

                    var processed = frame.copyOf()
                    val swAec = softwareAec
                    if (swAec != null && softwareAecActive) {
                        try {
                            processed = swAec.process(processed)
                        } catch (t: Throwable) {
                            Log.e(TAG, "SW AEC failed", t)
                        }
                    }

                    val ngEnabled = noiseGateEnabled.get()
                    if (ngEnabled) {
                        processed = applyNoiseGate(
                            processed, noiseGateThreshold.get())
                    }

                    val gain = micGain.get()
                    if (gain != 1.0f) {
                        processed = applyGain(processed, gain)
                    }

                    val level = computeRms(processed)
                    val speaking = level >= micThreshold.get()
                    try { onMicLevel(level, speaking) } catch (_: Throwable) {}

                    // Ignore frames below the user-adjustable microphone threshold.
                    if (!speaking) continue
                    if (muted.get()) continue

                    if (halfDuplexActive) {
                        val tail = halfDuplexTailMs.get()
                        val since = System.currentTimeMillis() - lastPlaybackMs
                        if (since < tail) continue
                    }

                    onCapturedFrame(processed)
                }
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "Capture loop failed", t)
            }
        }, "Zephyr-Microphone").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun applyNoiseGate(pcm: ByteArray, threshold: Float): ByteArray {
        val n = pcm.size / 2
        var sum = 0.0
        for (i in 0 until n) {
            val idx = i * 2
            val s = ((pcm[idx].toInt() and 0xff) or
                    (pcm[idx + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s.toDouble()
        }
        val rms = sqrt(sum / n) / 32768.0
        val target = if (rms > threshold) 1.0f else 0.0f
        val rate = if (target > ngGain) 0.55f else 0.05f
        ngGain += (target - ngGain) * rate
        if (ngGain >= 0.98f) return pcm

        val out = ByteArray(pcm.size)
        for (i in 0 until n) {
            val idx = i * 2
            val s = ((pcm[idx].toInt() and 0xff) or
                    (pcm[idx + 1].toInt() shl 8)).toShort()
            val scaled = (s * ngGain).toInt().coerceIn(-32768, 32767)
            out[idx] = scaled.toByte()
            out[idx + 1] = (scaled shr 8).toByte()
        }
        return out
    }

    private fun applyGain(pcm: ByteArray, gain: Float): ByteArray {
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xff) or
                    (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            val scaled = (s * gain)
                .toInt().coerceIn(-32768, 32767)
            out[i] = scaled.toByte()
            out[i + 1] = (scaled shr 8).toByte()
            i += 2
        }
        return out
    }

    private fun computeRms(pcm: ByteArray): Float {
        var sum = 0.0; var count = 0; var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xff) or
                    (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s.toDouble(); count++; i += 2
        }
        if (count == 0) return 0f
        return (sqrt(sum / count) / 32768.0).toFloat().coerceIn(0f, 1f)
    }

    private fun startPlaybackLoop(output: AudioTrack) {
        playbackThread = Thread({
            while (running.get()) {
                try {
                    val packet = playbackQueue.take()
                    if (!packet.testTone && deafened.get()) continue
                    lastPlaybackMs = System.currentTimeMillis()
                    val swAec = softwareAec
                    if (swAec != null && softwareAecActive && !packet.testTone) {
                        try { swAec.feedReference(packet.pcm) } catch (_: Throwable) {}
                    }

                    val frameDurationSec = packet.pcm.size / 2.0 / SAMPLE_RATE
                    val nowSec = output.playbackHeadPosition / SAMPLE_RATE.toDouble()
                    if (nextPlayTimeSec == 0.0) {
                        nextPlayTimeSec = nowSec + JITTER_BUFFER_SEC
                    } else if (nextPlayTimeSec < nowSec - JITTER_LAG_THRESHOLD_SEC) {
                        nextPlayTimeSec = nowSec + JITTER_RESET_SEC
                    }

                    val targetSec = maxOf(nextPlayTimeSec, nowSec)
                    val waitMs = ((targetSec - nowSec) * 1000).toLong()
                    if (waitMs in 1..200) {
                        try { Thread.sleep(waitMs) }
                        catch (_: InterruptedException) { break }
                    }

                    var offset = 0
                    while (offset < packet.pcm.size && running.get()) {
                        val written = output.write(
                            packet.pcm, offset,
                            packet.pcm.size - offset,
                            AudioTrack.WRITE_BLOCKING)
                        if (written > 0) offset += written else break
                    }

                    nextPlayTimeSec = targetSec + frameDurationSec
                    lastPlaybackMs = System.currentTimeMillis()
                } catch (_: InterruptedException) { break }
                catch (t: Throwable) {
                    if (running.get()) Log.e(TAG, "Playback loop failed", t)
                }
            }
        }, "Zephyr-Speaker").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueuePlayback(pcm: ByteArray, gain: Double = 1.0) {
        if (!running.get() || deafened.get()) return
        if (pcm.isEmpty() || pcm.size % 2 != 0) return
        val safeGain = gain.coerceIn(0.0, 1.5)
        val adjusted = if (safeGain == 1.0) pcm else pcm.copyOf().also { bytes ->
            var i = 0
            while (i + 1 < bytes.size) {
                val s = ((bytes[i].toInt() and 0xff) or
                        (bytes[i + 1].toInt() shl 8)).toShort().toInt()
                val scaled = (s * safeGain)
                    .roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                bytes[i] = scaled.toByte()
                bytes[i + 1] = (scaled shr 8).toByte()
                i += 2
            }
        }
        if (!playbackQueue.offer(PlaybackPacket(adjusted))) {
            playbackQueue.poll()
            playbackQueue.offer(PlaybackPacket(adjusted))
        }
    }

    fun testSpeaker() {
        if (!running.get()) {
            onStatus("Hubungkan voice terlebih dahulu untuk test speaker"); return
        }
        val durationMs = 800
        val sampleCount = SAMPLE_RATE * durationMs / 1000
        val pcm = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val wave = sin(2.0 * PI * 440.0 * i / SAMPLE_RATE)
            val s = (wave * Short.MAX_VALUE * 0.12)
                .roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i * 2] = s.toByte()
            pcm[i * 2 + 1] = (s shr 8).toByte()
        }
        if (!playbackQueue.offer(PlaybackPacket(pcm, testTone = true))) {
            playbackQueue.poll(); playbackQueue.offer(PlaybackPacket(pcm, testTone = true))
        }
        onStatus("Playing speaker test tone…")
    }

    fun setMuted(value: Boolean) { muted.set(value) }
    fun setDeafened(value: Boolean) {
        deafened.set(value)
        if (value) playbackQueue.clear()
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { recorder?.stop() } catch (_: Throwable) {}
        try { track?.pause(); track?.flush(); track?.stop() } catch (_: Throwable) {}
        captureThread?.interrupt(); playbackThread?.interrupt()
        try { captureThread?.join(500) } catch (_: InterruptedException) {}
        try { playbackThread?.join(500) } catch (_: InterruptedException) {}
        try { recorder?.release() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        recorder = null; track = null
        captureThread = null; playbackThread = null
        disableHardwareEffects()
        softwareAec = null; softwareAecActive = false
        halfDuplexActive = false
        try { audioManager.mode = originalAudioMode } catch (_: Throwable) {}
        playbackQueue.clear()
        nextPlayTimeSec = 0.0; lastPlaybackMs = 0L; ngGain = 1.0f
    }
}