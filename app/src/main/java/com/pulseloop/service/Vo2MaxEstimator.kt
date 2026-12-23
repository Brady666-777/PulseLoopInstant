package com.pulseloop.service

import kotlin.math.roundToInt

/**
 * Pure-Kotlin Cardio Fitness (VO₂ Max) Estimator.
 *
 * Hierarchy of evidence:
 *  1. [Method.WORKOUT_PACE_HR]: Submaximal ACSM metabolic speed equation scaled by %HRR
 *     (`Tanaka HRmax = 208 - 0.7 * age`) across qualifying running/brisk-walking workouts
 *     (`>= 10 min`, `>= 1000 m`, valid avg HR).
 *  2. [Method.RING_REPORTED]: Latest VO₂ Max synced directly from the ring (`MeasurementKind.VO2MAX`).
 *  3. [Method.RESTING_HR_RATIO]: Uth–Sørensen non-exercise estimate (`15.0 * HRmax / RHR`)
 *     when resting HR is available (wellness baseline estimate).
 */
object Vo2MaxEstimator {

    const val DEFAULT_AGE_YEARS = 35
    const val MIN_WORKOUT_MINUTES = 10.0
    const val MIN_WORKOUT_DISTANCE_M = 1000.0
    private const val MIN_VO2 = 18.0
    private const val MAX_VO2 = 80.0

    enum class Method {
        WORKOUT_PACE_HR,
        RING_REPORTED,
        RESTING_HR_RATIO,
    }

    enum class FitnessTier {
        SUPERIOR,
        EXCELLENT,
        GOOD,
        FAIR,
        LOW,
    }

    data class WorkoutSample(
        val type: String,
        val activeMinutes: Double,
        val distanceMeters: Double,
        val avgHeartRate: Double,
    )

    data class Vo2MaxResult(
        val vo2Max: Double,
        val method: Method,
        val tier: FitnessTier,
        val qualifyingWorkouts: Int = 0,
        val usesDefaultAge: Boolean = false,
    )

    fun estimate(
        ageYears: Int?,
        sex: String? = null,
        restingHrBpm: Double? = null,
        workouts: List<WorkoutSample> = emptyList(),
        ringReportedVo2Max: Double? = null,
    ): Vo2MaxResult? {
        val usesDefaultAge = ageYears == null || ageYears !in 15..95
        val age = if (usesDefaultAge) DEFAULT_AGE_YEARS else ageYears!!
        val maxHr = 208.0 - 0.7 * age
        val rhr = restingHrBpm?.takeIf { it in 35.0..110.0 }

        // 1. Submaximal Workout Pace + HR (ACSM + %HRR)
        val rhrForWorkout = rhr ?: 62.0
        val workoutEstimates = workouts.mapNotNull { w ->
            estimateFromWorkout(w, maxHr = maxHr, restingHr = rhrForWorkout)
        }
        if (workoutEstimates.isNotEmpty()) {
            val med = median(workoutEstimates)!!.coerceIn(MIN_VO2, MAX_VO2)
            return Vo2MaxResult(
                vo2Max = round1(med),
                method = Method.WORKOUT_PACE_HR,
                tier = classifyTier(med, age, sex),
                qualifyingWorkouts = workoutEstimates.size,
                usesDefaultAge = usesDefaultAge,
            )
        }

        // 2. Ring-reported VO2max
        val ringVo2 = ringReportedVo2Max?.takeIf { it in MIN_VO2..MAX_VO2 }
        if (ringVo2 != null) {
            return Vo2MaxResult(
                vo2Max = round1(ringVo2),
                method = Method.RING_REPORTED,
                tier = classifyTier(ringVo2, age, sex),
                usesDefaultAge = usesDefaultAge,
            )
        }

        // 3. Uth–Sørensen RHR ratio (non-exercise resting estimate)
        if (rhr != null) {
            val est = (15.0 * (maxHr / rhr)).coerceIn(MIN_VO2, 72.0)
            return Vo2MaxResult(
                vo2Max = round1(est),
                method = Method.RESTING_HR_RATIO,
                tier = classifyTier(est, age, sex),
                usesDefaultAge = usesDefaultAge,
            )
        }

        return null
    }

    internal fun estimateFromWorkout(
        w: WorkoutSample,
        maxHr: Double,
        restingHr: Double,
    ): Double? {
        if (w.activeMinutes < MIN_WORKOUT_MINUTES || w.distanceMeters < MIN_WORKOUT_DISTANCE_M) return null
        if (w.avgHeartRate < restingHr + 20.0 || w.avgHeartRate > maxHr + 5.0) return null

        val lowerType = w.type.lowercase()
        val isRunOrWalk = lowerType.contains("run") ||
            lowerType.contains("walk") ||
            lowerType.contains("hike") ||
            lowerType.contains("jog") ||
            lowerType.contains("trail")
        if (!isRunOrWalk) return null

        val speedMPerMin = w.distanceMeters / w.activeMinutes
        if (speedMPerMin !in 65.0..380.0) return null

        val isRunning = lowerType.contains("run") || lowerType.contains("jog") || speedMPerMin >= 134.0
        val vo2Work = if (isRunning) {
            0.2 * speedMPerMin + 3.5
        } else {
            0.1 * speedMPerMin + 3.5
        }

        val hrr = maxHr - restingHr
        if (hrr < 30.0) return null
        val pctHrr = ((w.avgHeartRate - restingHr) / hrr).coerceIn(0.35, 0.98)
        val vo2Max = 3.5 + (vo2Work - 3.5) / pctHrr
        return vo2Max.takeIf { it in MIN_VO2..MAX_VO2 }
    }

    /**
     * Simplified ACSM age- and sex-adjusted VO₂ max percentile tiers.
     */
    fun classifyTier(vo2Max: Double, ageYears: Int, sex: String?): FitnessTier {
        val isFemale = sex?.lowercase()?.startsWith("f") == true
        // Baseline "Good" center at age 30: ~43 (M) / ~37 (F), declining ~0.35 mL/kg/min per year.
        val ageShift = (ageYears - 30) * 0.35
        val goodCenter = (if (isFemale) 37.0 else 43.0) - ageShift
        return when {
            vo2Max >= goodCenter + 10.0 -> FitnessTier.SUPERIOR
            vo2Max >= goodCenter + 4.5 -> FitnessTier.EXCELLENT
            vo2Max >= goodCenter - 2.0 -> FitnessTier.GOOD
            vo2Max >= goodCenter - 7.5 -> FitnessTier.FAIR
            else -> FitnessTier.LOW
        }
    }

    private fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else 0.5 * (s[n / 2 - 1] + s[n / 2])
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
}
