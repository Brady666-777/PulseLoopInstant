package com.pulseloop.ring

import com.pulseloop.data.entity.MeasurementEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RawPpgSpotSettlerTest {

    @Test
    fun earlyStopBeforeLockInProducesNull() {
        val settler = RawPpgSpotSettler()
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                elapsedSeconds = 3.5,
                isLocked = false,
                sqi = null,
                latestHrBpm = 72.0,
                meanHrBpm = 72.0,
                totalBeats = 2,
            )
        )
        assertNull(settler.settle())
    }

    @Test
    fun artifactOnlyRunProducesNull() {
        val settler = RawPpgSpotSettler()
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                elapsedSeconds = 18.0,
                isLocked = true,
                sqi = 0.62,
                isArtifact = true,
                latestHrBpm = 74.0,
                meanHrBpm = 74.0,
                rmssdMs = 30.0,
                sdnnMs = 45.0,
                totalBeats = 10,
            )
        )
        assertNull(settler.settle())
    }

    @Test
    fun cleanLockedMetricsSurviveTrailingArtifactAndPersistRmssdAsPrimaryHrv() {
        val settler = RawPpgSpotSettler()
        // Valid clean locked state at t = 24s
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                elapsedSeconds = 24.0,
                isLocked = true,
                sqi = 0.94,
                isArtifact = false,
                latestHrBpm = 69.2,
                meanHrBpm = 68.46,
                meanIbiMs = 876.4,
                rmssdMs = 31.44,
                sdnnMs = 47.26,
                pnn50Percent = 14.28,
                totalBeats = 22,
                cleanSqiWindowCount = 19,
                totalSqiWindowCount = 20,
                cleanWindowCoverage = 0.95,
            )
        )
        // Hand movement at t = 29s
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                elapsedSeconds = 29.0,
                isLocked = true,
                sqi = 0.51,
                isArtifact = true,
                latestHrBpm = 69.2,
                meanHrBpm = 68.46,
                meanIbiMs = 876.4,
                rmssdMs = 31.44,
                sdnnMs = 47.26,
                pnn50Percent = 14.28,
                totalBeats = 22,
                cleanSqiWindowCount = 19,
                totalSqiWindowCount = 25,
                cleanWindowCoverage = 0.76,
            )
        )

        val settled = settler.settle()
        assertNotNull(settled)
        assertEquals(68.46, settled!!.hrBpm, 1e-6)
        assertEquals(31.44, settled.rmssdMs!!, 1e-6)
        assertEquals(47.26, settled.sdnnMs!!, 1e-6)
        assertEquals(14.28, settled.pnn50Percent!!, 1e-6)
        assertEquals(876.4, settled.meanIbiMs!!, 1e-6)
        assertEquals(0.95, settled.cleanWindowCoverage!!, 1e-6)
        assertEquals(19, settled.cleanSqiWindowCount)
        assertEquals(20, settled.totalSqiWindowCount)

        val ts = 1_780_000_000_000L
        val entities: List<MeasurementEntity> = RawPpgSpotSettler.buildMeasurementEntities(settled, ts)
        assertEquals(2, entities.size)

        val hr = entities.first { it.kindRaw == MeasurementKind.HEART_RATE.name }
        assertEquals(68.5, hr.value, 1e-6)
        assertEquals("bpm", hr.unit)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, hr.sourceRaw)
        assertEquals(ts, hr.timestamp)

        // RMSSD is preferred over SDNN when persisting HRV to Room.
        val hrv = entities.first { it.kindRaw == MeasurementKind.HRV.name }
        assertEquals(31.4, hrv.value, 1e-6)
        assertEquals("ms", hrv.unit)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, hrv.sourceRaw)
        assertEquals(ts, hrv.timestamp)
    }

    @Test
    fun fallsBackToSdnnWhenRmssdAbsent() {
        val entities = RawPpgSpotSettler.buildMeasurementEntities(
            RawPpgSpotSnapshot(
                hrBpm = 71.2,
                rmssdMs = null,
                sdnnMs = 44.76,
                sqi = 0.91,
                totalBeats = 12,
                pnn50Percent = null,
                meanIbiMs = 842.7,
                cleanWindowCoverage = 0.85,
            ),
            timestampMillis = 1_780_000_123_000L,
        )
        assertEquals(2, entities.size)
        val hrv = entities.first { it.kindRaw == MeasurementKind.HRV.name }
        assertEquals(44.8, hrv.value, 1e-6)
    }

    @Test
    fun persistsOnlyHrWhenBothRmssdAndSdnnAbsent() {
        val entities = RawPpgSpotSettler.buildMeasurementEntities(
            RawPpgSpotSnapshot(
                hrBpm = 70.0,
                rmssdMs = null,
                sdnnMs = null,
                sqi = 0.90,
                totalBeats = 1,
            ),
            timestampMillis = 1_780_000_200_000L,
        )
        assertEquals(1, entities.size)
        assertEquals(MeasurementKind.HEART_RATE.name, entities.single().kindRaw)
    }

    @Test
    fun persistsRespiratoryRateAlongsideHrAndHrv() {
        val settler = RawPpgSpotSettler()
        settler.record(
            RawPpgLiveState(
                isStreaming = true,
                isLocked = true,
                sqi = 0.94,
                isArtifact = false,
                meanHrBpm = 68.0,
                rmssdMs = 42.3,
                sdnnMs = 55.1,
                respiratoryRateBrpm = 16.44,
                totalBeats = 24,
                cleanSqiWindowCount = 16,
                totalSqiWindowCount = 16,
                cleanWindowCoverage = 1.0,
            )
        )
        val settled = settler.settle()
        assertNotNull(settled)
        assertEquals(16.44, settled!!.respiratoryRateBrpm!!, 1e-6)

        val entities = RawPpgSpotSettler.buildMeasurementEntities(settled, 1_780_000_500_000L)
        assertEquals(3, entities.size)
        val resp = entities.first { it.kindRaw == MeasurementKind.RESPIRATORY_RATE.name }
        assertEquals(16.4, resp.value, 1e-6)
        assertEquals(MeasurementKind.RESPIRATORY_RATE.unit, resp.unit)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, resp.sourceRaw)
    }
}
