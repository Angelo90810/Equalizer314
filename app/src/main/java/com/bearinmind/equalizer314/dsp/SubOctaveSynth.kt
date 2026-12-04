package com.bearinmind.equalizer314.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * GERAR: sub-octave synthesis for the captured mix (the reference app's "generates sub-bass an octave below").
 * Mono L+R → band-pass around the note (SWEEP, or AUTO's tracked note; WIDE sets the band's Q) → a flip-flop that
 * changes polarity on every other zero crossing of that band (US 4,698,842's demodulator) gives a square wave at
 * half the note's frequency → scaled by the band's envelope → low-passed to its fundamental (the sub-octave) →
 * 18 Hz subsonic → LEVEL → soft ceiling. Returns only the new sub-bass: the music itself keeps playing untouched,
 * and this is played on top of it.
 */
class SubOctaveSynth(private val fs: Int) {

    companion object {
        /** Sub amplitude per unit of band envelope at LEVEL 100 %. */
        const val MAX_GAIN = 2.5
        /** Peak ceiling of the generated sub (the session-0 limiter still sits after the mix). */
        const val CEILING = 0.6
        /** Band envelope under which nothing is generated (≈ −54 dBFS). */
        const val GATE = 0.002
    }

    private class Biquad {
        var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
        fun reset() { z1 = 0.0; z2 = 0.0 }
        private fun set(nb0: Double, nb1: Double, nb2: Double, na0: Double, na1: Double, na2: Double) {
            b0 = nb0 / na0; b1 = nb1 / na0; b2 = nb2 / na0; a1 = na1 / na0; a2 = na2 / na0
        }
        fun bandPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set(al, 0.0, -al, 1 + al, -2 * c, 1 - al)
        }
        fun lowPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al)
        }
        fun highPass(fs: Int, f: Double, q: Double) {
            val w = 2 * PI * f / fs; val c = cos(w); val al = sin(w) / (2 * q)
            set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al)
        }
    }

    private val bp1 = Biquad()
    private val bp2 = Biquad()
    private val lp1 = Biquad()
    private val lp2 = Biquad()
    private val hp1 = Biquad().apply { highPass(fs, Epicenter.SUBSONIC_HZ.toDouble(), 0.5412) }
    private val hp2 = Biquad().apply { highPass(fs, Epicenter.SUBSONIC_HZ.toDouble(), 1.3066) }

    private var tunedNote = -1f
    private var tunedQ = -1.0
    private var env = 0.0
    private var armed = false
    private var polarity = 1.0
    private var gain = 0.0

    private fun coef(ms: Double) = exp(-1.0 / (fs * ms / 1000.0))
    private val envAtt = coef(5.0)
    private val envRel = coef(80.0)
    private val gainStep = coef(30.0)

    /** Peak of the last block's generated sub, for the UI. */
    @Volatile var lastPeak = 0f
        private set

    fun reset() {
        listOf(bp1, bp2, lp1, lp2, hp1, hp2).forEach { it.reset() }
        env = 0.0; armed = false; polarity = 1.0; gain = 0.0; lastPeak = 0f
    }

    private fun tune(note: Float, q: Double) {
        if (note == tunedNote && q == tunedQ) return
        bp1.bandPass(fs, note.toDouble(), q)
        bp2.bandPass(fs, note.toDouble(), q)
        // Keep the sub-octave (note/2), drop the square wave's 3rd harmonic (1.5 × note).
        val lpHz = (note * 0.75).toDouble().coerceIn(30.0, 90.0)
        lp1.lowPass(fs, lpHz, 0.707)
        lp2.lowPass(fs, lpHz, 0.707)
        tunedNote = note; tunedQ = q
    }

    /** Reads interleaved stereo [input] ([frames] frames) and writes the generated sub, interleaved stereo, to [out]. */
    fun process(input: FloatArray, out: FloatArray, frames: Int, s: Epicenter.Settings, note: Float) {
        tune(note.coerceIn(Epicenter.SWEEP_MIN, Epicenter.SWEEP_MAX), Epicenter.bellQ(s))
        val target = MAX_GAIN * (s.levelPct.coerceIn(0f, 100f) / 100.0)
        var peak = 0.0
        for (i in 0 until frames) {
            val mid = 0.5 * (input[2 * i] + input[2 * i + 1])
            val band = bp2.process(bp1.process(mid))
            val a = abs(band)
            env = if (a > env) envAtt * env + (1 - envAtt) * a else envRel * env + (1 - envRel) * a
            // Flip-flop with hysteresis: one polarity change per full cycle of the note → half its frequency.
            val th = 0.2 * env
            if (band < -th) armed = true
            else if (armed && band > th) { polarity = -polarity; armed = false }
            val open = if (env > GATE) 1.0 else 0.0
            gain = gainStep * gain + (1 - gainStep) * target * open
            var sub = lp2.process(lp1.process(polarity * env)) * gain
            sub = hp2.process(hp1.process(sub))
            // Soft ceiling.
            sub = CEILING * tanh(sub / CEILING)
            val v = sub.toFloat()
            out[2 * i] = v
            out[2 * i + 1] = v
            if (abs(sub) > peak) peak = abs(sub)
        }
        lastPeak = peak.toFloat()
    }
}
