package com.bearinmind.equalizer314.dsp

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.ln

/**
 * Epicenter: generated sub-bass, an octave below the bass note, played on top of the music (nothing in the EQ chain
 * is boosted). The note comes from the session-0 Visualizer ([com.bearinmind.equalizer314.audio.BassAnalyzer]),
 * which sees every app's output (Spotify included) without screen capture; [SubSynth] plays a sine at half the
 * note's frequency, following its level.
 *  - SWEEP + WIDE: the band of notes to restore (SWEEP = centre, WIDE = ±1/6 to ±1 octave around it);
 *  - AUTO: any note from [SWEEP_MIN] to [SWEEP_MAX] (the strongest one);
 *  - LEVEL: sub level relative to the note.
 */
object Epicenter {

    data class Settings(
        val enabled: Boolean = false,
        val auto: Boolean = false,
        val sweepHz: Float = 55f,
        val widePct: Float = 35f,
        val levelPct: Float = 60f,
        /** Generate an octave below the note (for subwoofers) or on the note itself (phone mode: small earbuds can't
         *  reproduce 26-48 Hz). */
        val octaveDown: Boolean = false,
        // Live tuning ("SINTONIA FINA"): defaults are the reference-calibrated values; Angelo moves them in the
        // app without rebuilding, and I feed test values over the chat.
        /** Octave-up content as a fraction of the fundamental (the reference's sub measures 2-6 %). */
        val harm2Pct: Float = 30f,
        val harm3Pct: Float = 8f,
        val harm4Pct: Float = 1f,
        /** The generated sub's steady amplitude at LEVEL 100 % (the reference sits at 0.10-0.45). */
        val subAmpMax: Float = 0.75f,
        /** Soft clip ceiling of the generated wave. */
        val outCeiling: Float = 0.85f,
        /** Drive cap into the tanh. */
        val driveMax: Float = 1.2f,
        /** Envelope: rise on a kick, fall between sections (ms). */
        val envAttackMs: Float = 25f,
        val envFallMs: Float = 250f,
        /** Deepest generated sub (Hz). */
        val subMinHz: Float = 24f,
        /** BASS RESTORE: low-shelf boost of the music's own bass through the app's effect engine (0 = off). */
        val restoreDb: Float = 12f,
        /** SUB-HARMONIC generator (the analog divider): OFF by default - the epicenter core is the restore. */
        val subGenerator: Boolean = false,
        /** Restore shelf center (Hz): AUTO moves it to the music's bass centroid. */
        val restoreCenterHz: Float = 60f,
    )

    const val SWEEP_MIN = 20f
    const val SWEEP_MAX = 120f
    /** Sub amplitude per unit of note amplitude at LEVEL 100 % (the soft ceiling keeps the sum from clipping). */
    const val MAX_GAIN = 8f

    /** Shared by the UI and the generator (same process); loaded from prefs at app start. */
    @Volatile var settings = Settings()

    /** Note (Hz) the generator is following right now, 0 when idle. */
    @Volatile var liveNoteHz = 0f

    /** Frequency the generator is playing right now (Hz), 0 when idle. */
    @Volatile var liveSubHz = 0f

    /** Diagnostic: a fixed 90 Hz test tone, independent of the note tracking. */
    @Volatile var testTone = false

    /** Solo preview: the generated sub alone, loud, at the note being followed (works with the music paused). */
    @Volatile var soloGen = false

    /** Half-width of the SWEEP band in octaves: 1/4 at WIDE 0 %, 1.25 at 100 % (a sixth of an octave missed most
     *  real bass notes: the fit wanders ±10 Hz below 60 Hz, and the band needs room for it). */
    fun halfWidthOct(s: Settings): Float = 0.25f + (s.widePct.coerceIn(0f, 100f) / 100f) * (1.25f - 0.25f)

    /** Whether a detected note is one to restore. */
    fun accepts(s: Settings, noteHz: Float): Boolean {
        if (noteHz < SWEEP_MIN || noteHz > SWEEP_MAX) return false
        if (s.auto) return true
        val oct = abs(ln(noteHz / s.sweepHz.coerceIn(SWEEP_MIN, SWEEP_MAX)) / ln(2f))
        return oct <= halfWidthOct(s)
    }

    fun gain(s: Settings): Float = MAX_GAIN * s.levelPct.coerceIn(0f, 100f) / 100f

    /** Deepest generated sub: below ~24 Hz nothing audible comes out of small drivers and the reference's own
     *  sub never went deeper than 25 Hz in the analyzed video. */
    const val SUB_MIN_HZ = 24f

    fun subHz(noteHz: Float, octaveDown: Boolean = settings.octaveDown): Float =
        if (octaveDown) max(noteHz / 2f, settings.subMinHz) else max(noteHz, settings.subMinHz)

    /** Frequency to generate: always the note, like the real Epicenter (an octave below it in subwoofer mode, else
     *  on it). SWEEP/WIDE choose which notes are accepted; the sub tracks them as they pass. */
    fun generationHz(s: Settings, noteHz: Float): Float = subHz(noteHz, s.octaveDown)
}
