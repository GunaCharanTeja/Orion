package com.orion.emu.ingame

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPlanTest {
    private val hour = 3_600_000L
    private val balanced = PowerPlan.range(PowerPlan.BALANCED)

    @Test
    fun presetsHaveTheirOwnRanges() {
        assertArrayEquals(intArrayOf(20, 25, 30), PowerPlan.range(PowerPlan.BATTERY))
        assertArrayEquals(intArrayOf(20, 25, 30, 35, 40), balanced)
        assertArrayEquals(intArrayOf(20, 25, 30, 35, 40, 45, 50, 55, 60, 0), PowerPlan.range(PowerPlan.MAX))
        assertEquals(20, PowerPlan.start(PowerPlan.BATTERY))
        assertEquals(30, PowerPlan.start(PowerPlan.BALANCED))
        assertEquals(0, PowerPlan.start(PowerPlan.MAX))
    }

    @Test
    fun energyFromChargeCounterAndVoltage() {
        // 5000 mAh at 3.8 V is 19 Wh
        assertEquals(19.0, PowerPlan.energyWh(5_000_000, 3800), 0.001)
        // a counter or a voltage in other units gives nothing rather than a wrong goal
        assertTrue(PowerPlan.energyWh(5_000, 3800).isNaN())
        assertTrue(PowerPlan.energyWh(2_841_000, 3).isNaN())
        assertTrue(PowerPlan.energyWh(-1, 3800).isNaN())
        assertTrue(PowerPlan.energyWh(5_000_000, 0).isNaN())
    }

    @Test
    fun timeLeftAtADraw() {
        assertEquals(180, PowerPlan.minutesLeft(18.0, 6f))
        assertNull(PowerPlan.minutesLeft(Double.NaN, 6f))
        assertNull(PowerPlan.minutesLeft(18.0, Float.NaN))
        assertNull(PowerPlan.minutesLeft(18.0, 0f))
    }

    @Test
    fun overBudgetGoesOneLimitDown() {
        // 10 Wh over 2 h is a budget of 5 W; the game draws 7 W
        assertEquals(25, PowerPlan.step(balanced, 30, 7f, 10.0, 2 * hour))
        assertEquals(35, PowerPlan.step(balanced, 40, 7f, 10.0, 2 * hour))
        // at the lowest limit there is nothing left to give
        assertEquals(-1, PowerPlan.step(balanced, 20, 7f, 10.0, 2 * hour))
        // Max starts from the game's own rate: the next one down is 60
        assertEquals(60, PowerPlan.step(PowerPlan.range(PowerPlan.MAX), 0, 7f, 10.0, 2 * hour))
    }

    @Test
    fun underBudgetGoesUpOnlyWhereItStaysUnderAndInsideTheRange() {
        // 5 W budget, 3 W at 30: 35 would draw 3.5 W, well under
        assertEquals(35, PowerPlan.step(balanced, 30, 3f, 10.0, 2 * hour))
        // 4.6 W at 30: 35 would draw 5.4 W, over: stay
        assertEquals(-1, PowerPlan.step(balanced, 30, 4.6f, 10.0, 2 * hour))
        // inside the band between 95 % and 105 % nothing moves
        assertEquals(-1, PowerPlan.step(balanced, 25, 5f, 10.0, 2 * hour))
        // the top of the range stays the top
        assertEquals(-1, PowerPlan.step(balanced, 40, 3f, 10.0, 2 * hour))
        assertEquals(-1, PowerPlan.step(PowerPlan.range(PowerPlan.BATTERY), 30, 1f, 10.0, 2 * hour))
        // Max may go back up to the game's own rate, which counts as 60
        assertEquals(0, PowerPlan.step(PowerPlan.range(PowerPlan.MAX), 60, 2f, 10.0, 2 * hour))
    }

    @Test
    fun aLimitOutsideTheRangeStaysWhileTheGameFitsAndGoesToThirtyWhenItDoesNot() {
        assertEquals(-1, PowerPlan.step(balanced, 0, 3f, 10.0, 2 * hour))
        assertEquals(30, PowerPlan.step(balanced, 0, 7f, 10.0, 2 * hour))
        assertEquals(30, PowerPlan.step(balanced, 60, 7f, 10.0, 2 * hour))
        assertEquals(30, PowerPlan.step(PowerPlan.range(PowerPlan.BATTERY), 60, 7f, 10.0, 2 * hour))
    }

    @Test
    fun noStepWithoutAReadingOrTime() {
        assertEquals(-1, PowerPlan.step(balanced, 30, Float.NaN, 10.0, 2 * hour))
        assertEquals(-1, PowerPlan.step(balanced, 30, 7f, Double.NaN, 2 * hour))
        assertEquals(-1, PowerPlan.step(balanced, 30, 7f, 10.0, 60_000))
    }
}
