package com.bearinmind.equalizer314.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicenterTest {

    private val on = Epicenter.Settings(enabled = true)

    @Test
    fun offAddsNothing() {
        for (f in floatArrayOf(10f, 40f, 100f, 1000f)) assertEquals(0f, Epicenter.eqGainDb(Epicenter.Settings(), f), 0f)
    }

    @Test
    fun paraBassPeaksAtSweepScaledByIntensity() {
        // Factory: 40 Hz, half intensity → +6 dB bell (minus a hair of PFM skirt at 40 Hz).
        val atSweep = Epicenter.eqGainDb(on.copy(pfmHz = 25f), 40f)
        assertEquals(6f, atSweep, 0.6f)
        val full = Epicenter.eqGainDb(on.copy(intensity = 1f, pfmHz = 25f, sweepHz = 63f), 63f)
        assertEquals(Epicenter.MAX_EQ_GAIN_DB, full, 1f)
        assertTrue(Epicenter.eqGainDb(on, 1000f) < 0.5f)
    }

    @Test
    fun widthNarrowsTheBoost() {
        val wide = Epicenter.eqGainDb(on.copy(widthHz = 250f), 120f)
        val narrow = Epicenter.eqGainDb(on.copy(widthHz = 30f), 120f)
        assertTrue("wide $wide > narrow $narrow", wide > narrow + 1f)
    }

    @Test
    fun pfmCutsBelowItsFrequency() {
        val s = on.copy(intensity = 0f, pfmHz = 33f)
        assertEquals(-3f, Epicenter.eqGainDb(s, 33f), 0.2f)
        assertTrue(Epicenter.eqGainDb(s, 15f) < -24f)
        assertEquals(0f, Epicenter.eqGainDb(s, 200f), 0.1f)
    }

    @Test
    fun bassOutputAndLiftFollowTheControls() {
        assertEquals(-12f, Epicenter.thresholdDb(on.copy(outputLevel = 0)), 0f)
        assertEquals(0f, Epicenter.thresholdDb(on.copy(outputLevel = 3)), 0f)
        assertEquals(3f, Epicenter.liftDb(on), 0.01f)
    }
}
