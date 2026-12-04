package com.bearinmind.equalizer314.dsp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicenterTest {

    private val on = Epicenter.Settings(enabled = true)

    @After
    fun reset() { Epicenter.autoSweepHz = 0f }

    @Test
    fun offAddsNothing() {
        for (f in floatArrayOf(10f, 40f, 100f, 1000f)) assertEquals(0f, Epicenter.eqGainDb(Epicenter.Settings(), f), 0f)
    }

    @Test
    fun boostPeaksAnOctaveBelowSweep() {
        val s = on.copy(sweepHz = 80f, levelPct = 100f, widePct = 0f)
        val atTarget = Epicenter.eqGainDb(s, 40f)
        val atSweep = Epicenter.eqGainDb(s, 80f)
        // Bell (+10) + shelf (~+10) at the octave below; the sweep itself only gets the shelf plus the bell's skirt.
        assertEquals(20f, atTarget, 1.5f)
        assertTrue("target $atTarget > sweep $atSweep", atTarget > atSweep + 3f)
    }

    @Test
    fun shelfHasAFirmEdgeAt125Hz() {
        val s = on.copy(levelPct = 100f, sweepHz = 120f)
        val below = Epicenter.eqGainDb(s, 100f)
        val above = Epicenter.eqGainDb(s, 200f)
        assertTrue("100 Hz $below", below > 8f)
        assertTrue("200 Hz $above", above < 1f)
        assertTrue(Epicenter.eqGainDb(s, 1000f) < 0.05f)
    }

    @Test
    fun wideWidensTheBell() {
        val narrow = Epicenter.eqGainDb(on.copy(widePct = 0f, sweepHz = 60f), 60f)
        val wide = Epicenter.eqGainDb(on.copy(widePct = 100f, sweepHz = 60f), 60f)
        assertTrue("wide $wide > narrow $narrow", wide > narrow + 1f)
    }

    @Test
    fun levelScalesAndSubsonicProtects() {
        assertEquals(0f, Epicenter.eqGainDb(on.copy(levelPct = 0f), 60f), 0.05f)
        assertTrue(Epicenter.eqGainDb(on.copy(levelPct = 100f), 10f) < -20f)
    }

    @Test
    fun octaveButtonMovesTheBoostToTheNote() {
        val down = on.copy(sweepHz = 80f, levelPct = 100f, widePct = 0f)
        val onNote = down.copy(octaveDown = false)
        assertEquals(40f, Epicenter.targetHz(down), 0f)
        assertEquals(80f, Epicenter.targetHz(onNote), 0f)
        assertTrue(Epicenter.eqGainDb(onNote, 80f) > Epicenter.eqGainDb(onNote, 40f) + 3f)
    }

    @Test
    fun autoUsesTheTrackedNote() {
        val s = on.copy(auto = true, sweepHz = 55f)
        assertEquals(55f, Epicenter.effectiveSweep(s), 0f)
        Epicenter.autoSweepHz = 95f
        assertEquals(95f, Epicenter.effectiveSweep(s), 0f)
        assertEquals(55f, Epicenter.effectiveSweep(s.copy(auto = false)), 0f)
    }
}
