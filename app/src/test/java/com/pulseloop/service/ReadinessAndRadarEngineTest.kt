package com.pulseloop.service

import com.pulseloop.service.ReadinessAndRadarEngine.ContributorKind
import com.pulseloop.service.ReadinessAndRadarEngine.RadarLevel
import com.pulseloop.service.ReadinessAndRadarEngine.RadarSeverity
import com.pulseloop.service.ReadinessAndRadarEngine.RadarSignalKind
import com.pulseloop.service.ReadinessAndRadarEngine.ReadinessInputs
import com.pulseloop.service.ReadinessAndRadarEngine.ReadinessTier
import com.pulseloop.service.ReadinessAndRadarEngine.TimestampedValue
import org.junit.Assert.*
import org.junit.Test

class ReadinessAndRadarEngineTest {

    private val dayMs = ReadinessAndRadarEngine.DAY_MS
    private val todayStart = 1_750_000_000_000L - (1_750_000_000_000L % dayMs)
    private val tzOffsetMs = 0L

    @Test
    fun `skin temp baseline uses median of prior days excluding today and prefers overnight hours`() {
        val samples = mutableListOf<TimestampedValue>()
        // 5 prior days with overnight readings ~36.2°C and afternoon spike 37.5°C
        val priorOvernight = listOf(36.1, 36.2, 36.3, 36.2, 36.4)
        priorOvernight.forEachIndexed { i, temp ->
            val day = todayStart - (5 - i) * dayMs
            samples += TimestampedValue(day + 3 * 3_600_000L, temp)      // 03:00 overnight
            samples += TimestampedValue(day + 15 * 3_600_000L, 37.6)     // 15:00 daytime spike (ignored)
        }
        // Today overnight reading elevated by +0.6°C vs 36.2°C median
        samples += TimestampedValue(todayStart + 4 * 3_600_000L, 36.8)

        val result = ReadinessAndRadarEngine.computeSkinTempBaseline(samples, todayStart, tzOffsetMs)
        assertNotNull(result)
        assertTrue(result!!.hasBaseline)
        assertEquals(5, result.daysInBaseline)
        assertEquals(36.2, result.baselineC!!, 0.01)
        assertEquals(36.8, result.latestTempC!!, 0.01)
        assertEquals(0.6, result.deltaC!!, 0.01)
        assertEquals(6, result.trendPoints.size)
    }

    @Test
    fun `skin temp baseline requires at least 3 prior days before reporting delta`() {
        val samples = listOf(
            TimestampedValue(todayStart - 2 * dayMs + 3_600_000L, 36.2),
            TimestampedValue(todayStart - 1 * dayMs + 3_600_000L, 36.3),
            TimestampedValue(todayStart + 3_600_000L, 36.9),
        )
        val result = ReadinessAndRadarEngine.computeSkinTempBaseline(samples, todayStart, tzOffsetMs)
        assertNotNull(result)
        assertFalse(result!!.hasBaseline)
        assertNull(result.baselineC)
        assertNull(result.deltaC)
        assertEquals(2, result.daysInBaseline)
        assertEquals(36.9, result.latestTempC!!, 0.01)
    }

    @Test
    fun `readiness returns null with fewer than 2 contributors`() {
        val singleSignal = ReadinessAndRadarEngine.computeReadiness(
            ReadinessInputs(restingHr = 58.0, restingHrBaseline = 58.0),
        )
        assertNull(singleSignal)
    }

    @Test
    fun `readiness scores optimal when all physiological metrics match or exceed baseline`() {
        val result = ReadinessAndRadarEngine.computeReadiness(
            ReadinessInputs(
                restingHr = 54.0,
                restingHrBaseline = 56.0,
                hrvMs = 68.0,
                hrvBaselineMs = 60.0,
                tempDeltaC = 0.0,
                latestTempC = 36.3,
                tempBaselineC = 36.3,
                sleepScore = 90,
                sleepMinutes = 470,
                previousDaySteps = 8200,
                stepGoal = 8000,
            ),
        )
        assertNotNull(result)
        assertEquals(ReadinessTier.OPTIMAL, result!!.tier)
        assertTrue("Expected optimal readiness >= 85, got ${result.score}", result.score >= 85)
        assertEquals(5, result.contributors.size)
    }

    @Test
    fun `readiness renormalizes weights gracefully when partial signals are available`() {
        val result = ReadinessAndRadarEngine.computeReadiness(
            ReadinessInputs(
                restingHr = 68.0,
                restingHrBaseline = 58.0, // +10 bpm strain
                tempDeltaC = 0.9,         // +0.9°C fever-like elevation
                latestTempC = 37.2,
                tempBaselineC = 36.3,
            ),
        )
        assertNotNull(result)
        assertEquals(2, result!!.contributors.size)
        assertEquals(ReadinessTier.PAY_ATTENTION, result.tier)
        assertTrue("Expected low readiness < 55, got ${result.score}", result.score < 55)
        assertEquals(
            setOf(ContributorKind.RESTING_HR, ContributorKind.SKIN_TEMP),
            result.contributors.map { it.kind }.toSet(),
        )
    }

    @Test
    fun `symptom radar stays NO_SIGNS without personal baselines`() {
        val radar = ReadinessAndRadarEngine.computeSymptomRadar(
            ReadinessInputs(
                restingHr = 80.0,
                hrvMs = 20.0,
                latestTempC = 37.5,
            ),
        )
        assertFalse(radar.hasBaseline)
        assertEquals(RadarLevel.NO_SIGNS, radar.level)
        assertTrue(radar.signals.isEmpty())
    }

    @Test
    fun `symptom radar detects MINOR_SIGNS on two moderate deviations`() {
        val radar = ReadinessAndRadarEngine.computeSymptomRadar(
            ReadinessInputs(
                restingHr = 63.0,
                restingHrBaseline = 58.0, // +5 bpm -> MODERATE
                hrvMs = 48.0,
                hrvBaselineMs = 60.0,     // -20% -> MODERATE
                tempDeltaC = 0.1,
                latestTempC = 36.4,
                tempBaselineC = 36.3,
            ),
        )
        assertTrue(radar.hasBaseline)
        assertEquals(RadarLevel.MINOR_SIGNS, radar.level)
        assertEquals(2, radar.signals.size)
        assertTrue(radar.signals.all { it.severity == RadarSeverity.MODERATE })
    }

    @Test
    fun `symptom radar detects MAJOR_SIGNS on strong temp plus strong RHR and HRV suppression`() {
        val radar = ReadinessAndRadarEngine.computeSymptomRadar(
            ReadinessInputs(
                restingHr = 67.0,
                restingHrBaseline = 58.0, // +9 bpm -> STRONG
                hrvMs = 40.0,
                hrvBaselineMs = 60.0,     // -33.3% -> STRONG
                tempDeltaC = 0.8,         // +0.8°C -> STRONG
                latestTempC = 37.1,
                tempBaselineC = 36.3,
                respiratoryRateBrpm = 19.5,
                respiratoryRateBaselineBrpm = 16.5, // +3.0 -> STRONG
            ),
        )
        assertEquals(RadarLevel.MAJOR_SIGNS, radar.level)
        assertEquals(4, radar.signals.size)
        assertEquals(
            setOf(
                RadarSignalKind.ELEVATED_TEMPERATURE,
                RadarSignalKind.ELEVATED_RHR,
                RadarSignalKind.SUPPRESSED_HRV,
                RadarSignalKind.ELEVATED_RESPIRATORY_RATE,
            ),
            radar.signals.map { it.kind }.toSet(),
        )
    }

    @Test
    fun `resting HR baseline uses daily 15th percentile and excludes today`() {
        val samples = mutableListOf<TimestampedValue>()
        for (d in 1..4) {
            val day = todayStart - d * dayMs
            // Daily HR distribution: resting around 55, daytime up to 110
            listOf(54.0, 55.0, 56.0, 72.0, 85.0, 95.0, 110.0).forEachIndexed { idx, bpm ->
                samples += TimestampedValue(day + (idx + 1) * 3_600_000L, bpm)
            }
        }
        // Today's elevated HR must not pollute the baseline
        samples += TimestampedValue(todayStart + 3_600_000L, 95.0)

        val baseline = ReadinessAndRadarEngine.computeRestingHrBaseline(samples, todayStart, tzOffsetMs)
        assertNotNull(baseline)
        assertEquals(55.0, baseline!!, 0.5)
    }
}
