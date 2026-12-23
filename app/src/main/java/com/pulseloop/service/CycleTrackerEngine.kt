package com.pulseloop.service

import kotlin.math.roundToInt

/**
 * Pure-Kotlin Menstrual Cycle & Basal Body Temperature (BBT) Thermal Shift Tracker.
 *
 * Combines user-logged period start dates with overnight skin temperature trends using the
 * symptothermal 3-over-6 rule (+0.2°C sustained shift for 3 consecutive days above the prior
 * 6-day coverline) to estimate ovulation confirmation, current cycle phase, fertile window,
 * and next period date.
 *
 * Wellness & cycle awareness only — NOT intended for contraception or clinical fertility use.
 */
object CycleTrackerEngine {

    const val DEFAULT_CYCLE_LENGTH_DAYS = 28
    const val DEFAULT_PERIOD_LENGTH_DAYS = 5
    const val LUTEAL_LENGTH_DAYS = 14
    const val MIN_VALID_CYCLE_DAYS = 21
    const val MAX_VALID_CYCLE_DAYS = 45
    const val THERMAL_SHIFT_MIN_DELTA_C = 0.20

    enum class CyclePhase {
        MENSTRUAL,
        FOLLICULAR,
        FERTILE_WINDOW,
        OVULATION,
        LUTEAL,
    }

    data class DailyTemp(
        val epochDay: Long,
        val tempC: Double,
    )

    data class BbtShift(
        val shiftStartEpochDay: Long,
        val estimatedOvulationEpochDay: Long,
        val coverlineC: Double,
        val avgRiseC: Double,
    )

    data class CycleStatus(
        val cycleDay: Int,
        val phase: CyclePhase,
        val estimatedCycleLengthDays: Int,
        val lastPeriodStartEpochDay: Long,
        val predictedOvulationEpochDay: Long,
        val fertileWindowStartEpochDay: Long,
        val fertileWindowEndEpochDay: Long,
        val predictedNextPeriodEpochDay: Long,
        val daysUntilNextPeriod: Int,
        val bbtShift: BbtShift? = null,
    ) {
        val ovulationConfirmedByBbt: Boolean get() = bbtShift != null
    }

    fun analyze(
        periodStartEpochDays: List<Long>,
        dailyTemps: List<DailyTemp>,
        todayEpochDay: Long,
        defaultCycleLengthDays: Int = DEFAULT_CYCLE_LENGTH_DAYS,
        periodLengthDays: Int = DEFAULT_PERIOD_LENGTH_DAYS,
    ): CycleStatus? {
        val starts = periodStartEpochDays
            .filter { it <= todayEpochDay }
            .distinct()
            .sorted()
        if (starts.isEmpty()) return null

        val lastStart = starts.last()
        val cycleDay = (todayEpochDay - lastStart + 1L).toInt()
        if (cycleDay < 1 || cycleDay > 90) return null

        // Learn personal cycle length from valid historical intervals (21..45 days)
        val intervals = mutableListOf<Int>()
        for (i in 1 until starts.size) {
            val diff = (starts[i] - starts[i - 1]).toInt()
            if (diff in MIN_VALID_CYCLE_DAYS..MAX_VALID_CYCLE_DAYS) {
                intervals.add(diff)
            }
        }
        val cycleLength = if (intervals.isNotEmpty()) {
            intervals.sort()
            intervals[intervals.size / 2]
        } else {
            defaultCycleLengthDays.coerceIn(MIN_VALID_CYCLE_DAYS, MAX_VALID_CYCLE_DAYS)
        }

        // Detect BBT 3-over-6 thermal shift within the current cycle (starting from cycle day 8+)
        val cycleTemps = dailyTemps
            .filter { it.epochDay in lastStart..todayEpochDay && it.tempC in 30.0..42.0 }
            .sortedBy { it.epochDay }
        val bbtShift = detectThermalShift(cycleTemps, lastStart)

        val ovulationDay = bbtShift?.estimatedOvulationEpochDay
            ?: (lastStart + (cycleLength - LUTEAL_LENGTH_DAYS).coerceAtLeast(periodLengthDays + 2))
        val fertileStart = ovulationDay - 5L
        val fertileEnd = ovulationDay + 1L
        val nextPeriod = if (bbtShift != null) {
            ovulationDay + LUTEAL_LENGTH_DAYS
        } else {
            lastStart + cycleLength
        }

        val phase = when {
            cycleDay <= periodLengthDays.coerceIn(2, 10) -> CyclePhase.MENSTRUAL
            bbtShift != null && todayEpochDay >= bbtShift.shiftStartEpochDay -> CyclePhase.LUTEAL
            todayEpochDay == ovulationDay -> CyclePhase.OVULATION
            todayEpochDay in fertileStart..fertileEnd -> CyclePhase.FERTILE_WINDOW
            todayEpochDay > fertileEnd -> CyclePhase.LUTEAL
            else -> CyclePhase.FOLLICULAR
        }

        return CycleStatus(
            cycleDay = cycleDay,
            phase = phase,
            estimatedCycleLengthDays = cycleLength,
            lastPeriodStartEpochDay = lastStart,
            predictedOvulationEpochDay = ovulationDay,
            fertileWindowStartEpochDay = fertileStart,
            fertileWindowEndEpochDay = fertileEnd,
            predictedNextPeriodEpochDay = nextPeriod,
            daysUntilNextPeriod = (nextPeriod - todayEpochDay).toInt(),
            bbtShift = bbtShift,
        )
    }

    /**
     * Symptothermal 3-over-6 detection: finds the earliest run of 3 consecutive recorded days
     * (from cycle day 9 onward, spanning <= 4 calendar days) whose temperatures are all at least
     * +0.20°C above the coverline (75th percentile / max of the preceding 6 follicular days).
     */
    internal fun detectThermalShift(
        sortedCycleTemps: List<DailyTemp>,
        cycleStartEpochDay: Long,
    ): BbtShift? {
        if (sortedCycleTemps.size < 9) return null

        for (i in 6..(sortedCycleTemps.size - 3)) {
            val d0 = sortedCycleTemps[i]
            val d1 = sortedCycleTemps[i + 1]
            val d2 = sortedCycleTemps[i + 2]

            // Must occur on cycle day >= 9 and the 3 high readings must be within a tight 4-day window
            if (d0.epochDay - cycleStartEpochDay < 8L) continue
            if (d2.epochDay - d0.epochDay > 4L) continue

            val prev6 = sortedCycleTemps.subList(i - 6, i).map { it.tempC }.sorted()
            val coverline = prev6[4] // 5th of 6 sorted (~80th pct; robust to 1 stray warm night)
            val threshold = coverline + THERMAL_SHIFT_MIN_DELTA_C

            if (d0.tempC >= threshold && d1.tempC >= threshold && d2.tempC >= threshold) {
                val avgHigh = (d0.tempC + d1.tempC + d2.tempC) / 3.0
                return BbtShift(
                    shiftStartEpochDay = d0.epochDay,
                    estimatedOvulationEpochDay = d0.epochDay - 1L,
                    coverlineC = round2(coverline),
                    avgRiseC = round2(avgHigh - coverline),
                )
            }
        }
        return null
    }

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
