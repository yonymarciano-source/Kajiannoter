package com.kajian.note.utils

import kotlin.math.*

/**
 * AudioNoiseReducer — Pure Kotlin noise reduction tanpa native library.
 *
 * Menggunakan kombinasi:
 * 1. Spectral Subtraction — estimasi noise floor lalu kurangi dari sinyal
 * 2. Wiener Filter — smooth hasil supaya tidak ada musical noise
 *
 * Cocok untuk:
 * - Background noise stasioner (AC, kipas, hum)
 * - Reverb ringan-sedang di ruangan kajian
 * - Tidak butuh NDK/CMake, zero dependency
 *
 * Dipakai di:
 * - ContinuousGroqRecorder (mode Langsung Groq)
 * - AudioRecordManager (mode Rekam Dulu + Multi Speaker)
 */
object AudioNoiseReducer {

    private const val TAG = "AudioNoiseReducer"

    // FFT size — 512 samples @ 16kHz = 32ms frame
    private const val FFT_SIZE = 512
    private const val HOP_SIZE = FFT_SIZE / 2

    // Noise estimation
    private const val NOISE_FRAMES      = 10    // Estimasi noise dari 10 frame pertama
    private const val NOISE_ALPHA       = 0.95f // Smoothing factor untuk noise floor update
    private const val SUBTRACTION_ALPHA = 2.0f  // Seberapa agresif noise dikurangi
    private const val SPECTRAL_FLOOR    = 0.05f // Minimum gain (hindari silence total)
    private const val WIENER_BETA       = 0.98f // Temporal smoothing Wiener filter

    // State per instance
    private val noiseEstimate   = FloatArray(FFT_SIZE / 2 + 1)
    private val prevGain        = FloatArray(FFT_SIZE / 2 + 1) { 1f }
    private var frameCount      = 0
    private var noiseInitialized = false

    /**
     * Process array of ShortArray audio frames dengan noise reduction.
     * Input: raw PCM 16-bit mono @ 16kHz
     * Output: processed PCM (same size)
     */
    fun processShortArray(input: ShortArray, length: Int): ShortArray {
        if (length < FFT_SIZE) return input

        val output = input.copyOf()
        val floatBuf = FloatArray(length) { input[it] / 32768f }

        // Process frame by frame dengan overlap-add
        val processedFloat = processFrames(floatBuf)

        // Convert back to short
        for (i in 0 until minOf(length, processedFloat.size)) {
            output[i] = (processedFloat[i] * 32768f).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return output
    }

    /**
     * Process ByteArray (PCM little-endian 16-bit)
     */
    fun processByteArray(input: ByteArray): ByteArray {
        val shorts = ShortArray(input.size / 2)
        for (i in shorts.indices) {
            val lo = input[i * 2].toInt() and 0xFF
            val hi = input[i * 2 + 1].toInt()
            shorts[i] = ((hi shl 8) or lo).toShort()
        }
        val processed = processShortArray(shorts, shorts.size)
        val result = ByteArray(processed.size * 2)
        for (i in processed.indices) {
            result[i * 2]     = (processed[i].toInt() and 0xFF).toByte()
            result[i * 2 + 1] = (processed[i].toInt() shr 8).toByte()
        }
        return result
    }

    /**
     * Reset state — panggil saat mulai recording baru
     */
    fun reset() {
        noiseEstimate.fill(0f)
        prevGain.fill(1f)
        frameCount = 0
        noiseInitialized = false
    }

    // ─── Internal Processing ──────────────────────────────────────────────────

    private fun processFrames(signal: FloatArray): FloatArray {
        val output = FloatArray(signal.size)
        val window = hannWindow(FFT_SIZE)
        var pos = 0

        while (pos + FFT_SIZE <= signal.size) {
            // Extract + window frame
            val frame = FloatArray(FFT_SIZE) { signal[pos + it] * window[it] }

            // FFT
            val real = frame.copyOf()
            val imag = FloatArray(FFT_SIZE)
            fftInPlace(real, imag, false)

            // Magnitude spectrum (hanya positive frequencies)
            val halfSize = FFT_SIZE / 2 + 1
            val mag = FloatArray(halfSize) { sqrt(real[it].pow(2) + imag[it].pow(2)) }

            // Update atau gunakan noise estimate
            if (!noiseInitialized || frameCount < NOISE_FRAMES) {
                updateNoiseEstimate(mag)
                frameCount++
                if (frameCount >= NOISE_FRAMES) noiseInitialized = true
            } else {
                // Update noise estimate adaptif (untuk noise yang berubah lambat)
                updateNoiseEstimateAdaptive(mag)
            }

            // Spectral subtraction gain
            val gain = FloatArray(halfSize) { k ->
                val snr = if (noiseEstimate[k] > 0f)
                    (mag[k].pow(2) - SUBTRACTION_ALPHA * noiseEstimate[k].pow(2)) /
                    mag[k].pow(2).coerceAtLeast(1e-10f)
                else 1f

                // Wiener filter temporal smoothing
                val wienerGain = sqrt(snr.coerceAtLeast(SPECTRAL_FLOOR.pow(2)))
                val smoothed   = WIENER_BETA * prevGain[k] + (1 - WIENER_BETA) * wienerGain
                prevGain[k] = smoothed
                smoothed.coerceIn(SPECTRAL_FLOOR, 1f)
            }

            // Apply gain ke spectrum
            for (k in 0 until halfSize) {
                real[k] *= gain[k]
                imag[k] *= gain[k]
            }

            // Mirror spectrum untuk IFFT (real signal)
            for (k in 1 until FFT_SIZE / 2) {
                real[FFT_SIZE - k] = real[k]
                imag[FFT_SIZE - k] = -imag[k]
            }

            // IFFT
            fftInPlace(real, imag, true)

            // Overlap-add ke output
            for (i in 0 until FFT_SIZE) {
                val outIdx = pos + i
                if (outIdx < output.size) {
                    output[outIdx] += real[i] * window[i] / (FFT_SIZE.toFloat() / HOP_SIZE / 2)
                }
            }

            pos += HOP_SIZE
        }

        return output
    }

    private fun updateNoiseEstimate(mag: FloatArray) {
        if (frameCount == 0) {
            mag.copyInto(noiseEstimate)
        } else {
            for (k in mag.indices) {
                noiseEstimate[k] = (noiseEstimate[k] * frameCount + mag[k]) / (frameCount + 1)
            }
        }
    }

    private fun updateNoiseEstimateAdaptive(mag: FloatArray) {
        // Update hanya kalau magnitude rendah (kemungkinan silence/noise only)
        val avgMag = mag.average().toFloat()
        val avgNoise = noiseEstimate.average().toFloat()
        if (avgMag < avgNoise * 1.5f) {
            for (k in mag.indices) {
                noiseEstimate[k] = NOISE_ALPHA * noiseEstimate[k] + (1 - NOISE_ALPHA) * mag[k]
            }
        }
    }

    // ─── FFT (Cooley-Tukey iterative) ────────────────────────────────────────

    private fun fftInPlace(real: FloatArray, imag: FloatArray, inverse: Boolean) {
        val n = real.size
        val log2n = log2(n.toDouble()).toInt()

        // Bit reversal
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var tmp = real[i]; real[i] = real[j]; real[j] = tmp
                tmp = imag[i]; imag[i] = imag[j]; imag[j] = tmp
            }
        }

        // FFT stages
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inverse) -1 else 1)
            val wRe = cos(ang).toFloat()
            val wIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var curRe = 1f; var curIm = 0f
                for (k in 0 until len / 2) {
                    val uRe = real[i + k]; val uIm = imag[i + k]
                    val vRe = real[i + k + len/2] * curRe - imag[i + k + len/2] * curIm
                    val vIm = real[i + k + len/2] * curIm + imag[i + k + len/2] * curRe
                    real[i + k] = uRe + vRe; imag[i + k] = uIm + vIm
                    real[i + k + len/2] = uRe - vRe; imag[i + k + len/2] = uIm - vIm
                    val newRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe; curRe = newRe
                }
                i += len
            }
            len *= 2
        }

        if (inverse) {
            for (i in real.indices) { real[i] /= n; imag[i] /= n }
        }
    }

    private fun hannWindow(size: Int) = FloatArray(size) {
        (0.5 * (1 - cos(2 * PI * it / (size - 1)))).toFloat()
    }
}
