package com.pulseloop.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundDisconnectPolicyTest {
    @Test
    fun `disconnects when idle with no workout or active measurement`() {
        assertTrue(
            shouldDisconnectOnBackgroundTick(
                workoutActive = false,
                measuringSpot = false,
                rawPpgActive = false,
            )
        )
    }

    @Test
    fun `stays connected while workout, spot measure, or raw ppg stream is active`() {
        assertFalse(shouldDisconnectOnBackgroundTick(workoutActive = true, measuringSpot = false, rawPpgActive = false))
        assertFalse(shouldDisconnectOnBackgroundTick(workoutActive = false, measuringSpot = true, rawPpgActive = false))
        assertFalse(shouldDisconnectOnBackgroundTick(workoutActive = false, measuringSpot = false, rawPpgActive = true))
    }
}
