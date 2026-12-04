package com.bearinmind.equalizer314.dsp

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/**
 * Epicenter-style bass restorer built from DynamicsProcessing stages only (no audio capture), voiced after the
 * DSP Sub-Harmonic Synthesizer app the user picked as reference (its output, measured from a recording: the energy
 * lands an octave below SWEEP, everything under ~125 Hz sits well above the rest with a firm edge, and the bass
 * pumps with the beat):
 *  - Pre-EQ: a bell an octave below SWEEP or on it ([Settings.octaveDown]; WIDE sets its width), a steep shelf lifting everything under
 *    [SHELF_EDGE_HZ], and a fixed subsonic high-pass protecting the speaker; LEVEL scales both boosts;
 *  - MBC bass band (under [SHELF_EDGE_HZ], while the compressor is off): an expander drops the bass between hits
 *    and a compressor holds the peaks, so the low end follows the beat;
 *  - AUTO: SWEEP follows the strongest bass note (see [BassPitch]); [autoSweepHz] holds the tracked value.
 * DynamicsProcessing can't synthesise new frequencies, so the octave-below boost lifts what's there; it can't
 * create a sub-harmonic the track doesn't contain.
 */
object Epicenter {

    data class Settings(
        val enabled: Boolean = false,
        /** SWEEP follows the strongest bass note. */
        val auto: Boolean = false,
        /** The bass note to restore below, [SWEEP_MIN]..[SWEEP_MAX] Hz. */
        val sweepHz: Float = 55f,
        /** Width of the octave-below boost, 0..100 %. */
        val widePct: Float = 35f,
        /** Amount, 0..100 %. */
        val levelPct: Float = 60f,
        /** Boost an octave below the note (reference app) or on the note itself (where the track has energy). */
        val octaveDown: Boolean = true,
    )

    const val SWEEP_MIN = 40f
    const val SWEEP_MAX = 120f
    /** Edge of the bass shelf and top of the MBC bass band. */
    const val SHELF_EDGE_HZ = 125f
    const val SHELF_MAX_DB = 10f
    const val BELL_MAX_DB = 10f
    /** Fixed subsonic protection (8th-order Butterworth high-pass: the boosts stack up to +20 dB right above it). */
    const val SUBSONIC_HZ = 18f
    /** Bell Q at WIDE 0 % / 100 % (log-interpolated). */
    const val Q_NARROW = 3.0
    const val Q_WIDE = 0.5

    // MBC bass band: expander under the gate threshold (bass between hits drops), compressor over the threshold.
    const val MBC_ATTACK_MS = 3f
    const val MBC_RELEASE_MS = 120f
    const val MBC_RATIO = 4f
    const val MBC_THRESHOLD_DB = -6f
    const val MBC_KNEE_DB = 6f
    const val MBC_GATE_DB = -30f
    const val MBC_EXPANDER_RATIO = 2f

    /** Shared by the UI and the DP writer (same process); loaded from prefs at app start. */
    @Volatile var settings = Settings()

    /** AUTO's tracked note (Hz), 0 until the first estimate. */
    @Volatile var autoSweepHz = 0f

    /** SWEEP in effect: the tracked note under AUTO, else the slider. */
    fun effectiveSweep(s: Settings): Float =
        (if (s.auto && autoSweepHz > 0f) autoSweepHz else s.sweepHz).coerceIn(SWEEP_MIN, SWEEP_MAX)

    /** Frequency the bell boosts: an octave below SWEEP, or SWEEP itself. */
    fun targetHz(s: Settings, sweepHz: Float = effectiveSweep(s)): Float {
        val sweep = sweepHz.coerceIn(SWEEP_MIN, SWEEP_MAX)
        return if (s.octaveDown) sweep / 2f else sweep
    }

    fun bellQ(s: Settings): Double {
        val t = (s.widePct.coerceIn(0f, 100f) / 100f).toDouble()
        return exp(ln(Q_NARROW) + t * (ln(Q_WIDE) - ln(Q_NARROW)))
    }

    private const val FS = 48000

    /** Pre-EQ gain (dB) at [freqHz] for SWEEP = [sweepHz]: bell at [targetHz] + bass shelf + subsonic. 0 when off. */
    fun eqGainDb(s: Settings, freqHz: Float, sweepHz: Float = effectiveSweep(s)): Float {
        if (!s.enabled || freqHz <= 0f) return 0f
        val level = s.levelPct.coerceIn(0f, 100f) / 100f
        val target = targetHz(s, sweepHz)
        val bell = BiquadFilter(target, BELL_MAX_DB * level, BiquadFilter.FilterType.BELL, FS, bellQ(s))
        val bellDb = 20f * log10(bell.getFrequencyResponse(freqHz).coerceAtLeast(1e-6f))
        // Steep sigmoid in dB: flat under the edge, half at the edge, ~2 dB at 150 Hz.
        val shelfDb = SHELF_MAX_DB * level / (1f + (freqHz / SHELF_EDGE_HZ).pow(8))
        // |H|² of an 8th-order Butterworth high-pass = 1 / (1 + (fc/f)^16).
        val subDb = -10f * log10(1f + (SUBSONIC_HZ / freqHz).pow(16))
        return (bellDb + shelfDb + subDb).coerceIn(-40f, BELL_MAX_DB + SHELF_MAX_DB)
    }
}
