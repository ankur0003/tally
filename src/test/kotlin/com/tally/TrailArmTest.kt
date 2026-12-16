package com.tally

import com.tally.ai.AiTrader
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrailArmTest {
    @Test
    fun breakEvenArmsAtOneR() {
        // Entry 100, stop 93.5 (R = 6.5): arms at 106.5, long before the 25% start.
        assertFalse(AiTrader.trailArmed(100.0, 93.5, 106.4, 25.0))
        assertTrue(AiTrader.trailArmed(100.0, 93.5, 106.5, 25.0))
    }

    @Test
    fun percentStartStillAppliesWhenSmaller() {
        // Wide stop (R = 40) - the 25% start comes first.
        assertTrue(AiTrader.trailArmed(100.0, 60.0, 125.0, 25.0))
        assertFalse(AiTrader.trailArmed(100.0, 60.0, 124.0, 25.0))
    }

    @Test
    fun missingInitialStopFallsBackToPercent() {
        assertFalse(AiTrader.trailArmed(100.0, 0.0, 110.0, 25.0))
        assertTrue(AiTrader.trailArmed(100.0, 0.0, 125.0, 25.0))
    }

    @Test
    fun zeroStartTurnsTrailingOff() {
        assertFalse(AiTrader.trailArmed(100.0, 93.5, 200.0, 0.0))
    }
}
