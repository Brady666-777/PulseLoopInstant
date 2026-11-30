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
    fun cleanLockedMetricsSurviveTrailingArtifactAndBuildRoomEntities() {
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
                rmssdMs = 31.44,
                sdnnMs = 47.26,
                totalBeats = 22,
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
                rmssdMs = 31.44,
                sdnnMs = 47.26,
                totalBeats = 22,
            )
        )

        val settled = settler.settle()
        assertNotNull(settled)
        assertEquals(68.46, settled!!.hrBpm, 1e-6)
        assertEquals(31.44, settled.rmssdMs!!, 1e-6)
        assertEquals(47.26, settled.sdnnMs!!, 1e-6)

        val ts = 1_780_000_000_000L
        val entities: List<MeasurementEntity> = RawPpgSpotSettler.buildMeasurementEntities(settled, ts)
        assertEquals(2, entities.size)

        val hr = entities.first { it.kindRaw == MeasurementKind.HEART_RATE.name }
        assertEquals(68.5, hr.value, 1e-6)
        assertEquals("bpm", hr.unit)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, hr.sourceRaw)
        assertEquals(ts, hr.timestamp)

        val hrv = entities.first { it.kindRaw == MeasurementKind.HRV.name }
        assertEquals(47.3, hrv.value, 1e-6)
        assertEquals("ms", hrv.unit)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, hrv.sourceRaw)
        assertEquals(ts, hrv.timestamp)
    }

    @Test
    fun fallsBackToRmssdWhenSdnnAbsent() {
        val entities = RawPpgSpotSettler.buildMeasurementEntities(
            RawPpgSpotSnapshot(
                hrBpm = 71.2,
                rmssdMs = 33.8,
                sdnnMs = null,
                sqi = 0.91,
                totalBeats = 12,
            ),
            timestampMillis = 1_780_000_123_000L,
        )
        assertEquals(2, entities.size)
        val hrv = entities.first { it.kindRaw == MeasurementKind.HRV.name }
        assertEquals(33.8, hrv.value, 1e-6)
    }
}
