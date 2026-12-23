package com.pulseloop.service

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin physiological analytics for:
 * 1. Personal Skin Temperature Δ°C baseline (30-day rolling daily median, excluding the latest day).
 * 2. Daily Readiness Score (0–100) weighted across RHR, HRV, Skin Temp Δ°C, Sleep, and Activity.
 * 3. Symptom Radar — multi-signal physiological strain detector against personal baselines.
 *
 * Wellness guidance only — never a medical diagnosis. Signals without a personal baseline never
 * trigger false Symptom Radar alerts, and Readiness returns `null` when fewer than 2 signals exist.
 */
object ReadinessAndRadarEngine {

    const val DAY_MS: Long = 86_400_000L
    const val MIN_BASELINE_DAYS: Int = 3
    const val BASELINE_WINDOW_DAYS: Int = 30
    const val TREND_DAYS: Int = 14
    const val MIN_READINESS_CONTRIBUTORS: Int = 2

    private const val MIN_VALID_TEMP_C = 30.0
    private const val MAX_VALID_TEMP_C = 42.0
    private const val MIN_VALID_HR_BPM = 30.0
    private const val MAX_VALID_HR_BPM = 220.0
    private const val MIN_VALID_HRV_MS = 5.0
    private const val MAX_VALID_HRV_MS = 300.0
    private const val MIN_VALID_RESP_BRPM = 6.0
    private const val MAX_VALID_RESP_BRPM = 40.0

    data class TimestampedValue(
        val timestampMs: Long,
        val value: Double,
    )

    data class TempDayPoint(
        val dayStartMs: Long,
        val tempC: Double,
        val deltaC: Double?,
    )

    data class SkinTempBaseline(
        val latestTempC: Double?,
        val baselineC: Double?,
        /** `latestTempC - baselineC` rounded to 0.1°C; null until >= [MIN_BASELINE_DAYS] prior days exist. */
        val deltaC: Double?,
        val daysInBaseline: Int,
        val trendPoints: List<TempDayPoint>,
    ) {
        val hasBaseline: Boolean get() = baselineC != null && daysInBaseline >= MIN_BASELINE_DAYS
    }

    enum class ReadinessTier {
        OPTIMAL,        // >= 85
        GOOD,           // 70..84
        FAIR,           // 55..69
        PAY_ATTENTION,  // < 55
    }

    enum class ContributorKind {
        RESTING_HR,
        HRV,
        SKIN_TEMP,
        SLEEP,
        ACTIVITY_BALANCE,
    }

    enum class ContributorStatus {
        OPTIMAL,
        GOOD,
        ATTENTION,
    }

    data class ReadinessContributor(
        val kind: ContributorKind,
        val score: Int,
        val status: ContributorStatus,
        val currentValue: Double,
        val baselineValue: Double?,
        val deltaValue: Double?,
    )

    data class ReadinessInputs(
        val restingHr: Double? = null,
        val restingHrBaseline: Double? = null,
        val hrvMs: Double? = null,
        val hrvBaselineMs: Double? = null,
        val tempDeltaC: Double? = null,
        val latestTempC: Double? = null,
        val tempBaselineC: Double? = null,
        val sleepScore: Int? = null,
        val sleepMinutes: Int? = null,
        val previousDaySteps: Int? = null,
        val stepGoal: Int = 8000,
        val respiratoryRateBrpm: Double? = null,
        val respiratoryRateBaselineBrpm: Double? = null,
    )

    data class ReadinessResult(
        val score: Int,
        val tier: ReadinessTier,
        val contributors: List<ReadinessContributor>,
    )

    enum class RadarLevel {
        NO_SIGNS,
        MINOR_SIGNS,
        MAJOR_SIGNS,
    }

    enum class RadarSeverity {
        MODERATE,
        STRONG,
    }

    enum class RadarSignalKind {
        ELEVATED_TEMPERATURE,
        ELEVATED_RHR,
        SUPPRESSED_HRV,
        ELEVATED_RESPIRATORY_RATE,
    }

    data class RadarSignal(
        val kind: RadarSignalKind,
        val severity: RadarSeverity,
        /** Signed delta (°C, bpm, % drop as negative/positive, or br/min). */
        val deltaValue: Double,
        val currentValue: Double,
        val baselineValue: Double,
    )

    data class SymptomRadarResult(
        val level: RadarLevel,
        val signals: List<RadarSignal>,
        val evaluatedSignalCount: Int,
    ) {
        val hasBaseline: Boolean get() = evaluatedSignalCount > 0
    }

    // ─────────────────────────── Skin Temp Δ°C ───────────────────────────

    fun computeSkinTempBaseline(
        samples: List<TimestampedValue>,
        todayStartMs: Long,
        tzOffsetMs: Long,
    ): SkinTempBaseline? {
        val valid = samples.filter { it.value in MIN_VALID_TEMP_C..MAX_VALID_TEMP_C }
        if (valid.isEmpty()) return null

        val byDay = valid.groupBy { localDayStart(it.timestampMs, tzOffsetMs) }
        val dailyMedians: Map<Long, Double> = byDay.mapValues { (dayStart, daySamples) ->
            // Prefer overnight/morning readings (local 00:00–09:59) when available, since
            // peripheral finger temp is most stable under steady resting/sleep conditions.
            val overnight = daySamples.filter { s ->
                val hour = ((s.timestampMs - dayStart) / 3_600_000L).toInt()
                hour in 0..9
            }
            val chosen = if (overnight.isNotEmpty()) overnight else daySamples
            median(chosen.map { it.value })!!
        }

        val sortedDays = dailyMedians.keys.sorted()
        val latestEligibleDay = sortedDays.lastOrNull { it >= todayStartMs - DAY_MS && it <= todayStartMs }
        val latestTemp = latestEligibleDay?.let { dailyMedians[it] }

        val cutoffDay = latestEligibleDay ?: todayStartMs
        val windowStart = cutoffDay - BASELINE_WINDOW_DAYS * DAY_MS
        val priorDayMedians = sortedDays
            .filter { it in windowStart until cutoffDay }
            .mapNotNull { dailyMedians[it] }

        val baseline = if (priorDayMedians.size >= MIN_BASELINE_DAYS) {
            median(priorDayMedians)
        } else {
            null
        }

        val delta = if (latestTemp != null && baseline != null) {
            round1(latestTemp - baseline)
        } else {
            null
        }

        val trend = sortedDays.takeLast(TREND_DAYS).map { day ->
            val t = dailyMedians.getValue(day)
            TempDayPoint(
                dayStartMs = day,
                tempC = round2(t),
                deltaC = baseline?.let { round1(t - it) },
            )
        }

        return SkinTempBaseline(
            latestTempC = latestTemp?.let(::round2),
            baselineC = baseline?.let(::round2),
            deltaC = delta,
            daysInBaseline = priorDayMedians.size,
            trendPoints = trend,
        )
    }

    // ─────────────────────────── Metric Baselines ───────────────────────────

    /**
     * Computes a rolling 30-day personal baseline (excluding [todayStartMs]) for HR (daily 15th
     * percentile = resting HR), HRV (daily median), or Respiratory Rate (daily median).
     */
    fun computeDailyMetricBaseline(
        samples: List<TimestampedValue>,
        todayStartMs: Long,
        tzOffsetMs: Long,
        minValid: Double,
        maxValid: Double,
        useLowPercentile: Boolean = false,
    ): Double? {
        val windowStart = todayStartMs - BASELINE_WINDOW_DAYS * DAY_MS
        val byDay = samples
            .filter { it.value in minValid..maxValid }
            .groupBy { localDayStart(it.timestampMs, tzOffsetMs) }
            .filterKeys { it in windowStart until todayStartMs }

        if (byDay.size < MIN_BASELINE_DAYS) return null

        val dailyStats = byDay.values.mapNotNull { daySamples ->
            val values = daySamples.map { it.value }.sorted()
            if (useLowPercentile) percentile(values, 0.15) else medianSorted(values)
        }
        return if (dailyStats.size >= MIN_BASELINE_DAYS) median(dailyStats) else null
    }

    fun computeRestingHrBaseline(
        hrSamples: List<TimestampedValue>,
        todayStartMs: Long,
        tzOffsetMs: Long,
    ): Double? = computeDailyMetricBaseline(
        samples = hrSamples,
        todayStartMs = todayStartMs,
        tzOffsetMs = tzOffsetMs,
        minValid = MIN_VALID_HR_BPM,
        maxValid = MAX_VALID_HR_BPM,
        useLowPercentile = true,
    )

    fun computeHrvBaseline(
        hrvSamples: List<TimestampedValue>,
        todayStartMs: Long,
        tzOffsetMs: Long,
    ): Double? = computeDailyMetricBaseline(
        samples = hrvSamples,
        todayStartMs = todayStartMs,
        tzOffsetMs = tzOffsetMs,
        minValid = MIN_VALID_HRV_MS,
        maxValid = MAX_VALID_HRV_MS,
        useLowPercentile = false,
    )

    fun computeRespiratoryBaseline(
        respSamples: List<TimestampedValue>,
        todayStartMs: Long,
        tzOffsetMs: Long,
    ): Double? = computeDailyMetricBaseline(
        samples = respSamples,
        todayStartMs = todayStartMs,
        tzOffsetMs = tzOffsetMs,
        minValid = MIN_VALID_RESP_BRPM,
        maxValid = MAX_VALID_RESP_BRPM,
        useLowPercentile = false,
    )

    // ─────────────────────────── Readiness Score ───────────────────────────

    fun computeReadiness(inputs: ReadinessInputs): ReadinessResult? {
        val weighted = mutableListOf<Pair<Double, ReadinessContributor>>()

        // 1. Resting Heart Rate (weight 0.25)
        inputs.restingHr?.takeIf { it in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM }?.let { rhr ->
            val base = inputs.restingHrBaseline?.takeIf { it in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM }
            val delta = base?.let { round1(rhr - it) }
            val s = if (delta != null) scoreRhrDelta(delta) else scoreRhrColdStart(rhr)
            weighted += 0.25 to ReadinessContributor(
                kind = ContributorKind.RESTING_HR,
                score = s,
                status = statusFor(s),
                currentValue = round1(rhr),
                baselineValue = base?.let(::round1),
                deltaValue = delta,
            )
        }

        // 2. Heart Rate Variability (weight 0.25)
        inputs.hrvMs?.takeIf { it in MIN_VALID_HRV_MS..MAX_VALID_HRV_MS }?.let { hrv ->
            val base = inputs.hrvBaselineMs?.takeIf { it in MIN_VALID_HRV_MS..MAX_VALID_HRV_MS }
            val delta = base?.let { round1(hrv - it) }
            val s = if (base != null) scoreHrvRatio(hrv / base) else scoreHrvColdStart(hrv)
            weighted += 0.25 to ReadinessContributor(
                kind = ContributorKind.HRV,
                score = s,
                status = statusFor(s),
                currentValue = round1(hrv),
                baselineValue = base?.let(::round1),
                deltaValue = delta,
            )
        }

        // 3. Skin Temperature Δ°C (weight 0.20)
        inputs.tempDeltaC?.let { deltaC ->
            val s = scoreTempDelta(deltaC)
            weighted += 0.20 to ReadinessContributor(
                kind = ContributorKind.SKIN_TEMP,
                score = s,
                status = statusFor(s),
                currentValue = inputs.latestTempC ?: deltaC,
                baselineValue = inputs.tempBaselineC,
                deltaValue = round1(deltaC),
            )
        }

        // 4. Sleep Quality / Duration (weight 0.20)
        val resolvedSleepScore: Int? = inputs.sleepScore?.coerceIn(0, 100)
            ?: inputs.sleepMinutes?.takeIf { it > 0 }?.let { mins ->
                ((mins / 480.0) * 100.0).roundToInt().coerceIn(20, 100)
            }
        resolvedSleepScore?.let { s ->
            weighted += 0.20 to ReadinessContributor(
                kind = ContributorKind.SLEEP,
                score = s,
                status = statusFor(s),
                currentValue = (inputs.sleepMinutes ?: s).toDouble(),
                baselineValue = if (inputs.sleepMinutes != null) 480.0 else null,
                deltaValue = inputs.sleepMinutes?.let { (it - 480).toDouble() },
            )
        }

        // 5. Previous-Day Activity Balance (weight 0.10)
        val steps = inputs.previousDaySteps
        if (steps != null && steps >= 0 && inputs.stepGoal > 0) {
            val ratio = steps.toDouble() / inputs.stepGoal.toDouble()
            val s = scoreActivityRatio(ratio)
            weighted += 0.10 to ReadinessContributor(
                kind = ContributorKind.ACTIVITY_BALANCE,
                score = s,
                status = statusFor(s),
                currentValue = steps.toDouble(),
                baselineValue = inputs.stepGoal.toDouble(),
                deltaValue = (steps - inputs.stepGoal).toDouble(),
            )
        }

        if (weighted.size < MIN_READINESS_CONTRIBUTORS) return null

        val weightSum = weighted.sumOf { it.first }
        val total = (weighted.sumOf { (w, c) -> w * c.score } / weightSum)
            .roundToInt()
            .coerceIn(0, 100)

        val tier = when {
            total >= 85 -> ReadinessTier.OPTIMAL
            total >= 70 -> ReadinessTier.GOOD
            total >= 55 -> ReadinessTier.FAIR
            else -> ReadinessTier.PAY_ATTENTION
        }

        return ReadinessResult(
            score = total,
            tier = tier,
            contributors = weighted.map { it.second },
        )
    }

    // ─────────────────────────── Symptom Radar ───────────────────────────

    fun computeSymptomRadar(inputs: ReadinessInputs): SymptomRadarResult {
        val signals = mutableListOf<RadarSignal>()
        var evaluated = 0

        // 1. Skin Temperature elevation vs personal baseline
        if (inputs.tempDeltaC != null && inputs.tempBaselineC != null && inputs.latestTempC != null) {
            evaluated++
            val delta = round1(inputs.tempDeltaC)
            when {
                delta >= 0.7 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_TEMPERATURE,
                    severity = RadarSeverity.STRONG,
                    deltaValue = delta,
                    currentValue = round2(inputs.latestTempC),
                    baselineValue = round2(inputs.tempBaselineC),
                )
                delta >= 0.4 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_TEMPERATURE,
                    severity = RadarSeverity.MODERATE,
                    deltaValue = delta,
                    currentValue = round2(inputs.latestTempC),
                    baselineValue = round2(inputs.tempBaselineC),
                )
            }
        }

        // 2. Resting HR elevation vs personal baseline
        if (inputs.restingHr != null && inputs.restingHrBaseline != null &&
            inputs.restingHr in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM &&
            inputs.restingHrBaseline in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM
        ) {
            evaluated++
            val delta = round1(inputs.restingHr - inputs.restingHrBaseline)
            when {
                delta >= 7.0 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_RHR,
                    severity = RadarSeverity.STRONG,
                    deltaValue = delta,
                    currentValue = round1(inputs.restingHr),
                    baselineValue = round1(inputs.restingHrBaseline),
                )
                delta >= 4.0 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_RHR,
                    severity = RadarSeverity.MODERATE,
                    deltaValue = delta,
                    currentValue = round1(inputs.restingHr),
                    baselineValue = round1(inputs.restingHrBaseline),
                )
            }
        }

        // 3. HRV suppression vs personal baseline
        if (inputs.hrvMs != null && inputs.hrvBaselineMs != null &&
            inputs.hrvMs in MIN_VALID_HRV_MS..MAX_VALID_HRV_MS &&
            inputs.hrvBaselineMs in MIN_VALID_HRV_MS..MAX_VALID_HRV_MS
        ) {
            evaluated++
            val dropPct = round1(((inputs.hrvBaselineMs - inputs.hrvMs) / inputs.hrvBaselineMs) * 100.0)
            when {
                dropPct >= 25.0 -> signals += RadarSignal(
                    kind = RadarSignalKind.SUPPRESSED_HRV,
                    severity = RadarSeverity.STRONG,
                    deltaValue = -dropPct,
                    currentValue = round1(inputs.hrvMs),
                    baselineValue = round1(inputs.hrvBaselineMs),
                )
                dropPct >= 15.0 -> signals += RadarSignal(
                    kind = RadarSignalKind.SUPPRESSED_HRV,
                    severity = RadarSeverity.MODERATE,
                    deltaValue = -dropPct,
                    currentValue = round1(inputs.hrvMs),
                    baselineValue = round1(inputs.hrvBaselineMs),
                )
            }
        }

        // 4. Respiratory Rate elevation vs personal baseline
        if (inputs.respiratoryRateBrpm != null && inputs.respiratoryRateBaselineBrpm != null &&
            inputs.respiratoryRateBrpm in MIN_VALID_RESP_BRPM..MAX_VALID_RESP_BRPM &&
            inputs.respiratoryRateBaselineBrpm in MIN_VALID_RESP_BRPM..MAX_VALID_RESP_BRPM
        ) {
            evaluated++
            val delta = round1(inputs.respiratoryRateBrpm - inputs.respiratoryRateBaselineBrpm)
            when {
                delta >= 2.5 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_RESPIRATORY_RATE,
                    severity = RadarSeverity.STRONG,
                    deltaValue = delta,
                    currentValue = round1(inputs.respiratoryRateBrpm),
                    baselineValue = round1(inputs.respiratoryRateBaselineBrpm),
                )
                delta >= 1.5 -> signals += RadarSignal(
                    kind = RadarSignalKind.ELEVATED_RESPIRATORY_RATE,
                    severity = RadarSeverity.MODERATE,
                    deltaValue = delta,
                    currentValue = round1(inputs.respiratoryRateBrpm),
                    baselineValue = round1(inputs.respiratoryRateBaselineBrpm),
                )
            }
        }

        val strongCount = signals.count { it.severity == RadarSeverity.STRONG }
        val moderateCount = signals.count { it.severity == RadarSeverity.MODERATE }

        val level = when {
            strongCount >= 2 || (strongCount == 1 && moderateCount >= 2) -> RadarLevel.MAJOR_SIGNS
            strongCount >= 1 || moderateCount >= 2 -> RadarLevel.MINOR_SIGNS
            else -> RadarLevel.NO_SIGNS
        }

        return SymptomRadarResult(
            level = level,
            signals = signals,
            evaluatedSignalCount = evaluated,
        )
    }

    // ─────────────────────────── Scoring curves ───────────────────────────

    private fun scoreRhrDelta(delta: Double): Int = when {
        delta < -8.0 -> 85
        delta <= 0.0 -> lerp(delta, -8.0, 0.0, 92.0, 97.0).roundToInt().coerceIn(85, 100)
        delta <= 3.0 -> lerp(delta, 0.0, 3.0, 95.0, 82.0).roundToInt()
        delta <= 6.0 -> lerp(delta, 3.0, 6.0, 82.0, 62.0).roundToInt()
        delta <= 10.0 -> lerp(delta, 6.0, 10.0, 62.0, 35.0).roundToInt()
        else -> max(20.0, 35.0 - (delta - 10.0) * 3.0).roundToInt()
    }

    private fun scoreRhrColdStart(rhr: Double): Int = when {
        rhr < 45.0 -> 82
        rhr <= 64.0 -> 90
        rhr <= 76.0 -> lerp(rhr, 64.0, 76.0, 90.0, 72.0).roundToInt()
        else -> max(45.0, 72.0 - (rhr - 76.0) * 1.5).roundToInt()
    }

    private fun scoreHrvRatio(ratio: Double): Int = when {
        ratio >= 1.10 -> 98
        ratio >= 1.00 -> lerp(ratio, 1.00, 1.10, 93.0, 98.0).roundToInt()
        ratio >= 0.88 -> lerp(ratio, 0.88, 1.00, 80.0, 93.0).roundToInt()
        ratio >= 0.75 -> lerp(ratio, 0.75, 0.88, 60.0, 80.0).roundToInt()
        ratio >= 0.60 -> lerp(ratio, 0.60, 0.75, 38.0, 60.0).roundToInt()
        else -> max(20.0, 38.0 - (0.60 - ratio) * 55.0).roundToInt()
    }

    private fun scoreHrvColdStart(hrv: Double): Int = when {
        hrv >= 55.0 -> 92
        hrv >= 35.0 -> lerp(hrv, 35.0, 55.0, 78.0, 92.0).roundToInt()
        hrv >= 20.0 -> lerp(hrv, 20.0, 35.0, 62.0, 78.0).roundToInt()
        else -> max(40.0, 62.0 - (20.0 - hrv) * 1.5).roundToInt()
    }

    private fun scoreTempDelta(deltaC: Double): Int = if (deltaC >= 0.0) {
        when {
            deltaC <= 0.2 -> 96
            deltaC <= 0.4 -> lerp(deltaC, 0.2, 0.4, 96.0, 80.0).roundToInt()
            deltaC <= 0.7 -> lerp(deltaC, 0.4, 0.7, 80.0, 55.0).roundToInt()
            deltaC <= 1.2 -> lerp(deltaC, 0.7, 1.2, 55.0, 25.0).roundToInt()
            else -> 20
        }
    } else {
        val mag = abs(deltaC)
        when {
            mag <= 0.3 -> 94
            mag <= 0.8 -> lerp(mag, 0.3, 0.8, 94.0, 76.0).roundToInt()
            else -> max(55.0, 76.0 - (mag - 0.8) * 15.0).roundToInt()
        }
    }

    private fun scoreActivityRatio(ratio: Double): Int = when {
        ratio < 0.25 -> 74
        ratio < 0.60 -> lerp(ratio, 0.25, 0.60, 74.0, 86.0).roundToInt()
        ratio <= 1.35 -> 92
        ratio <= 1.80 -> lerp(ratio, 1.35, 1.80, 92.0, 72.0).roundToInt()
        else -> max(55.0, 72.0 - (ratio - 1.80) * 18.0).roundToInt()
    }

    private fun statusFor(score: Int): ContributorStatus = when {
        score >= 82 -> ContributorStatus.OPTIMAL
        score >= 65 -> ContributorStatus.GOOD
        else -> ContributorStatus.ATTENTION
    }

    // ─────────────────────────── Math utilities ───────────────────────────

    fun localDayStart(timestampMs: Long, tzOffsetMs: Long): Long =
        Math.floorDiv(timestampMs + tzOffsetMs, DAY_MS) * DAY_MS - tzOffsetMs

    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        return medianSorted(values.sorted())
    }

    private fun medianSorted(sorted: List<Double>): Double? {
        val n = sorted.size
        if (n == 0) return null
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    }

    private fun percentile(sorted: List<Double>, p: Double): Double? {
        if (sorted.isEmpty()) return null
        val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun lerp(x: Double, x0: Double, x1: Double, y0: Double, y1: Double): Double {
        if (x1 == x0) return y0
        val t = min(1.0, max(0.0, (x - x0) / (x1 - x0)))
        return y0 + t * (y1 - y0)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
