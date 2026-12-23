package com.pulseloop.ring

import com.pulseloop.data.entity.MeasurementEntity
import kotlin.math.round

data class RawPpgSpotSnapshot(
    val hrBpm: Double,
    val rmssdMs: Double?,
    val sdnnMs: Double?,
    val sqi: Double?,
    val totalBeats: Int,
    val pnn50Percent: Double? = null,
    val meanIbiMs: Double? = null,
    val respiratoryRateBrpm: Double? = null,
    val cleanWindowCoverage: Double? = null,
    val cleanSqiWindowCount: Int = 0,
    val totalSqiWindowCount: Int = 0,
)

/**
 * Pure-Kotlin accumulator & settlement helper for the 30s/60s Raw PPG spot measurement.
 *
 * Captures the latest locked, artifact-free (`hasCleanSqi`) DSP metrics during a measurement run
 * so that:
 *  - releasing [RawPpgStreamController.TOKEN_SPOT_MEASURE] (which clears live controller state)
 *    or late hand movement near the end of the sampling window does not lose earlier clean readings;
 *  - stopping before lock-in or with no artifact-free beats produces `null` so unsettled numbers
 *    are never persisted to Room; and
 *  - settled HR and HRV (preferring RMSSD as the primary short-term HRV metric, falling back to
 *    SDNN when RMSSD is unavailable) are mapped to [MeasurementEntity] rows tagged with
 *    [SOURCE_RAW_PPG].
 */
class RawPpgSpotSettler {
    private var lastCleanLocked: RawPpgSpotSnapshot? = null

    fun record(state: RawPpgLiveState) {
        if (!state.isStreaming || !state.isLocked || !state.hasCleanSqi) return
        if (state.totalBeats < 1) return
        val hr = (state.meanHrBpm ?: state.latestHrBpm)?.takeIf { it in VALID_HR_RANGE } ?: return

        val rmssd = state.rmssdMs?.takeIf { it in VALID_HRV_RANGE }
        val sdnn = state.sdnnMs?.takeIf { it in VALID_HRV_RANGE }
        val pnn50 = state.pnn50Percent?.takeIf { it in VALID_PNN50_RANGE }
        val meanIbi = state.meanIbiMs?.takeIf { it in VALID_IBI_RANGE }
        val respRate = state.respiratoryRateBrpm?.takeIf { it in VALID_RESP_RANGE }
            ?: lastCleanLocked?.respiratoryRateBrpm
        val coverage = state.cleanWindowCoverage?.takeIf { it in 0.0..1.0 }
        lastCleanLocked = RawPpgSpotSnapshot(
            hrBpm = hr,
            rmssdMs = rmssd,
            sdnnMs = sdnn,
            sqi = state.sqi,
            totalBeats = state.totalBeats,
            pnn50Percent = pnn50,
            meanIbiMs = meanIbi,
            respiratoryRateBrpm = respRate,
            cleanWindowCoverage = coverage,
            cleanSqiWindowCount = state.cleanSqiWindowCount,
            totalSqiWindowCount = state.totalSqiWindowCount,
        )
    }

    fun settle(finalState: RawPpgLiveState? = null): RawPpgSpotSnapshot? {
        if (finalState != null) {
            record(finalState)
        }
        return lastCleanLocked
    }

    fun reset() {
        lastCleanLocked = null
    }

    companion object {
        const val SPOT_DURATION_SECONDS = 30
        const val EXTENDED_SPOT_DURATION_SECONDS = 60
        const val SOURCE_RAW_PPG = "raw_ppg"
        private val VALID_HR_RANGE = 30.0..240.0
        private val VALID_HRV_RANGE = 1.0..400.0
        private val VALID_PNN50_RANGE = 0.0..100.0
        private val VALID_IBI_RANGE = PpgDspEngine.DEFAULT_MIN_IBI_MS..PpgDspEngine.DEFAULT_MAX_IBI_MS
        private val VALID_RESP_RANGE = 6.0..35.0

        fun buildMeasurementEntities(
            settled: RawPpgSpotSnapshot,
            timestampMillis: Long = System.currentTimeMillis(),
        ): List<MeasurementEntity> {
            val entities = mutableListOf<MeasurementEntity>()
            entities.add(
                MeasurementEntity(
                    kindRaw = MeasurementKind.HEART_RATE.name,
                    value = round1(settled.hrBpm),
                    unit = "bpm",
                    timestamp = timestampMillis,
                    sourceRaw = SOURCE_RAW_PPG,
                    confidenceRaw = "known",
                )
            )
            // Prefer RMSSD as the primary short-term HRV metric; fall back to SDNN when unavailable.
            val hrvMs = settled.rmssdMs ?: settled.sdnnMs
            if (hrvMs != null && hrvMs in VALID_HRV_RANGE) {
                entities.add(
                    MeasurementEntity(
                        kindRaw = MeasurementKind.HRV.name,
                        value = round1(hrvMs),
                        unit = "ms",
                        timestamp = timestampMillis,
                        sourceRaw = SOURCE_RAW_PPG,
                        confidenceRaw = "known",
                    )
                )
            }
            val resp = settled.respiratoryRateBrpm
            if (resp != null && resp in VALID_RESP_RANGE) {
                entities.add(
                    MeasurementEntity(
                        kindRaw = MeasurementKind.RESPIRATORY_RATE.name,
                        value = round1(resp),
                        unit = MeasurementKind.RESPIRATORY_RATE.unit,
                        timestamp = timestampMillis,
                        sourceRaw = SOURCE_RAW_PPG,
                        confidenceRaw = "known",
                    )
                )
            }
            return entities
        }

        private fun round1(value: Double): Double = round(value * 10.0) / 10.0
    }
}

data class RawSpo2SpotSnapshot(
    val spo2Percent: Double,
    val ratioR: Double,
    val sqi: Double?,
    val irPiPercent: Double?,
    val redPiPercent: Double?,
    val calibrationOffsetPercent: Double = 0.0,
    val cleanWindowCoverage: Double? = null,
    val cleanSqiWindowCount: Int = 0,
    val totalSqiWindowCount: Int = 0,
) {
    val isCalibrated: Boolean
        get() = kotlin.math.abs(calibrationOffsetPercent) >= 0.05
}

/**
 * Pure-Kotlin accumulator & settlement helper for the Red + IR Raw PPG optical SpO₂ spot check.
 *
 * Captures the latest locked, artifact-free (`hasCleanSqi`) median SpO₂ estimate from
 * [RawSpo2DspEngine] once at least [MIN_CLEAN_WINDOWS] clean windows have been accumulated, and
 * maps the settled reading to a `SPO2` [MeasurementEntity] tagged with
 * [RawPpgSpotSettler.SOURCE_RAW_PPG].
 */
class RawSpo2SpotSettler {
    private var lastCleanLocked: RawSpo2SpotSnapshot? = null

    fun record(state: RawPpgLiveState) {
        if (state.mode != RawPpgMode.RED_IR) return
        if (!state.isStreaming || !state.isLocked || !state.hasCleanSqi) return
        if (state.cleanSqiWindowCount < MIN_CLEAN_WINDOWS) return
        val spo2 = (state.medianSpo2Percent ?: state.latestSpo2Percent)
            ?.takeIf { it in VALID_SPO2_RANGE } ?: return
        val r = (state.medianRatioR ?: state.latestRatioR)
            ?.takeIf { it in RawSpo2DspEngine.MIN_RATIO_R..RawSpo2DspEngine.MAX_RATIO_R } ?: return

        lastCleanLocked = RawSpo2SpotSnapshot(
            spo2Percent = spo2,
            ratioR = r,
            sqi = state.sqi,
            irPiPercent = state.irPiPercent,
            redPiPercent = state.redPiPercent,
            calibrationOffsetPercent = state.spo2CalibrationOffsetPercent,
            cleanWindowCoverage = state.cleanWindowCoverage?.takeIf { it in 0.0..1.0 },
            cleanSqiWindowCount = state.cleanSqiWindowCount,
            totalSqiWindowCount = state.totalSqiWindowCount,
        )
    }

    fun settle(finalState: RawPpgLiveState? = null): RawSpo2SpotSnapshot? {
        if (finalState != null) {
            record(finalState)
        }
        return lastCleanLocked
    }

    fun reset() {
        lastCleanLocked = null
    }

    companion object {
        const val SPOT_DURATION_SECONDS = 30
        const val EXTENDED_SPOT_DURATION_SECONDS = 60
        const val LONG_SPOT_DURATION_SECONDS = 90
        const val MIN_CLEAN_WINDOWS = 2
        private val VALID_SPO2_RANGE = RawSpo2DspEngine.MIN_SPO2_PERCENT..RawSpo2DspEngine.MAX_SPO2_PERCENT

        fun buildMeasurementEntities(
            settled: RawSpo2SpotSnapshot,
            timestampMillis: Long = System.currentTimeMillis(),
        ): List<MeasurementEntity> = listOf(
            MeasurementEntity(
                kindRaw = MeasurementKind.SPO2.name,
                value = round(settled.spo2Percent),
                unit = "%",
                timestamp = timestampMillis,
                sourceRaw = RawPpgSpotSettler.SOURCE_RAW_PPG,
                confidenceRaw = if (settled.isCalibrated) "known" else "partial",
            )
        )
    }
}
