package com.bearinmind.equalizer314.dsp

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/**
 * Epicenter-style bass enhancer built from DynamicsProcessing stages only (no audio capture), after AudioControl's
 * Epicenter controls (Concert Series manual):
 *  - Para-Bass (Sweep 27-63 Hz, Width 30-250 Hz): a wide bell on the Pre-EQ stage, its gain set by Intensity;
 *  - PFM subsonic filter (25-45 Hz): a 4th-order Butterworth high-pass shape on the same Pre-EQ stage;
 *  - the bass band of the MBC stage (below [MBC_CUTOFF_HZ]) lifts the bass with its pre-gain and holds it under the
 *    Bass Output ceiling with its compressor - quiet bass comes up, loud bass is restrained.
 * DynamicsProcessing has no stage that can synthesise new frequencies, so this enhances the bass that is in the
 * track; it can't rebuild a fundamental that mastering removed (the hardware Epicenter's sub-harmonic synthesis).
 */
object Epicenter {

    data class Settings(
        val enabled: Boolean = false,
        /** Dash knob, 0..1. */
        val intensity: Float = 0.5f,
        /** Para-Bass Sweep: centre of the boost, 27..63 Hz (factory 40). */
        val sweepHz: Float = 40f,
        /** Para-Bass Width: bandwidth of the boost, 30..250 Hz (factory "Wide"). */
        val widthHz: Float = 250f,
        /** Bass Output: 0 = 2.5 V, 1 = 5 V (factory), 2 = 7.5 V, 3 = 10 V. */
        val outputLevel: Int = 1,
        /** PFM subsonic filter, one of [PFM_STEPS] (factory 33 Hz). */
        val pfmHz: Float = 33f,
    )

    const val SWEEP_MIN = 27f
    const val SWEEP_MAX = 63f
    const val WIDTH_MIN = 30f
    const val WIDTH_MAX = 250f
    val PFM_STEPS = floatArrayOf(25f, 30f, 33f, 35f, 40f, 45f)
    val OUTPUT_VOLTS = floatArrayOf(2.5f, 5f, 7.5f, 10f)
    /** MBC bass-band ceiling per Bass Output step (dBFS): the 10 V position barely restrains. */
    val OUTPUT_THRESHOLDS_DB = floatArrayOf(-12f, -6f, -3f, 0f)

    /** Para-Bass bell gain at full Intensity. */
    const val MAX_EQ_GAIN_DB = 12f
    /** MBC bass-band pre-gain at full Intensity. */
    const val MAX_LIFT_DB = 6f
    /** Upper edge of the MBC bass band (the Epicenter's restoration band tops out around here). */
    const val MBC_CUTOFF_HZ = 120f
    const val MBC_RATIO = 4f
    const val MBC_ATTACK_MS = 5f
    const val MBC_RELEASE_MS = 150f
    const val MBC_KNEE_DB = 6f

    /** Shared by the UI and the DP writer (same process); loaded from prefs at app start. */
    @Volatile var settings = Settings()

    private const val FS = 48000

    /** Pre-EQ gain (dB) the Epicenter adds at [freqHz]: Para-Bass bell plus the PFM high-pass. 0 when off. */
    fun eqGainDb(s: Settings, freqHz: Float): Float {
        if (!s.enabled || freqHz <= 0f) return 0f
        val sweep = s.sweepHz.coerceIn(SWEEP_MIN, SWEEP_MAX)
        val width = s.widthHz.coerceIn(WIDTH_MIN, WIDTH_MAX)
        val gain = MAX_EQ_GAIN_DB * s.intensity.coerceIn(0f, 1f)
        // Width → Q on a log scale: 30 Hz = Q 2 (narrow, ~2/3 octave), 250 Hz = Q 0.5 (wide, ~2 octaves). A literal
        // f0/bandwidth Q would be 0.16 at 40/250 Hz and lift the low mids by 3 dB at 250 Hz (mud).
        val t = (ln(width / WIDTH_MIN) / ln(WIDTH_MAX / WIDTH_MIN)).toDouble()
        val q = exp(ln(2.0) + t * (ln(0.5) - ln(2.0)))
        val bell = BiquadFilter(sweep, gain, BiquadFilter.FilterType.BELL, FS, q).apply { useVicanekMethod = false }
        val bellDb = 20f * log10(bell.getFrequencyResponse(freqHz).coerceAtLeast(1e-6f))
        val pfm = s.pfmHz.coerceIn(PFM_STEPS.first(), PFM_STEPS.last())
        // |H|² of an n-th order Butterworth high-pass = 1 / (1 + (fc/f)^(2n)), n = 4.
        val pfmDb = -10f * log10(1f + (pfm / freqHz).pow(8))
        return (bellDb + pfmDb).coerceIn(-40f, MAX_EQ_GAIN_DB)
    }

    fun liftDb(s: Settings): Float = MAX_LIFT_DB * s.intensity.coerceIn(0f, 1f)

    fun thresholdDb(s: Settings): Float = OUTPUT_THRESHOLDS_DB[s.outputLevel.coerceIn(0, OUTPUT_THRESHOLDS_DB.size - 1)]
}
