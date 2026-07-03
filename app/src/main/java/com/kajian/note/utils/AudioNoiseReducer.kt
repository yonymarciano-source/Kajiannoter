package com.kajian.note.utils

import kotlin.math.*

/**
 * AudioNoiseReducer — Pure Kotlin spectral noise reduction.
 * Tanpa native library, tanpa NDK, zero dependency.
 *
 * Algoritma: Spectral Subtraction + Wiener temporal smoothing
 * Target: background noise (AC, kipas, hum, reverb ringan)
 */
object AudioNoiseReducer {

    private const val FRAME_SIZE     = 512
    private const val HOP_SIZE       = 256
    private const val NOISE_FRAMES   = 15    // lebih banyak frame untuk estimasi noise yang akurat
    private const val SUBTRACT_ALPHA = 1.0f  // diturunkan — tidak terlalu agresif
    private const val FLOOR_GAIN     = 0.3f  // dinaikkan — suara jauh tidak hilang
    private const val SMOOTH_ALPHA   = 0.70f // lebih responsif

    private val noiseEst   = FloatArray(FRAME_SIZE / 2 + 1)
    private val prevGain   = FloatArray(FRAME_SIZE / 2 + 1) { 1f }
    private val hannWin    = FloatArray(FRAME_SIZE) { k ->
        (0.5 * (1.0 - cos(2.0 * PI * k / (FRAME_SIZE - 1)))).toFloat()
    }

    @Volatile private var frameIdx  = 0
    @Volatile private var noiseReady = false

    fun reset() {
        noiseEst.fill(0f)
        prevGain.fill(1f)
        frameIdx  = 0
        noiseReady = false
    }

    /** Process ShortArray PCM — returns cleaned ShortArray same size */
    fun processShortArray(input: ShortArray, length: Int): ShortArray {
        if (length < FRAME_SIZE) return input
        val floats = FloatArray(length) { if (it < length) input[it] / 32768f else 0f }
        val out    = processSignal(floats)
        return ShortArray(length) { i ->
            if (i < out.size)
                (out[i] * 32768f).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            else input[i]
        }
    }

    /** Process ByteArray PCM little-endian 16-bit */
    fun processByteArray(input: ByteArray): ByteArray {
        val n = input.size / 2
        val shorts = ShortArray(n) { i ->
            val lo = input[i * 2].toInt() and 0xFF
            val hi = input[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort()
        }
        val clean = processShortArray(shorts, n)
        return ByteArray(clean.size * 2) { i ->
            val s = clean[i / 2].toInt()
            if (i % 2 == 0) (s and 0xFF).toByte() else (s shr 8).toByte()
        }
    }

    // ── Core processing ──────────────────────────────────────────────

    private fun processSignal(signal: FloatArray): FloatArray {
        val output = FloatArray(signal.size)
        val scale  = FloatArray(signal.size)
        var pos = 0

        while (pos + FRAME_SIZE <= signal.size) {
            val frame = FloatArray(FRAME_SIZE) { signal[pos + it] * hannWin[it] }

            val re = FloatArray(FRAME_SIZE)
            val im = FloatArray(FRAME_SIZE)
            frame.copyInto(re)
            fft(re, im, false)

            val half = FRAME_SIZE / 2 + 1
            val mag  = FloatArray(half) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }

            // Noise estimation
            if (!noiseReady) {
                if (frameIdx == 0) mag.copyInto(noiseEst)
                else for (k in 0 until half) noiseEst[k] = (noiseEst[k] * frameIdx + mag[k]) / (frameIdx + 1)
                frameIdx++
                if (frameIdx >= NOISE_FRAMES) noiseReady = true
            } else {
                val avgMag = mag.average().toFloat()
                val avgNoise = noiseEst.average().toFloat()
                if (avgMag < avgNoise * 1.6f) {
                    for (k in 0 until half)
                        noiseEst[k] = 0.95f * noiseEst[k] + 0.05f * mag[k]
                }
            }

            // Compute gain per bin
            val gain = FloatArray(half) { k ->
                val n2  = noiseEst[k] * noiseEst[k]
                val m2  = (mag[k] * mag[k]).coerceAtLeast(1e-10f)
                val snr = ((m2 - SUBTRACT_ALPHA * n2) / m2).coerceAtLeast(FLOOR_GAIN * FLOOR_GAIN)
                val g   = sqrt(snr)
                val sg  = SMOOTH_ALPHA * prevGain[k] + (1f - SMOOTH_ALPHA) * g
                prevGain[k] = sg
                sg.coerceIn(FLOOR_GAIN, 1f)
            }

            // Apply gain
            for (k in 0 until half) { re[k] *= gain[k]; im[k] *= gain[k] }
            for (k in 1 until FRAME_SIZE / 2) {
                re[FRAME_SIZE - k] =  re[k]
                im[FRAME_SIZE - k] = -im[k]
            }

            fft(re, im, true)

            // Overlap-add
            val norm = FRAME_SIZE.toFloat() / HOP_SIZE / 2f
            for (i in 0 until FRAME_SIZE) {
                val idx = pos + i
                if (idx < output.size) {
                    output[idx] += re[i] * hannWin[i] / norm
                    scale[idx]  += hannWin[i] * hannWin[i]
                }
            }
            pos += HOP_SIZE
        }

        // Normalize by overlap
        for (i in output.indices) if (scale[i] > 1e-6f) output[i] /= scale[i]
        return output
    }

    // ── Iterative Cooley-Tukey FFT ───────────────────────────────────

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        // FFT stages
        var len = 2
        while (len <= n) {
            val half = len / 2
            val ang  = (if (inverse) -1.0 else 1.0) * 2.0 * PI / len
            val wRe  = cos(ang).toFloat()
            val wIm  = sin(ang).toFloat()
            var start = 0
            while (start < n) {
                var curRe = 1f; var curIm = 0f
                for (k in 0 until half) {
                    val uRe = re[start + k]
                    val uIm = im[start + k]
                    val vRe = re[start + k + half] * curRe - im[start + k + half] * curIm
                    val vIm = re[start + k + half] * curIm + im[start + k + half] * curRe
                    re[start + k]        = uRe + vRe
                    im[start + k]        = uIm + vIm
                    re[start + k + half] = uRe - vRe
                    im[start + k + half] = uIm - vIm
                    val nRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nRe
                }
                start += len
            }
            len = len shl 1
        }
        if (inverse) { val inv = 1f / n; for (i in re.indices) { re[i] *= inv; im[i] *= inv } }
    }
}
