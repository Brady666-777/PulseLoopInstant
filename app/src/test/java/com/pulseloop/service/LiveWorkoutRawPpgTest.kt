package com.pulseloop.service

import com.pulseloop.ring.RawPpgLiveState
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveWorkoutRawPpgTest {

    @Test
    fun `falls back to standard HR during 6s lock-in`() {
        val raw = RawPpgLiveState(
            isSupported = true,
            isConnected = true,
            isStreaming = true,
            elapsedSeconds = 4.0,
            isLocked = false,
            sqi = 0.96,
            isArtifact = false,
            latestHrBpm = 142.0,
        )
        assertEquals(135, LiveWorkoutManager.selectWorkoutHeartRate(standardHr = 135, rawPpg = raw))
    }

    @Test
    fun `prefers filtered PPG HR when locked and SQI is at least 0_85`() {
        val raw = RawPpgLiveState(
            isSupported = true,
            isConnected = true,
            isStreaming = true,
            elapsedSeconds = 12.0,
            isLocked = true,
            sqi = 0.91,
            isArtifact = false,
            latestHrBpm = 148.6,
            meanHrBpm = 146.0,
        )
        assertEquals(149, LiveWorkoutManager.selectWorkoutHeartRate(standardHr = 132, rawPpg = raw))
    }

    @Test
    fun `falls back to standard HR during motion artifact`() {
        val raw = RawPpgLiveState(
            isSupported = true,
            isConnected = true,
            isStreaming = true,
            elapsedSeconds = 18.0,
            isLocked = true,
            sqi = 0.62,
            isArtifact = true,
            latestHrBpm = 148.0,
        )
        assertEquals(138, LiveWorkoutManager.selectWorkoutHeartRate(standardHr = 138, rawPpg = raw))
    }

    @Test
    fun `falls back to standard HR when non-streaming or out of range`() {
        assertEquals(
            120,
            LiveWorkoutManager.selectWorkoutHeartRate(
                standardHr = 120,
                rawPpg = RawPpgLiveState(isStreaming = false, isLocked = true, sqi = 0.99, latestHrBpm = 155.0),
            ),
        )
        assertEquals(
            120,
            LiveWorkoutManager.selectWorkoutHeartRate(
                standardHr = 120,
                rawPpg = RawPpgLiveState(
                    isStreaming = true,
                    isLocked = true,
                    sqi = 0.95,
                    isArtifact = false,
                    latestHrBpm = 15.0,
                ),
            ),
        )
    }
}
