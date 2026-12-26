package id.zephyrnet.voicechat.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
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
    private val onMicLevel: (Float) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_BYTES = 1_920
        private const val TAG = "ZephyrAudio"
    }

    private data class PlaybackPacket(
        val pcm: ByteArray,
        val testTone: Boolean = false
    )

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val deafened = AtomicBoolean(false)

    private val playbackQueue =
        ArrayBlockingQueue<PlaybackPacket>(24)

    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null

    @Volatile private var selectedInputId: Int? = null
    @Volatile private var selectedOutputId: Int? = null

    fun getInputDevices(): List<AudioDeviceOption> {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.isSource }
                .map {
                    AudioDeviceOption(
                        id = it.id,
                        label = deviceLabel(it, true),
                        type = it.type
                    )
                }
        } catch (t: SecurityException) {
            Log.w(TAG, "Cannot enumerate input devices", t)
            emptyList()
        }
    }

    fun getOutputDevices(): List<AudioDeviceOption> {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.isSink }
                .map {
                    AudioDeviceOption(
                        id = it.id,
                        label = deviceLabel(it, false),
                        type = it.type
                    )
                }
        } catch (t: SecurityException) {
            Log.w(TAG, "Cannot enumerate output devices", t)
            emptyList()
        }
    }

    private fun deviceLabel(
        device: AudioDeviceInfo,
        input: Boolean
    ): String {
        val name = when (device.type) {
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
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio device"
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB accessory"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI audio"
            AudioDeviceInfo.TYPE_LINE_ANALOG -> "Analog line"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Digital line"
            AudioDeviceInfo.TYPE_DOCK -> "Dock audio"
            else -> device.productName?.toString()
                ?.takeIf { it.isNotBlank() }
                ?: if (input) "Microphone" else "Audio output"
        }

        val product = device.productName?.toString()
            ?.takeIf { it.isNotBlank() && it != name }

        return if (product != null) "$name · $product" else name
    }

    fun getSelectedInputId(): Int? = selectedInputId

    fun getSelectedOutputId(): Int? = selectedOutputId

    fun selectInputDevice(id: Int?): Boolean {
        val device = getInputDevices().firstOrNull { it.id == id }
        if (id != null && device == null) {
            onStatus("Microphone tidak tersedia")
            return false
        }

        val nativeDevice = if (id == null) null else
            findDevice(id, AudioManager.GET_DEVICES_INPUTS)

        if (id != null && nativeDevice == null) {
            onStatus("Microphone tidak ditemukan")
            return false
        }

        val success = try {
            if (nativeDevice == null) {
                recorder?.setPreferredDevice(null) ?: true
            } else {
                recorder?.setPreferredDevice(nativeDevice) ?: true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Input routing failed", t)
            false
        }

        if (success) {
            selectedInputId = id
            onStatus("Input: ${device?.label ?: "Default microphone"}")
        } else {
            onStatus("Gagal memilih microphone")
        }

        return success
    }

    fun selectOutputDevice(id: Int?): Boolean {
        val device = getOutputDevices().firstOrNull { it.id == id }
        if (id != null && device == null) {
            onStatus("Speaker tidak tersedia")
            return false
        }

        val nativeDevice = if (id == null) null else
            findDevice(id, AudioManager.GET_DEVICES_OUTPUTS)

        if (id != null && nativeDevice == null) {
            onStatus("Speaker tidak ditemukan")
            return false
        }

        val success = try {
            if (nativeDevice == null) {
                track?.setPreferredDevice(null) ?: true
            } else {
                track?.setPreferredDevice(nativeDevice) ?: true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Output routing failed", t)
            false
        }

        if (success) {
            selectedOutputId = id
            onStatus("Output: ${device?.label ?: "Default speaker"}")
        } else {
            onStatus("Gagal memilih speaker")
        }

        return success
    }

    private fun findDevice(
        id: Int,
        flag: Int
    ): AudioDeviceInfo? {
        return try {
            audioManager.getDevices(flag).firstOrNull { it.id == id }
        } catch (_: SecurityException) {
            null
        }
    }

    fun start(): Boolean {
        if (running.get()) return true

        val minIn = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        val minOut = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        if (minIn <= 0 || minOut <= 0) {
            onStatus("Audio device does not support 48 kHz PCM")
            return false
        }

        var input: AudioRecord? = null
        var output: AudioTrack? = null

        return try {
            input = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn * 4, FRAME_BYTES * 4)
            )

            if (input.state != AudioRecord.STATE_INITIALIZED) {
                input.release()
                onStatus("Microphone initialization failed")
                return false
            }

            output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(
                    maxOf(minOut * 3, FRAME_BYTES * 6)
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (output.state != AudioTrack.STATE_INITIALIZED) {
                input.release()
                output.release()
                onStatus("Speaker/headset output initialization failed")
                return false
            }

            recorder = input
            track = output

            selectedInputId?.let { selectInputDevice(it) }
            selectedOutputId?.let { selectOutputDevice(it) }

            playbackQueue.clear()
            running.set(true)

            input.startRecording()
            output.play()

            startCaptureLoop(input)
            startPlaybackLoop(output)

            onStatus("Audio engine active · 48 kHz PCM")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Audio start failed", t)

            running.set(false)

            try { input?.release() } catch (_: Throwable) {}
            try { output?.release() } catch (_: Throwable) {}

            recorder = null
            track = null

            onStatus("Audio start failed: ${t.message ?: "device error"}")
            false
        }
    }

    private fun startCaptureLoop(input: AudioRecord) {
        captureThread = Thread({
            val frame = ByteArray(FRAME_BYTES)

            try {
                while (running.get()) {
                    var filled = 0

                    while (filled < frame.size && running.get()) {
                        val count = input.read(
                            frame,
                            filled,
                            frame.size - filled,
                            AudioRecord.READ_BLOCKING
                        )

                        if (count > 0) {
                            filled += count
                        } else if (count < 0) {
                            Log.w(TAG, "AudioRecord.read error=$count")
                            break
                        }
                    }

                    if (filled == frame.size) {
                        val level = computeRms(frame)
                        try { onMicLevel(level) } catch (_: Throwable) {}

                        if (!muted.get()) {
                            onCapturedFrame(frame.copyOf())
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "Capture loop failed", t)
                }
            }
        }, "Zephyr-Microphone").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun computeRms(pcm: ByteArray): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = (
                (pcm[i].toInt() and 0xff) or
                    (pcm[i + 1].toInt() shl 8)
                ).toShort().toInt()

            sum += sample.toDouble() * sample.toDouble()
            count++
            i += 2
        }

        if (count == 0) return 0f

        val rms = sqrt(sum / count)
        return (rms / 32768.0).toFloat().coerceIn(0f, 1f)
    }

    private fun startPlaybackLoop(output: AudioTrack) {
        playbackThread = Thread({
            while (running.get()) {
                try {
                    val packet = playbackQueue.take()

                    if (!packet.testTone && deafened.get()) {
                        continue
                    }

                    var offset = 0

                    while (offset < packet.pcm.size && running.get()) {
                        val written = output.write(
                            packet.pcm,
                            offset,
                            packet.pcm.size - offset,
                            AudioTrack.WRITE_BLOCKING
                        )

                        if (written > 0) {
                            offset += written
                        } else {
                            break
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.e(TAG, "Playback loop failed", t)
                    }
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

        val adjusted = if (safeGain == 1.0) {
            pcm
        } else {
            pcm.copyOf().also { bytes ->
                var i = 0

                while (i + 1 < bytes.size) {
                    val sample = (
                        (bytes[i].toInt() and 0xff) or
                            (bytes[i + 1].toInt() shl 8)
                        ).toShort().toInt()

                    val scaled = (sample * safeGain)
                        .roundToInt()
                        .coerceIn(
                            Short.MIN_VALUE.toInt(),
                            Short.MAX_VALUE.toInt()
                        )

                    bytes[i] = scaled.toByte()
                    bytes[i + 1] = (scaled shr 8).toByte()
                    i += 2
                }
            }
        }

        offerPlayback(PlaybackPacket(adjusted))
    }

    private fun offerPlayback(packet: PlaybackPacket) {
        if (!playbackQueue.offer(packet)) {
            playbackQueue.poll()
            playbackQueue.offer(packet)
        }
    }

    fun testSpeaker() {
        if (!running.get()) {
            onStatus("Hubungkan voice terlebih dahulu untuk test speaker")
            return
        }

        val durationMs = 800
        val sampleCount = SAMPLE_RATE * durationMs / 1000
        val pcm = ByteArray(sampleCount * 2)

        val frequency = 440.0
        val amplitude = 0.12

        for (i in 0 until sampleCount) {
            val wave = sin(
                2.0 * PI * frequency * i / SAMPLE_RATE
            )

            val sample = (wave * Short.MAX_VALUE * amplitude)
                .roundToInt()
                .toInt()
                .coerceIn(
                    Short.MIN_VALUE.toInt(),
                    Short.MAX_VALUE.toInt()
                )

            pcm[i * 2] = sample.toByte()
            pcm[i * 2 + 1] = (sample shr 8).toByte()
        }

        offerPlayback(PlaybackPacket(pcm, testTone = true))
        onStatus("Playing speaker test tone…")
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
    }

    fun setDeafened(value: Boolean) {
        deafened.set(value)

        if (value) {
            playbackQueue.clear()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return

        try { recorder?.stop() } catch (_: Throwable) {}
        try {
            track?.pause()
            track?.flush()
            track?.stop()
        } catch (_: Throwable) {}

        captureThread?.interrupt()
        playbackThread?.interrupt()

        try { captureThread?.join(500) } catch (_: InterruptedException) {}
        try { playbackThread?.join(500) } catch (_: InterruptedException) {}

        try { recorder?.release() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}

        recorder = null
        track = null
        captureThread = null
        playbackThread = null

        playbackQueue.clear()
    }
}