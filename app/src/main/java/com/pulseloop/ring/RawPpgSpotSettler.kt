package com.pulseloop.ring

import com.pulseloop.data.entity.MeasurementEntity
import kotlin.math.round

data class RawPpgSpotSnapshot(
    val hrBpm: Double,
    val rmssdMs: Double?,
    val sdnnMs: Double?,
    val sqi: Double?,
    val totalBeats: Int,
)

/**
 * Pure-Kotlin accumulator & settlement helper for the 30-second Raw PPG spot measurement.
 *
 * Captures the latest locked, artifact-free (`hasCleanSqi`) DSP metrics during a measurement run
 * so that:
 *  - releasing [RawPpgStreamController.TOKEN_SPOT_MEASURE] (which clears live controller state)
 *    or late hand movement near the end of the 30 s window does not lose earlier clean readings;
 *  - stopping before lock-in or with no artifact-free beats produces `null` so unsettled numbers
 *    are never persisted to Room; and
 *  - settled HR and HRV (preferring SDNN to stay consistent with [YCBTHealthRecords], falling
 *    back to RMSSD) are mapped to [MeasurementEntity] rows tagged with [SOURCE_RAW_PPG].
 */
class RawPpgSpotSettler {
    private var lastCleanLocked: RawPpgSpotSnapshot? = null

    fun record(state: RawPpgLiveState) {
        if (!state.isStreaming || !state.isLocked || !state.hasCleanSqi) return
        if (state.totalBeats < 1) return
        val hr = (state.meanHrBpm ?: state.latestHrBpm)?.takeIf { it in VALID_HR_RANGE } ?: return

        val rmssd = state.rmssdMs?.takeIf { it in VALID_HRV_RANGE }
        val sdnn = state.sdnnMs?.takeIf { it in VALID_HRV_RANGE }
        lastCleanLocked = RawPpgSpotSnapshot(
            hrBpm = hr,
            rmssdMs = rmssd,
            sdnnMs = sdnn,
            sqi = state.sqi,
            totalBeats = state.totalBeats,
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
        const val SOURCE_RAW_PPG = "raw_ppg"
        private val VALID_HR_RANGE = 30.0..240.0
        private val VALID_HRV_RANGE = 1.0..400.0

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
            // YCBT history body-data records SDNN (ms) as MeasurementKind.HRV; use RMSSD as fallback.
            val hrvMs = settled.sdnnMs ?: settled.rmssdMs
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
            return entities
        }

        private fun round1(value: Double): Double = round(value * 10.0) / 10.0
    }
}
