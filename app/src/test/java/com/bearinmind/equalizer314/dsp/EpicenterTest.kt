package com.bearinmind.equalizer314.dsp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class EpicenterTest {

    private val fs = 48000

    @After
    fun restore() { Epicenter.settings = Epicenter.Settings() }

    /** Two seconds of interleaved stereo: a bass harmonic in both channels plus different highs per side (music-like). */
    private fun signal(bassHz: Double, bassAmp: Double, stereo: Boolean = true): FloatArray {
        val n = fs * 2
        val buf = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            val bass = bassAmp * sin(2 * PI * bassHz * t)
            val hiL = 0.2 * sin(2 * PI * 1000 * t)
            val hiR = if (stereo) 0.2 * sin(2 * PI * 1500 * t) else hiL
            buf[2 * i] = (bass + hiL).toFloat()
            buf[2 * i + 1] = (bass + hiR).toFloat()
        }
        return buf
    }

    private fun run(buf: FloatArray, s: Epicenter.Settings): FloatArray {
        Epicenter.settings = s
        val e = Epicenter(fs)
        val out = buf.copyOf()
        val frames = out.size / 2
        // The capture thread's 1024-frame blocks.
        var off = 0
        while (off < frames) {
            val n = minOf(1024, frames - off)
            val block = out.copyOfRange(off * 2, (off + n) * 2)
            e.process(block, n)
            block.copyInto(out, off * 2)
            off += n
        }
        return out
    }

    /** Amplitude of [hz] in the left channel over the second half (past the attack). */
    private fun amp(buf: FloatArray, hz: Double): Double {
        val frames = buf.size / 2
        var re = 0.0; var im = 0.0
        val start = frames / 2
        for (i in start until frames) {
            val w = 2 * PI * hz * i / fs
            re += buf[2 * i] * cos(w); im += buf[2 * i] * sin(w)
        }
        return 2 * sqrt(re * re + im * im) / (frames - start)
    }

    private val on = Epicenter.Settings(enabled = true)

    @Test
    fun restoresTheFundamentalOneOctaveDown() {
        val input = signal(80.0, 0.3)
        assertTrue(amp(input, 40.0) < 1e-3)
        val out = run(input, on)
        assertTrue("40 Hz restored: ${amp(out, 40.0)}", amp(out, 40.0) > 0.2)
        // The original harmonic stays.
        assertTrue(amp(out, 80.0) > 0.25)
    }

    @Test
    fun followsTheHarmonicAcrossTheBand() {
        for (h in doubleArrayOf(60.0, 100.0, 120.0)) {
            val out = run(signal(h, 0.1), on)
            assertTrue("$h Hz → ${h / 2} Hz: ${amp(out, h / 2)}", amp(out, h / 2) > 0.05)
        }
    }

    @Test
    fun inventsNoBassWithoutHarmonics() {
        val out = run(signal(80.0, 0.0), on)
        assertTrue(amp(out, 40.0) < 1e-3)
        assertTrue(amp(out, 50.0) < 1e-3)
    }

    @Test
    fun voiceDetectorHoldsMonoProgramOff() {
        val mono = signal(80.0, 0.3, stereo = false)
        assertTrue(amp(run(mono, on), 40.0) < 1e-3)
        assertTrue(amp(run(mono, on.copy(voiceGuard = false)), 40.0) > 0.2)
    }

    @Test
    fun disabledIsBitExactPassThrough() {
        val input = signal(80.0, 0.3)
        val out = run(input, Epicenter.Settings(enabled = false))
        assertTrue(input.contentEquals(out))
    }

    @Test
    fun neverClipsAndBassOutputCapsTheRestoredBass() {
        val input = signal(80.0, 0.6)
        val loud = run(input, on.copy(intensity = 1f, outputLevel = 3))
        assertTrue(loud.all { abs(it) <= 0.981f })
        val low = run(input, on.copy(intensity = 1f, outputLevel = 0, voiceGuard = false))
        val restored = amp(low, 40.0)
        assertTrue("2.5 V setting keeps restored bass ≤ 0.25: $restored", restored <= 0.26)
        assertEquals(0.25, restored, 0.08)
    }
}
