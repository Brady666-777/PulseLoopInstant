package com.pulseloop.service

import com.pulseloop.service.ReadinessAndRadarEngine.TimestampedValue
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin overnight Sleep Breathing Stability & Oxygen Desaturation Index (ODI-3 / ODI-4)
 * analyzer over a sleep session's SpO₂ (and optional Respiratory Rate) series.
 *
 * Wellness screening trend only — not a polysomnography or sleep apnea diagnosis.
 */
object SleepBreathingAnalyzer {

    const val MIN_OVERNIGHT_SPO2_SAMPLES = 3
    private const val WINDOW_MARGIN_MS = 15 * 60_000L
    private const val BASELINE_LOOKBACK_MS = 60 * 60_000L
    private const val EVENT_GAP_RESET_MS = 30 * 60_000L

    enum class BreathingStabilityTier {
        OPTIMAL,
        MILD_VARIATION,
        ELEVATED_VARIATION,
    }

    data class SleepBreathingReport(
        val tier: BreathingStabilityTier,
        val spo2SampleCount: Int,
        val avgSpo2Percent: Double,
        val minSpo2Percent: Double,
        val dip3Count: Int,
        val dip4Count: Int,
        val odi3PerHour: Double,
        val odi4PerHour: Double,
        val pctSamplesBelow94: Double,
        val pctSamplesBelow90: Double,
        val avgRespBrpm: Double? = null,
        val respStdBrpm: Double? = null,
    )

    fun analyze(
        sleepStartMs: Long,
        sleepEndMs: Long,
        asleepMinutes: Int,
        spo2Samples: List<TimestampedValue>,
        respSamples: List<TimestampedValue> = emptyList(),
    ): SleepBreathingReport? {
        if (sleepEndMs <= sleepStartMs) return null

        val lo = sleepStartMs - WINDOW_MARGIN_MS
        val hi = sleepEndMs + WINDOW_MARGIN_MS
        val nightSpo2 = spo2Samples
            .filter { it.timestampMs in lo..hi && it.value in 70.0..100.0 }
            .sortedBy { it.timestampMs }

        if (nightSpo2.size < MIN_OVERNIGHT_SPO2_SAMPLES) return null

        val values = nightSpo2.map { it.value }
        val sortedVals = values.sorted()
        val nightP75 = sortedVals[((sortedVals.size - 1) * 0.75).roundToInt().coerceIn(0, sortedVals.lastIndex)]
        val avgSpo2 = values.sum() / values.size
        val minSpo2 = sortedVals.first()
        val below94 = values.count { it < 94.0 } * 100.0 / values.size
        val below90 = values.count { it < 90.0 } * 100.0 / values.size

        var dip3Count = 0
        var dip4Count = 0
        var inDip3 = false
        var inDip4 = false

        for (i in nightSpo2.indices) {
            val cur = nightSpo2[i]
            if (i > 0 && cur.timestampMs - nightSpo2[i - 1].timestampMs > EVENT_GAP_RESET_MS) {
                inDip3 = false
                inDip4 = false
            }

            // Rolling prior-hour baseline (75th percentile of prior readings, or nightP75 on sample 0)
            val prior = ArrayList<Double>()
            for (j in i - 1 downTo 0) {
                if (cur.timestampMs - nightSpo2[j].timestampMs > BASELINE_LOOKBACK_MS) break
                prior.add(nightSpo2[j].value)
            }
            val baseline = if (prior.isNotEmpty()) {
                prior.sort()
                val idx = ((prior.size - 1) * 0.75).roundToInt().coerceIn(0, prior.lastIndex)
                max(prior[idx], nightP75 - 1.0)
            } else {
                nightP75
            }

            val drop = baseline - cur.value
            if (!inDip3 && drop >= 3.0) {
                dip3Count++
                inDip3 = true
            } else if (inDip3 && drop < 1.5) {
                inDip3 = false
            }

            if (!inDip4 && drop >= 4.0) {
                dip4Count++
                inDip4 = true
            } else if (inDip4 && drop < 2.0) {
                inDip4 = false
            }
        }

        val spanHours = (sleepEndMs - sleepStartMs) / 3_600_000.0
        val sleepHours = max(1.0, if (asleepMinutes > 0) asleepMinutes / 60.0 else spanHours)
        val odi3 = round1(dip3Count / sleepHours)
        val odi4 = round1(dip4Count / sleepHours)

        // Optional overnight respiratory rate stability
        val nightResp = respSamples
            .filter { it.timestampMs in lo..hi && it.value in 6.0..40.0 }
            .map { it.value }
        val avgResp = if (nightResp.isNotEmpty()) round1(nightResp.sum() / nightResp.size) else null
        val respStd = if (nightResp.size >= 3) {
            val m = nightResp.sum() / nightResp.size
            val v = nightResp.sumOf { (it - m) * (it - m) } / (nightResp.size - 1)
            round1(sqrt(v))
        } else null

        val tier = when {
            odi3 >= 15.0 || minSpo2 < 88.0 || below90 >= 10.0 -> BreathingStabilityTier.ELEVATED_VARIATION
            odi3 >= 5.0 || minSpo2 < 92.0 || dip3Count >= 3 -> BreathingStabilityTier.MILD_VARIATION
            else -> BreathingStabilityTier.OPTIMAL
        }

        return SleepBreathingReport(
            tier = tier,
            spo2SampleCount = nightSpo2.size,
            avgSpo2Percent = round1(avgSpo2),
            minSpo2Percent = round1(minSpo2),
            dip3Count = dip3Count,
            dip4Count = dip4Count,
            odi3PerHour = odi3,
            odi4PerHour = odi4,
            pctSamplesBelow94 = round1(below94),
            pctSamplesBelow90 = round1(below90),
            avgRespBrpm = avgResp,
            respStdBrpm = respStd,
        )
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
}
