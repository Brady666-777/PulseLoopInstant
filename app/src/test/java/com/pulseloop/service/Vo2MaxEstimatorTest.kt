package com.pulseloop.service

import com.pulseloop.service.Vo2MaxEstimator.FitnessTier
import com.pulseloop.service.Vo2MaxEstimator.Method
import com.pulseloop.service.Vo2MaxEstimator.WorkoutSample
import org.junit.Assert.*
import org.junit.Test

class Vo2MaxEstimatorTest {

    @Test
    fun `running workout pace and HR yields realistic ACSM VO2max`() {
        // 30-year-old runner: 5 km in 25 min (200 m/min), avg HR 155 bpm, RHR 55 bpm, HRmax 187 bpm
        // VO2_work = 0.2*200 + 3.5 = 43.5; %HRR = (155-55)/(187-55) = 0.7576; VO2max ≈ 3.5 + 40/0.7576 = 56.3
        val result = Vo2MaxEstimator.estimate(
            ageYears = 30,
            sex = "male",
            restingHrBpm = 55.0,
            workouts = listOf(
                WorkoutSample(
                    type = "running",
                    activeMinutes = 25.0,
                    distanceMeters = 5000.0,
                    avgHeartRate = 155.0,
                ),
            ),
        )
        assertNotNull(result)
        assertEquals(Method.WORKOUT_PACE_HR, result!!.method)
        assertEquals(1, result.qualifyingWorkouts)
        assertEquals(56.3, result.vo2Max, 1.0)
        assertEquals(FitnessTier.SUPERIOR, result.tier)
        assertFalse(result.usesDefaultAge)
    }

    @Test
    fun `falls back to Uth-Sorensen RHR ratio when no qualifying workouts exist`() {
        // Age 35 -> HRmax = 183.5; RHR = 60 -> 15 * 183.5 / 60 = 45.9
        val result = Vo2MaxEstimator.estimate(
            ageYears = 35,
            sex = "male",
            restingHrBpm = 60.0,
            workouts = listOf(
                // Too short (< 10 min) -> ignored
                WorkoutSample("running", activeMinutes = 5.0, distanceMeters = 900.0, avgHeartRate = 150.0),
            ),
        )
        assertNotNull(result)
        assertEquals(Method.RESTING_HR_RATIO, result!!.method)
        assertEquals(45.9, result.vo2Max, 0.2)
        assertEquals(FitnessTier.EXCELLENT, result.tier)
    }

    @Test
    fun `ring-reported VO2max takes precedence over resting HR fallback`() {
        val result = Vo2MaxEstimator.estimate(
            ageYears = 32,
            sex = "female",
            restingHrBpm = 62.0,
            ringReportedVo2Max = 41.5,
        )
        assertNotNull(result)
        assertEquals(Method.RING_REPORTED, result!!.method)
        assertEquals(41.5, result.vo2Max, 0.1)
        assertEquals(FitnessTier.EXCELLENT, result.tier)
    }

    @Test
    fun `returns null when neither workouts, ring VO2max, nor RHR are present`() {
        assertNull(Vo2MaxEstimator.estimate(ageYears = 30))
    }
}
