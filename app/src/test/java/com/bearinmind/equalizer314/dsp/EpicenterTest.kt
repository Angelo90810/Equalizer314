package com.bearinmind.equalizer314.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicenterTest {

    private val s = Epicenter.Settings(enabled = true, sweepHz = 60f, widePct = 0f)

    @Test
    fun sweepBandFollowsWide() {
        // WIDE 0 % = ±1/4 octave around 60 Hz (≈ 50.5-71.3 Hz).
        assertTrue(Epicenter.accepts(s, 60f))
        assertTrue(Epicenter.accepts(s, 66f))
        assertFalse(Epicenter.accepts(s, 75f))
        // WIDE 100 % = ±1.25 octave (≈ 25-142 Hz, clipped to 40-120).
        assertTrue(Epicenter.accepts(s.copy(widePct = 100f), 119f))
        assertFalse(Epicenter.accepts(s.copy(widePct = 100f), 125f))
    }

    @Test
    fun autoTakesAnyBassNote() {
        val auto = s.copy(auto = true)
        assertTrue(Epicenter.accepts(auto, 41f))
        assertTrue(Epicenter.accepts(auto, 119f))
        // The range reaches down to 20 Hz, so a real sub can be generated at 10 Hz.
        assertTrue(Epicenter.accepts(auto, 21f))
        assertFalse(Epicenter.accepts(auto, 15f))
    }

    @Test
    fun subIsAnOctaveDownAndLevelScales() {
        assertEquals(82f, Epicenter.subHz(82f), 0f)
        assertEquals(41f, Epicenter.subHz(82f, true), 0f)
        // Deepest audible floor: a 40 Hz note generates 24 Hz, not 20 (below that nothing is audible on
        // small drivers, and the reference's own sub never went deeper than 25 Hz).
        assertEquals(24f, Epicenter.subHz(40f, true), 0f)
        assertEquals(0f, Epicenter.gain(s.copy(levelPct = 0f)), 0f)
        assertEquals(8f, Epicenter.gain(s.copy(levelPct = 100f)), 0f)
    }
}
