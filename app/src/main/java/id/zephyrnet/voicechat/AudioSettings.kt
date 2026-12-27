package id.zephyrnet.voicechat.audio

import android.content.Context

enum class AecMode {
    AUTO,
    HARDWARE,
    SOFTWARE,
    HALF_DUPLEX,
    OFF
}

data class AudioSettings(
    val micGain: Float = 1.0f,
    val micThreshold: Float = 0.025f,
    val noiseGateEnabled: Boolean = false,
    val noiseGateThreshold: Float = 0.015f,
    val agcEnabled: Boolean = false,
    val aecMode: AecMode = AecMode.OFF,
    val softwareAecDelayMs: Int = 100,
    val halfDuplexTailMs: Int = 150
)

object AudioSettingsStore {
    private const val PREFS = "zephyr_audio_settings"
    private const val KEY_MIC_GAIN = "mic_gain"
    private const val KEY_MIC_THRESHOLD = "mic_threshold"
    private const val KEY_NG_ENABLED = "ng_enabled"
    private const val KEY_NG_THRESHOLD = "ng_threshold"
    private const val KEY_AGC = "agc"
    private const val KEY_AEC_MODE = "aec_mode"
    private const val KEY_AEC_DELAY = "aec_delay"
    private const val KEY_HALF_DUPLEX_TAIL = "half_duplex_tail"

    fun load(context: Context): AudioSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AudioSettings(
            micGain = p.getFloat(KEY_MIC_GAIN, 1.0f),
            micThreshold = p.getFloat(KEY_MIC_THRESHOLD, 0.025f),
            noiseGateEnabled = p.getBoolean(KEY_NG_ENABLED, false),
            noiseGateThreshold = p.getFloat(KEY_NG_THRESHOLD, 0.015f),
            agcEnabled = p.getBoolean(KEY_AGC, false),
            aecMode = try {
                AecMode.valueOf(p.getString(KEY_AEC_MODE, "OFF") ?: "OFF")
            } catch (_: Throwable) { AecMode.OFF },
            softwareAecDelayMs = p.getInt(KEY_AEC_DELAY, 100),
            halfDuplexTailMs = p.getInt(KEY_HALF_DUPLEX_TAIL, 150)
        )
    }

    fun save(context: Context, settings: AudioSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_MIC_GAIN, settings.micGain)
            .putFloat(KEY_MIC_THRESHOLD, settings.micThreshold)
            .putBoolean(KEY_NG_ENABLED, settings.noiseGateEnabled)
            .putFloat(KEY_NG_THRESHOLD, settings.noiseGateThreshold)
            .putBoolean(KEY_AGC, settings.agcEnabled)
            .putString(KEY_AEC_MODE, settings.aecMode.name)
            .putInt(KEY_AEC_DELAY, settings.softwareAecDelayMs)
            .putInt(KEY_HALF_DUPLEX_TAIL, settings.halfDuplexTailMs)
            .apply()
    }
}