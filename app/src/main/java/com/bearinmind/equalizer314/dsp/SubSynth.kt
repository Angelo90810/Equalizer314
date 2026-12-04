package com.bearinmind.equalizer314.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Sine sub-bass oscillator driven by sparse note updates (the Visualizer delivers ~20 a second): frequency glides,
 * level attacks fast and releases slowly, and with no update for [HOLD_S] the note is released. Output is
 * interleaved stereo with a soft ceiling.
 */
class SubSynth(private val fs: Int) {

    companion object {
        const val CEILING = 0.85

        /** Real-sub mode's shape: dominant fundamental + 1/4 octave-up (SAFE BASS). */
        val SAFE_BASS_MIX = floatArrayOf(1f, 0.25f, 0.12f, 0f)

        // Tuned for intra-auricular phones, per generated frequency: below ~55 Hz the driver can't reproduce the
        // fundamental, so the harmonics carry the sensation (the ear rebuilds the low note from them); at 60-120 Hz
        // the fundamental plays and the harmonics only add punch.
        fun mix(hz: Double): FloatArray {
            val w = ((hz - 30.0) / 25.0).coerceIn(0.0, 1.0) // 0 = deep sub (26-55 Hz), 1 = note range (55+)
            return floatArrayOf(
                (0.45f + 0.55f * w.toFloat()),   // fundamental (heavier deep range - more felt bass)
                (1.00f - 0.55f * w.toFloat()),   // 2nd (the note itself)
                (0.60f - 0.30f * w.toFloat()),   // 3rd
                (0.30f - 0.15f * w.toFloat()),   // 4th
            )
        }
        const val HOLD_S = 0.15
        private const val GLIDE_MS = 60.0
        private const val ATTACK_MS = 8.0
        private const val RELEASE_MS = 140.0
    }

    @Volatile private var targetHz = 0.0
    @Volatile private var targetAmp = 0.0
    /** Phase of the music's note (rad); the sub follows it (halved), so it breathes with the song. */
    @Volatile private var targetPhase = 0.0
    @Volatile private var pendingPhaseErr = 0.0
    @Volatile private var seq = 0
    @Volatile private var lockedHz = 0.0

    /** Real-subwoofer mode: a dominant sine at the sub frequency with a SAFE BASS quarter of octave-up content,
     *  so small drivers (earbuds) still carry it - a bare 20-60 Hz sine cannot stand out on them, and the
     *  reference's own measured sub has ~20-25 % of 2nd harmonic for exactly that reason. */
    @Volatile var pureSine = false
    private var seenSeq = 0
    private var framesSinceUpdate = Long.MAX_VALUE / 2

    private var hz = 0.0
    private var amp = 0.0
    private var phase = 0.0

    /** The sub's waveform: fundamental + a little 2nd/3rd harmonic for warmth (a bare sine sounds artificial). */

    private fun coef(ms: Double) = exp(-1.0 / (fs * ms / 1000.0))
    private val glide = coef(GLIDE_MS)
    private val attack = coef(ATTACK_MS)
    private val release = coef(RELEASE_MS)

    /** Current output level, for idle detection and the UI. */
    val level: Double get() = amp

    /** New note: generate [subHz] at amplitude [subAmp], phase-locked to the note's phase. Any thread. */
    fun setTarget(subHz: Float, subAmp: Float, notePhaseRad: Float = 0f) {
        targetHz = subHz.toDouble()
        targetAmp = subAmp.toDouble()
        targetPhase = notePhaseRad.toDouble()
        seq++
    }

    fun reset() { amp = 0.0; hz = 0.0; phase = 0.0; framesSinceUpdate = Long.MAX_VALUE / 2 }

    fun render(out: FloatArray, frames: Int) {
        if (seq != seenSeq) {
            seenSeq = seq; framesSinceUpdate = 0
            // Re-lock the phase only when the NOTE actually changed: the fit's phase jitters frame to frame, and
            // re-aiming on every update slow-drags the sub's phase (a warbling shimmer).
            if (abs(targetHz - lockedHz) > 0.5) {
            // Applied gradually (a jump every update clicks).
            pendingPhaseErr = (-targetPhase / 2.0 - phase).let { e ->
                var err = e
                while (err > PI) err -= 2 * PI
                while (err < -PI) err += 2 * PI
                // The fit's phase jitters on a real mix; a big correction at once reads as warble.
                err.coerceIn(-0.4, 0.4)
            }
                lockedHz = targetHz
            }
        }
        val holdFrames = (HOLD_S * fs).toLong()
        for (i in 0 until frames) {
            val live = framesSinceUpdate < holdFrames && targetHz > 0.0
            framesSinceUpdate++
            val wantAmp = if (live) targetAmp else 0.0
            if (live) hz = if (hz <= 0.0) targetHz else glide * hz + (1 - glide) * targetHz
            amp = if (wantAmp > amp) attack * amp + (1 - attack) * wantAmp else release * amp + (1 - release) * wantAmp
            // Leaky phase correction: ~10 ms time constant, so the lock is inaudible.
            // ~250 ms time constant: the lock is gradual enough to stay inaudible.
            phase += pendingPhaseErr * (1.0 / 12000.0)
            pendingPhaseErr *= (1.0 - 1.0 / 12000.0)
            phase += 2 * PI * hz / fs
            if (phase > 2 * PI) phase -= 2 * PI
            val m = if (pureSine) SAFE_BASS_MIX else mix(hz)
            val wave = m[0] * sin(phase) + m[1] * sin(2 * phase) + m[2] * sin(3 * phase) + m[3] * sin(4 * phase)
            // The LEVEL (and the preamp) must stay effective across the whole range: the composite's shape is
            // fixed (normalized by its worst-case peak) and only the OUTPUT amplitude scales with "amp" —
            // tanh then soft-clips the result at the ceiling. Saturating the INPUT instead (the old form) pinned
            // the output at the ceiling from ~10 % level up: nothing changed above that, and the deep tanh bend
            // (near-square wave) buzzed like a revving motor.
            val pk = m[0] + m[1] + m[2] + m[3]
            val v = (CEILING * tanh(amp * wave / pk / CEILING)).toFloat()
            out[2 * i] = v
            out[2 * i + 1] = v
        }
    }
}
