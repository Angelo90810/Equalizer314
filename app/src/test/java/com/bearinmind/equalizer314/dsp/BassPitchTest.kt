package com.bearinmind.equalizer314.dsp

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class BassPitchTest {

    private val fs = 48000
    private val n = 1024

    /** Visualizer-like window: 8-bit, a bass note with its 2nd harmonic, a mid tone and noise. */
    private fun window(f0: Double, rnd: Random): FloatArray {
        val ph = rnd.nextDouble() * 2 * PI
        val off = rnd.nextInt(50000)
        return FloatArray(n) {
            val t = (it + off).toDouble() / fs
            val v = 0.5 * sin(2 * PI * f0 * t + ph) + 0.25 * sin(2 * PI * 2 * f0 * t) +
                0.15 * sin(2 * PI * 700 * t) + 0.05 * (rnd.nextDouble() * 2 - 1)
            ((v * 127).roundToInt() / 127.0).toFloat()
        }
    }

    private fun median(f0: Double): Float {
        val p = BassPitch()
        val rnd = Random(f0.toInt())
        val est = (0 until 15).map { p.estimate(window(f0, rnd), fs).first }.sorted()
        return est[est.size / 2]
    }

    @Test
    fun tracksNotesFromSixtyHzUp() {
        for (f0 in doubleArrayOf(62.0, 70.0, 95.0, 110.0)) assertEquals("note $f0", f0.toFloat(), median(f0), 4f)
    }

    @Test
    fun lowNotesLandNearby() {
        // Under ~60 Hz a 21 ms window holds about one period: estimates are rough but stay in the neighbourhood.
        for (f0 in doubleArrayOf(45.0, 55.0)) assertEquals("note $f0", f0.toFloat(), median(f0), 10f)
    }

    @Test
    fun silenceGivesNoNote() {
        assertEquals(0f, BassPitch().estimate(FloatArray(n), fs).second, 0f)
    }
}
