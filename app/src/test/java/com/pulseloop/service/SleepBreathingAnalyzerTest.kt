package com.pulseloop.service

import com.pulseloop.service.ReadinessAndRadarEngine.TimestampedValue
import com.pulseloop.service.SleepBreathingAnalyzer.BreathingStabilityTier
import org.junit.Assert.*
import org.junit.Test

class SleepBreathingAnalyzerTest {

    private val startMs = 1_750_000_000_000L
    private val endMs = startMs + 7 * 3_600_000L // 7 hours sleep

    @Test
    fun `returns null when fewer than 3 overnight SpO2 samples exist`() {
        val samples = listOf(
            TimestampedValue(startMs + 30 * 60_000L, 97.0),
            TimestampedValue(startMs + 90 * 60_000L, 96.0),
        )
        assertNull(SleepBreathingAnalyzer.analyze(startMs, endMs, 420, samples))
    }

    @Test
    fun `steady 96-98 percent overnight SpO2 produces OPTIMAL tier and zero ODI`() {
        val samples = (0 until 14).map { i ->
            TimestampedValue(startMs + i * 30 * 60_000L, if (i % 2 == 0) 97.0 else 98.0)
        }
        val resp = listOf(
            TimestampedValue(startMs + 60 * 60_000L, 14.5),
            TimestampedValue(startMs + 180 * 60_000L, 15.0),
            TimestampedValue(startMs + 300 * 60_000L, 14.8),
        )
        val report = SleepBreathingAnalyzer.analyze(startMs, endMs, 420, samples, resp)
        assertNotNull(report)
        assertEquals(BreathingStabilityTier.OPTIMAL, report!!.tier)
        assertEquals(0, report.dip3Count)
        assertEquals(0.0, report.odi3PerHour, 0.01)
        assertEquals(97.0, report.minSpo2Percent, 0.1)
        assertEquals(14.8, report.avgRespBrpm!!, 0.1)
    }

    @Test
    fun `repeated 4 percent desaturations elevate ODI and tier`() {
        // Every 20 minutes: 97 -> 92 (5% dip) -> 97 -> 93 (4% dip) ...
        val samples = mutableListOf<TimestampedValue>()
        var t = startMs + 10 * 60_000L
        repeat(6) {
            samples += TimestampedValue(t, 97.0)
            t += 15 * 60_000L
            samples += TimestampedValue(t, 92.0) // -5% dip (counts for both ODI-3 and ODI-4)
            t += 15 * 60_000L
        }
        val report = SleepBreathingAnalyzer.analyze(startMs, startMs + 3 * 3_600_000L, 180, samples)
        assertNotNull(report)
        assertEquals(6, report!!.dip3Count)
        assertEquals(6, report.dip4Count)
        assertEquals(2.0, report.odi3PerHour, 0.1)
        assertEquals(BreathingStabilityTier.MILD_VARIATION, report.tier)
    }

    @Test
    fun `severe drop below 88 percent flags ELEVATED_VARIATION`() {
        val samples = listOf(
            TimestampedValue(startMs + 20 * 60_000L, 96.0),
            TimestampedValue(startMs + 40 * 60_000L, 86.0),
            TimestampedValue(startMs + 60 * 60_000L, 95.0),
            TimestampedValue(startMs + 80 * 60_000L, 96.0),
        )
        val report = SleepBreathingAnalyzer.analyze(startMs, endMs, 420, samples)
        assertNotNull(report)
        assertEquals(BreathingStabilityTier.ELEVATED_VARIATION, report!!.tier)
        assertEquals(86.0, report.minSpo2Percent, 0.1)
    }
}
