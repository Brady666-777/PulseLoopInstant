package com.pulseloop.service

import com.pulseloop.service.CycleTrackerEngine.CyclePhase
import com.pulseloop.service.CycleTrackerEngine.DailyTemp
import org.junit.Assert.*
import org.junit.Test

class CycleTrackerEngineTest {

    @Test
    fun `learns personal cycle length from multiple logged period starts`() {
        val status = CycleTrackerEngine.analyze(
            periodStartEpochDays = listOf(19_900L, 19_930L, 19_961L), // 30d and 31d -> median 31d
            dailyTemps = emptyList(),
            todayEpochDay = 19_963L, // cycle day 3
        )
        assertNotNull(status)
        assertEquals(3, status!!.cycleDay)
        assertEquals(CyclePhase.MENSTRUAL, status.phase)
        assertEquals(31, status.estimatedCycleLengthDays)
        assertEquals(19_961L + 31L, status.predictedNextPeriodEpochDay)
        assertFalse(status.ovulationConfirmedByBbt)
    }

    @Test
    fun `detects 3-over-6 BBT thermal shift and confirms luteal phase`() {
        val start = 20_000L
        val temps = mutableListOf<DailyTemp>()
        // Days 0..13 (cycle days 1..14): follicular low temps ~36.20–36.30°C
        for (d in 0..13) {
            temps += DailyTemp(start + d, 36.22 + (d % 3) * 0.03)
        }
        // Days 14..17 (cycle days 15..18): luteal progesterone rise (+0.35°C)
        for (d in 14..17) {
            temps += DailyTemp(start + d, 36.62 + (d % 2) * 0.04)
        }

        val status = CycleTrackerEngine.analyze(
            periodStartEpochDays = listOf(start),
            dailyTemps = temps,
            todayEpochDay = start + 17L, // cycle day 18
        )
        assertNotNull(status)
        assertTrue("Expected BBT shift confirmation", status!!.ovulationConfirmedByBbt)
        assertEquals(start + 14L, status.bbtShift!!.shiftStartEpochDay)
        assertEquals(start + 13L, status.predictedOvulationEpochDay)
        assertEquals(CyclePhase.LUTEAL, status.phase)
        assertTrue("Expected rise >= 0.30°C, got ${status.bbtShift!!.avgRiseC}", status.bbtShift!!.avgRiseC >= 0.30)
        assertEquals(start + 13L + 14L, status.predictedNextPeriodEpochDay)
    }

    @Test
    fun `single warm night without 3 consecutive high readings does not falsely confirm ovulation`() {
        val start = 20_000L
        val temps = (0..15).map { d ->
            val t = if (d == 12) 36.75 else 36.25
            DailyTemp(start + d, t)
        }
        val status = CycleTrackerEngine.analyze(
            periodStartEpochDays = listOf(start),
            dailyTemps = temps,
            todayEpochDay = start + 15L,
        )
        assertNotNull(status)
        assertFalse(status!!.ovulationConfirmedByBbt)
    }
}
