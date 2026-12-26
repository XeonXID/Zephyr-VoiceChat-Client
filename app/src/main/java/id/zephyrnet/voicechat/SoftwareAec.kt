package id.zephyrnet.voicechat.audio

import kotlin.math.sqrt

class SoftwareAec(
    private val sampleRate: Int = 48000,
    private val filterLength: Int = 512,
    delayMs: Int = 100
) {
    private val weights = FloatArray(filterLength)

    private val historySize = sampleRate * 4
    private val refHistory = FloatArray(historySize)
    private var totalWritten = 0L

    @Volatile
    var delaySamples: Int = delayMs * sampleRate / 1000
        set(value) {
            field = value.coerceIn(sampleRate / 20, sampleRate / 2)
        }

    private val mu = 0.25f
    private val eps = 1e-6f

    private var doubleTalkFrames = 0

    @Volatile var lastMicRms = 0f
    @Volatile var lastRefRms = 0f
    @Volatile var isDoubleTalk = false

    @Synchronized
    fun feedReference(samples: ByteArray) {
        val n = samples.size / 2
        for (i in 0 until n) {
            val idx = i * 2
            val s = ((samples[idx].toInt() and 0xff) or
                    (samples[idx + 1].toInt() shl 8)).toShort() / 32768f
            refHistory[(totalWritten % historySize).toInt()] = s
            totalWritten++
        }
    }

    private fun getRefAgo(age: Long): Float {
        if (age < 0 || age >= totalWritten || age >= historySize) return 0f
        var idx = ((totalWritten - age - 1) % historySize).toInt()
        if (idx < 0) idx += historySize
        return refHistory[idx]
    }

    fun reset() {
        weights.fill(0f)
        doubleTalkFrames = 0
    }

    fun process(micPcm: ByteArray): ByteArray {
        val n = micPcm.size / 2
        val out = ByteArray(micPcm.size)
        val need = n + filterLength
        val refs = FloatArray(need)
        val delay = delaySamples.toLong()

        for (j in 0 until need) {
            refs[j] = getRefAgo(delay + j + 1)
        }

        var micSum = 0.0
        var refSum = 0.0
        for (i in 0 until n) {
            val m = readFloat(micPcm, i)
            micSum += m * m
        }
        for (j in 0 until need) refSum += refs[j] * refs[j]

        val micRms = sqrt(micSum / n).toFloat()
        val refRms = sqrt(refSum / need).toFloat()
        lastMicRms = micRms
        lastRefRms = refRms
        val doubleTalk = micRms > refRms * 2.0f && micRms > 0.02f
        isDoubleTalk = doubleTalk
        if (doubleTalk) doubleTalkFrames++ else doubleTalkFrames = 0
        var norm = eps
        for (k in 0 until filterLength) norm += refs[k] * refs[k]

        for (i in 0 until n) {
            val mic = readFloat(micPcm, i)
            var predicted = 0f
            val baseIdx = i
            for (k in 0 until filterLength) {
                predicted += weights[k] * refs[baseIdx + k]
            }

            val residual = (mic - predicted).coerceIn(-1f, 1f)
            writeFloat(out, i, residual)

            if (!doubleTalk && doubleTalkFrames == 0) {
                val step = mu / norm
                for (k in 0 until filterLength) {
                    weights[k] += step * residual * refs[baseIdx + k]
                }
            }

            if (i + filterLength < need) {
                val add = refs[i + filterLength]
                val sub = refs[i]
                norm += add * add - sub * sub
                if (norm < eps) norm = eps
            }
        }

        return out
    }

    private fun readFloat(pcm: ByteArray, i: Int): Float {
        val idx = i * 2
        return ((pcm[idx].toInt() and 0xff) or
                (pcm[idx + 1].toInt() shl 8)).toShort() / 32768f
    }

    private fun writeFloat(pcm: ByteArray, i: Int, v: Float) {
        val s = (v * 32767f).toInt().coerceIn(-32768, 32767)
        val idx = i * 2
        pcm[idx] = s.toByte()
        pcm[idx + 1] = (s shr 8).toByte()
    }
}