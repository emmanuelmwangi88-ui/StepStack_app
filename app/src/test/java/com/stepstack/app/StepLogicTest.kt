package com.stepstack.app

import com.stepstack.app.service.StepLogic
import com.stepstack.app.service.StepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepLogicTest {

    private val day1 = 20_000L
    private val day2 = day1 + 1

    @Test
    fun firstReadingStartsAtZero() {
        val r = StepLogic.applyCounterEvent(StepState(), raw = 5_000, today = day1)
        assertEquals(0, r.todaySteps)
        assertEquals(5_000, r.state.baseline)
        assertNull(r.finalizedDay)
    }

    @Test
    fun normalWalkingCountsFromBaseline() {
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 5_000)
        val r = StepLogic.applyCounterEvent(s, raw = 5_600, today = day1)
        assertEquals(600, r.todaySteps)
        assertEquals(5_600, r.state.lastRaw)
        assertNull(r.finalizedDay)
    }

    @Test
    fun bigBatchedJumpIsNotClampedTo2000() {
        // Old bug: any jump above 2,000 was cut to exactly 2,000.
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 5_000)
        val r = StepLogic.applyCounterEvent(s, raw = 11_000, today = day1)
        assertEquals(6_000, r.todaySteps)
    }

    @Test
    fun serviceKilledOvernightClosesYesterdayWithoutZeroingIt() {
        // 8,000 steps counted yesterday, service dies, 6,000 more steps pass, then restart on day 2.
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 13_000)
        val r = StepLogic.applyCounterEvent(s, raw = 19_000, today = day2)

        assertEquals(day1, r.finalizedDay)
        assertEquals(14_000, r.finalizedTotal) // yesterday is closed with its real total incl. the 6,000 walked while the service was dead (never overwritten with 0)
        assertEquals(0, r.todaySteps)          // the morning starts at 0, not 2,000
        assertEquals(day2, r.state.baselineDay)

        // ...and the next steps count normally.
        val next = StepLogic.applyCounterEvent(r.state, raw = 19_040, today = day2)
        assertEquals(40, next.todaySteps)
    }

    @Test
    fun rebootMidDayKeepsStepsAlreadyCounted() {
        // 2,000 steps so far today (raw 7,000, baseline 5,000), then the phone reboots.
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 7_000)
        val r = StepLogic.applyCounterEvent(s, raw = 300, today = day1)
        assertEquals(2_300, r.todaySteps)
        assertNull(r.finalizedDay)
    }

    @Test
    fun rebootOvernightAttributesEverythingToTheOldDay() {
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 7_000) // 2,000 so far
        val r = StepLogic.applyCounterEvent(s, raw = 150, today = day2)
        assertEquals(day1, r.finalizedDay)
        assertEquals(2_150, r.finalizedTotal)
        assertEquals(0, r.todaySteps)
    }

    @Test
    fun absurdJumpIsIgnoredButTrackingDoesNotFreeze() {
        val s = StepState(true, baseline = 0, baselineDay = day1, lastRaw = 100)
        val glitch = StepLogic.applyCounterEvent(s, raw = 900_000, today = day1)
        assertEquals(100, glitch.todaySteps) // glitch not counted

        // Following readings continue from the re-synced counter instead of being ignored forever.
        val next = StepLogic.applyCounterEvent(glitch.state, raw = 900_050, today = day1)
        assertEquals(150, next.todaySteps)
    }

    @Test
    fun rolloverWhileServiceIsAliveUsesLastKnownCounter() {
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 13_000)
        val r = StepLogic.rolloverIfNewDay(s, day2)
        assertEquals(day1, r.finalizedDay)
        assertEquals(8_000, r.finalizedTotal)
        assertEquals(0, r.todaySteps)
        assertEquals(13_000, r.state.baseline)

        // First step of the new day.
        assertEquals(1, StepLogic.applyCounterEvent(r.state, raw = 13_001, today = day2).todaySteps)
    }

    @Test
    fun rolloverIsANoOpOnTheSameDay() {
        val s = StepState(true, baseline = 5_000, baselineDay = day1, lastRaw = 6_000)
        val r = StepLogic.rolloverIfNewDay(s, day1)
        assertNull(r.finalizedDay)
        assertEquals(1_000, r.todaySteps)
    }

    @Test
    fun negativeBaselineAfterRebootIsNotMistakenForNoBaseline() {
        // Baseline can legitimately be -1 after a reboot adjustment; hasBaseline must decide, not the value.
        val s = StepState(true, baseline = -1, baselineDay = day1, lastRaw = 10)
        val r = StepLogic.applyCounterEvent(s, raw = 20, today = day1)
        assertEquals(21, r.todaySteps)
    }
}
