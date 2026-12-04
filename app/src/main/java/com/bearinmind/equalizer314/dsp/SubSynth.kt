package com.bearinmind.equalizer314.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Sine sub-bass oscillator driven by sparse note updates (the Visualizer delivers ~20 a second): frequency glides,
 * level attacks fast and releases slowly, and with no update for [HOLD_S] the note is released. Output is
 * interleaved stereo with a soft ceiling.
 */
class SubSynth(private val fs: Int) {

    companion object {
        const val CEILING = 0.6
        const val HOLD_S = 0.15
        private const val GLIDE_MS = 25.0
        private const val ATTACK_MS = 10.0
        private const val RELEASE_MS = 120.0
    }

    @Volatile private var targetHz = 0.0
    @Volatile private var targetAmp = 0.0
    @Volatile private var seq = 0
    private var seenSeq = 0
    private var framesSinceUpdate = Long.MAX_VALUE / 2

    private var hz = 0.0
    private var amp = 0.0
    private var phase = 0.0

    private fun coef(ms: Double) = exp(-1.0 / (fs * ms / 1000.0))
    private val glide = coef(GLIDE_MS)
    private val attack = coef(ATTACK_MS)
    private val release = coef(RELEASE_MS)

    /** Current output level, for idle detection and the UI. */
    val level: Double get() = amp

    /** New note: generate [subHz] at amplitude [subAmp]. Any thread. */
    fun setTarget(subHz: Float, subAmp: Float) {
        targetHz = subHz.toDouble()
        targetAmp = subAmp.toDouble()
        seq++
    }

    fun reset() { amp = 0.0; hz = 0.0; phase = 0.0; framesSinceUpdate = Long.MAX_VALUE / 2 }

    fun render(out: FloatArray, frames: Int) {
        if (seq != seenSeq) { seenSeq = seq; framesSinceUpdate = 0 }
        val holdFrames = (HOLD_S * fs).toLong()
        for (i in 0 until frames) {
            val live = framesSinceUpdate < holdFrames && targetHz > 0.0
            framesSinceUpdate++
            val wantAmp = if (live) targetAmp else 0.0
            if (live) hz = if (hz <= 0.0) targetHz else glide * hz + (1 - glide) * targetHz
            amp = if (wantAmp > amp) attack * amp + (1 - attack) * wantAmp else release * amp + (1 - release) * wantAmp
            phase += 2 * PI * hz / fs
            if (phase > 2 * PI) phase -= 2 * PI
            val v = (CEILING * tanh(amp * sin(phase) / CEILING)).toFloat()
            out[2 * i] = v
            out[2 * i + 1] = v
        }
    }
}
