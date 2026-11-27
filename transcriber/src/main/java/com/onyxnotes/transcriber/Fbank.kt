package com.onyxnotes.transcriber

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * 80-band log-mel filterbank features of 16 kHz audio, computed the way Kaldi (and the speaker
 * model's training) does: 25 ms frames every 10 ms, DC removed, pre-emphasis 0.97, Povey window,
 * 512-point FFT, mel bands from 20 Hz to 8 kHz, natural log of the power. No dither.
 */
object Fbank {
    const val BANDS = 80
    private const val FRAME = 400
    private const val SHIFT = 160
    private const val NFFT = 512
    private val window = DoubleArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME - 1))).pow(0.85) }
    private val cosT = DoubleArray(NFFT / 2) { cos(-2 * PI * it / NFFT) }
    private val sinT = DoubleArray(NFFT / 2) { sin(-2 * PI * it / NFFT) }
    private val bitrev = IntArray(NFFT).also { r ->
        val bits = Integer.numberOfTrailingZeros(NFFT)
        for (i in 0 until NFFT) r[i] = Integer.reverse(i) ushr (32 - bits)
    }

    /** For each band: the first FFT bin it covers and the weights from there. */
    private val bandStart = IntArray(BANDS)
    private val bandWeights = arrayOfNulls<DoubleArray>(BANDS)
    private const val FLOOR = 1.1920929e-07 // float epsilon, as Kaldi uses

    init {
        fun mel(f: Double) = 1127.0 * ln(1 + f / 700.0)
        val lo = mel(20.0); val hi = mel(8000.0)
        val d = (hi - lo) / (BANDS + 1)
        val binHz = 16000.0 / NFFT
        for (m in 0 until BANDS) {
            val l = lo + m * d; val c = l + d; val r = c + d
            val w = DoubleArray(NFFT / 2) { k ->
                val x = mel(binHz * k)
                if (x > l && x < r) (if (x <= c) (x - l) / (c - l) else (r - x) / (r - c)) else 0.0
            }
            val first = w.indexOfFirst { it > 0 }.coerceAtLeast(0)
            val last = w.indexOfLast { it > 0 }.coerceAtLeast(first)
            bandStart[m] = first
            bandWeights[m] = w.copyOfRange(first, last + 1)
        }
    }

    fun frames(samples: Int) = if (samples < FRAME) 0 else 1 + (samples - FRAME) / SHIFT

    /** Features of [x] (values in -1…1), one row of [BANDS] per 10 ms. */
    fun compute(x: FloatArray, len: Int = x.size): Array<FloatArray> {
        val n = frames(len)
        val re = DoubleArray(NFFT); val im = DoubleArray(NFFT)
        val power = DoubleArray(NFFT / 2 + 1)
        val frame = DoubleArray(FRAME)
        return Array(n) { f ->
            val off = f * SHIFT
            var mean = 0.0
            for (i in 0 until FRAME) { frame[i] = x[off + i].toDouble(); mean += frame[i] }
            mean /= FRAME
            for (i in 0 until FRAME) frame[i] -= mean
            for (i in FRAME - 1 downTo 1) frame[i] -= 0.97 * frame[i - 1]
            frame[0] -= 0.97 * frame[0]
            java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
            for (i in 0 until FRAME) re[bitrev[i]] = frame[i] * window[i]
            fft(re, im)
            for (k in 0..NFFT / 2) power[k] = re[k] * re[k] + im[k] * im[k]
            FloatArray(BANDS) { m ->
                val w = bandWeights[m]!!; val s = bandStart[m]
                var e = 0.0
                for (k in w.indices) e += w[k] * power[s + k]
                ln(max(e, FLOOR)).toFloat()
            }
        }
    }

    /** In-place radix-2 FFT; the input must already be in bit-reversed order. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        var size = 2
        while (size <= NFFT) {
            val half = size / 2; val step = NFFT / size
            var start = 0
            while (start < NFFT) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]; val wi = sinT[k * step]
                    val a = start + k; val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
                start += size
            }
            size *= 2
        }
    }

    /** Subtracts each band's average over time (what the speaker model expects). */
    fun subtractMean(feats: Array<FloatArray>) {
        if (feats.isEmpty()) return
        val mean = DoubleArray(BANDS)
        for (r in feats) for (b in 0 until BANDS) mean[b] += r[b].toDouble()
        for (b in 0 until BANDS) mean[b] /= feats.size
        for (r in feats) for (b in 0 until BANDS) r[b] = (r[b] - mean[b]).toFloat()
    }
}
