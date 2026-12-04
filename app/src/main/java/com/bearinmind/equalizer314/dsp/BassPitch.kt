package com.bearinmind.equalizer314.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Strongest bass note in a short window (the Visualizer's ~21 ms waveform): for each candidate frequency, a
 * least-squares fit of A·cos + B·sin + C; the candidate with the largest fitted amplitude wins. Unlike an FFT peak
 * this works with barely one period in the window, but below ~60 Hz a 21 ms window holds less than 1.3 periods and
 * single estimates scatter, so callers take the median of several.
 */
// The pitch search stays at 40-120 Hz: below ~40 Hz a 21 ms window can't separate candidates reliably
// (rumble would hijack AUTO). The 20 Hz generation range lives at the SWEEP slider (manual) instead.
class BassPitch(private val minHz: Int = 40, private val maxHz: Int = Epicenter.SWEEP_MAX.toInt()) {

    private var tableFs = 0
    private var tableN = 0
    private lateinit var cosT: Array<DoubleArray>
    private lateinit var sinT: Array<DoubleArray>
    // Per-candidate Gram terms (signal-independent), cached with the tables.
    private lateinit var gram: Array<DoubleArray>

    private fun tables(fs: Int, n: Int) {
        if (fs == tableFs && n == tableN) return
        val count = maxHz - minHz + 1
        cosT = Array(count) { k -> val w = 2 * PI * (minHz + k) / fs; DoubleArray(n) { cos(w * it) } }
        sinT = Array(count) { k -> val w = 2 * PI * (minHz + k) / fs; DoubleArray(n) { sin(w * it) } }
        gram = Array(count) { k ->
            val c = cosT[k]; val s = sinT[k]
            var cc = 0.0; var ss = 0.0; var cs = 0.0; var c1 = 0.0; var s1 = 0.0
            for (i in 0 until n) { cc += c[i] * c[i]; ss += s[i] * s[i]; cs += c[i] * s[i]; c1 += c[i]; s1 += s[i] }
            doubleArrayOf(cc, ss, cs, c1, s1)
        }
        tableFs = fs; tableN = n
    }

    /** A fitted note: frequency, amplitude and phase (x[n] ≈ amp·cos(2πf·n/fs − phase)). */
    data class NoteFit(val hz: Float, val amp: Float, val phaseRad: Float) {
        val silent: Boolean get() = amp <= 0f
    }

    /** Fits the strongest candidate, or a silent [NoteFit] for a quiet window. Candidates within
     *  ±8 % of [excludeHz] and its first three harmonics are skipped (our own generated sub is in the output the
     *  Visualizer reads, and its soft-clip harmonics land inside the search range). */
    fun estimate(x: FloatArray, fs: Int, excludeHz: Float = 0f): NoteFit {
        val n = x.size
        if (n < 64 || fs <= 0) return NoteFit(0f, 0f, 0f)
        tables(fs, n)
        var sum = 0.0
        for (v in x) sum += v
        var bestHz = 0; var bestAmp2 = 0.0; var bestPhase = 0.0
        val nD = n.toDouble()
        for (k in cosT.indices) {
            val f = minHz + k
            if (excludeHz > 0f) {
                val rel = f / excludeHz
                if (kotlin.math.abs(rel - 1f) <= 0.08f || kotlin.math.abs(rel - 2f) <= 0.08f || kotlin.math.abs(rel - 3f) <= 0.08f) continue
            }
            val c = cosT[k]; val s = sinT[k]
            var xc = 0.0; var xs = 0.0
            for (i in 0 until n) { val v = x[i].toDouble(); xc += v * c[i]; xs += v * s[i] }
            val g = gram[k]
            // Normal equations for [A, B, C]: [[cc, cs, c1], [cs, ss, s1], [c1, s1, n]] · p = [xc, xs, sum].
            val a11 = g[0]; val a12 = g[2]; val a13 = g[3]
            val a22 = g[1]; val a23 = g[4]; val a33 = nD
            val det = a11 * (a22 * a33 - a23 * a23) - a12 * (a12 * a33 - a23 * a13) + a13 * (a12 * a23 - a22 * a13)
            if (det == 0.0) continue
            val dA = xc * (a22 * a33 - a23 * a23) - a12 * (xs * a33 - a23 * sum) + a13 * (xs * a23 - a22 * sum)
            val dB = a11 * (xs * a33 - a23 * sum) - xc * (a12 * a33 - a23 * a13) + a13 * (a12 * sum - xs * a13)
            val pa = dA / det; val pb = dB / det
            val amp2 = pa * pa + pb * pb
            if (amp2 > bestAmp2) { bestAmp2 = amp2; bestHz = minHz + k; bestPhase = kotlin.math.atan2(pb, pa) }
        }
        return NoteFit(bestHz.toFloat(), kotlin.math.sqrt(bestAmp2).toFloat(), bestPhase.toFloat())
    }
}
