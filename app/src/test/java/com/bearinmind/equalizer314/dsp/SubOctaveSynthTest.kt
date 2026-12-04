package com.bearinmind.equalizer314.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class SubOctaveSynthTest {

    private val fs = 48000

    private fun stereo(note: Double, bassAmp: Double): FloatArray {
        val n = fs * 2
        return FloatArray(n * 2) {
            val t = (it / 2).toDouble() / fs
            (bassAmp * sin(2 * PI * note * t) + 0.2 * sin(2 * PI * 1000 * t)).toFloat()
        }
    }

    private fun run(input: FloatArray, s: Epicenter.Settings, note: Float): FloatArray {
        val synth = SubOctaveSynth(fs)
        val out = FloatArray(input.size)
        val frames = input.size / 2
        val block = 256
        var off = 0
        val inB = FloatArray(block * 2); val outB = FloatArray(block * 2)
        while (off < frames) {
            val n = minOf(block, frames - off)
            input.copyInto(inB, 0, off * 2, (off + n) * 2)
            synth.process(inB, outB, n, s, note)
            outB.copyInto(out, off * 2, 0, n * 2)
            off += n
        }
        return out
    }

    private fun amp(buf: FloatArray, hz: Double): Double {
        val frames = buf.size / 2
        var re = 0.0; var im = 0.0
        for (i in frames / 2 until frames) {
            val w = 2 * PI * hz * i / fs
            re += buf[2 * i] * cos(w); im += buf[2 * i] * sin(w)
        }
        return 2 * sqrt(re * re + im * im) / (frames - frames / 2)
    }

    private val s = Epicenter.Settings(enabled = true, levelPct = 60f)

    @Test
    fun generatesTheOctaveBelowTheNote() {
        for (note in floatArrayOf(55f, 80f, 110f)) {
            val out = run(stereo(note.toDouble(), 0.3), s, note)
            val sub = amp(out, note / 2.0)
            assertTrue("$note Hz → sub ${note / 2} = $sub", sub > 0.2)
            assertTrue("original note not re-played", amp(out, note.toDouble()) < 0.05)
        }
    }

    @Test
    fun silentWithoutBass() {
        val out = run(stereo(80.0, 0.0), s, 80f)
        // The 1 kHz tone's onset rings the band filter for a moment; after that, nothing is generated.
        assertTrue(out.all { abs(it) < 0.05f })
        assertTrue(out.copyOfRange(out.size / 2, out.size).all { abs(it) < 1e-4f })
    }

    @Test
    fun levelZeroIsSilentAndCeilingHolds() {
        assertTrue(run(stereo(80.0, 0.3), s.copy(levelPct = 0f), 80f).all { abs(it) < 1e-6f })
        assertTrue(run(stereo(80.0, 0.9), s.copy(levelPct = 100f), 80f).all { abs(it) <= SubOctaveSynth.CEILING.toFloat() + 1e-4f })
    }
}
