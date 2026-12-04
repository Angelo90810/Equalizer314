package com.bearinmind.equalizer314.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class SubSynthTest {

    private val fs = 48000

    private fun amp(buf: FloatArray, from: Int, to: Int, hz: Double): Double {
        var re = 0.0; var im = 0.0
        for (i in from until to) {
            val w = 2 * PI * hz * i / fs
            re += buf[2 * i] * cos(w); im += buf[2 * i] * sin(w)
        }
        return 2 * sqrt(re * re + im * im) / (to - from)
    }

    /** Renders [seconds] with a note update every 50 ms (the Visualizer's rate) while [updates] is true. */
    private fun render(synth: SubSynth, seconds: Double, hz: Float, a: Float, updates: Boolean): FloatArray {
        val frames = (seconds * fs).toInt()
        val out = FloatArray(frames * 2)
        val block = FloatArray(256 * 2)
        var off = 0
        var nextUpdate = 0
        while (off < frames) {
            if (updates && off >= nextUpdate) { synth.setTarget(hz, a); nextUpdate += fs / 20 }
            val n = minOf(256, frames - off)
            synth.render(block, n)
            block.copyInto(out, off * 2, 0, n * 2)
            off += n
        }
        return out
    }

    @Test
    fun playsTheRequestedSubAtTheRequestedLevel() {
        val out = render(SubSynth(fs), 1.0, 41f, 0.3f, true)
        // At 41 Hz the adaptive mix weights the harmonics; the shape is peak-normalized, so the fundamental
        // lands ~0.096 (drive 0.3 x m0 / worst-case peak).
        assertEquals(0.096, amp(out, fs / 2, fs, 41.0), 0.02)
    }

    @Test
    fun realSubwooferModeKeepsTheFundamentalDominantWithAQuarterOfOctaveUp() {
        val synth = SubSynth(fs)
        synth.pureSine = true
        val out = render(synth, 1.0, 41f, 0.3f, true)
        // Peak-normalized shape: fundamental = 0.3 x 1.0 / 1.37, 2nd = a quarter of it (SAFE BASS).
        assertEquals(0.219, amp(out, fs / 2, fs, 41.0), 0.02)
        assertEquals(0.055, amp(out, fs / 2, fs, 82.0), 0.015)
    }

    @Test
    fun releasesWhenUpdatesStop() {
        val synth = SubSynth(fs)
        render(synth, 0.5, 41f, 0.3f, true)
        val tail = render(synth, 1.0, 41f, 0.3f, false)
        val frames = tail.size / 2
        assertTrue(amp(tail, frames - fs / 4, frames, 41.0) < 0.003)
    }

    @Test
    fun glidesWithoutJumpsAndRespectsCeiling() {
        val loud = SubSynth(fs)
        assertTrue(render(loud, 0.5, 40f, 2f, true).all { abs(it) <= SubSynth.CEILING.toFloat() + 1e-4f })
        // 40 → 55 Hz at a moderate level: no sample-to-sample step beyond what a smooth 55 Hz sine makes.
        val synth = SubSynth(fs)
        val all = render(synth, 0.3, 40f, 0.3f, true) + render(synth, 0.3, 55f, 0.3f, true)
        var maxStep = 0f
        for (i in 1 until all.size / 2) maxStep = maxOf(maxStep, abs(all[2 * i] - all[2 * (i - 1)]))
        // The composite waveform's own slope at 55 Hz with the harmonics is ~0.0073/sample; jumps are ~0.1.
        assertTrue("step $maxStep", maxStep < 0.008f)
    }
}
