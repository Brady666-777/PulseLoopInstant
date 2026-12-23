package com.pulseloop.service

import com.pulseloop.ring.CRPSyncEngine
import com.pulseloop.ring.RingCommandWriter
import com.pulseloop.ring.RingSyncEngine
import com.pulseloop.ring.YCBTHistoryTransfer
import com.pulseloop.ring.YCBTMeasurementMode
import com.pulseloop.ring.YCBTSyncEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Plan B hardening against Yucheng/YCBT firmware SpO₂ timeout fallback
 * (synthetic `rand()` 96–99% emitted at 35 s / 45 s when optical lock fails).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Spo2EarlyTimeoutCutoffTest {

    @Test
    fun `no valid reading within YCBT 28s cutoff stops early flags weak signal and ignores 35s fallback`() = runTest {
        val window = Spo2SampleWindow()
        val gate = SpotMeasurementGate()
        window.begin()
        val token = gate.begin(YCBTMeasurementMode.SPO2)
        var stopped = false

        val deferred = async {
            try {
                settleSpo2Window(
                    windowSeconds = YCBTSyncEngine.SPO2_EARLY_CUTOFF_SECONDS.toLong(),
                    isAborted = { gate.isRejected(token) },
                    isConnected = { true },
                    completedSuccessfully = { gate.completedSuccessfully(token) },
                    settledValue = { window.settled },
                )
            } finally {
                stopped = true
                gate.end(token)
            }
        }

        // At t = 27.5s, still running (hasn't stopped yet), only invalid 0% dropouts received.
        window.collect(0)
        advanceTimeBy(27_500L)
        runCurrent()
        assertFalse(deferred.isCompleted)
        assertFalse(stopped)

        // At t = 28.0s (strictly before firmware's 35s/45s synthetic fallback), leg cuts off.
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(deferred.isCompleted)
        assertTrue("stopSpO2 must run at 28s cutoff", stopped)

        // Late synthetic 98% reading arriving at 35s after cutoff must never retroactively populate the result.
        advanceTimeBy(7_000L)
        window.collect(98)

        val run = deferred.await()
        assertNull("No fallback reading should be returned", run.value)
        assertFalse(run.completedByRing)
        assertTrue("Early cutoff with no reading must flag weak signal", run.timedOutWeakSignal)
        assertFalse(run.disconnected)
    }

    @Test
    fun `valid reading arriving before 28s cutoff settles without weak signal flag`() = runTest {
        val window = Spo2SampleWindow()
        val gate = SpotMeasurementGate()
        window.begin()
        val token = gate.begin(YCBTMeasurementMode.SPO2)

        val deferred = async {
            settleSpo2Window(
                windowSeconds = YCBTSyncEngine.SPO2_EARLY_CUTOFF_SECONDS.toLong(),
                isAborted = { gate.isRejected(token) },
                isConnected = { true },
                completedSuccessfully = { gate.completedSuccessfully(token) },
                settledValue = { window.settled },
            )
        }

        // First real optical readings arrive at t+14s and t+22s.
        advanceTimeBy(14_000L)
        runCurrent()
        window.collect(97)
        advanceTimeBy(8_000L)
        runCurrent()
        window.collect(98)

        // Cutoff elapses at t+28s -> settles latest plausible sample (98%) cleanly.
        advanceTimeBy(6_000L)
        runCurrent()

        val run = deferred.await()
        assertEquals(98, run.value)
        assertFalse(run.completedByRing)
        assertFalse(run.timedOutWeakSignal)
        assertFalse(run.disconnected)
    }

    @Test
    fun `ring early completion before 28s finishes immediately with completedByRing`() = runTest {
        val window = Spo2SampleWindow()
        val gate = SpotMeasurementGate()
        window.begin()
        val token = gate.begin(YCBTMeasurementMode.SPO2)

        val deferred = async {
            settleSpo2Window(
                windowSeconds = YCBTSyncEngine.SPO2_EARLY_CUTOFF_SECONDS.toLong(),
                isAborted = { gate.isRejected(token) },
                isConnected = { true },
                completedSuccessfully = { gate.completedSuccessfully(token) },
                settledValue = { window.settled },
            )
        }

        advanceTimeBy(18_000L)
        runCurrent()
        window.collect(99)
        gate.noteCompleted(YCBTMeasurementMode.SPO2, success = true)

        advanceTimeBy(500L)
        runCurrent()

        val run = deferred.await()
        assertEquals(99, run.value)
        assertTrue(run.completedByRing)
        assertFalse(run.timedOutWeakSignal)
        assertFalse(run.disconnected)
    }

    @Test
    fun `disconnect or rejection aborts early without flagging weak signal`() = runTest {
        val window = Spo2SampleWindow()
        val gate = SpotMeasurementGate()
        window.begin()
        val token = gate.begin(YCBTMeasurementMode.SPO2)
        var connected = true

        val deferred = async {
            settleSpo2Window(
                windowSeconds = YCBTSyncEngine.SPO2_EARLY_CUTOFF_SECONDS.toLong(),
                isAborted = { gate.isRejected(token) },
                isConnected = { connected },
                completedSuccessfully = { gate.completedSuccessfully(token) },
                settledValue = { window.settled },
            )
        }

        advanceTimeBy(5_000L)
        runCurrent()
        connected = false
        advanceTimeBy(500L)
        runCurrent()

        val run = deferred.await()
        assertNull(run.value)
        assertTrue(run.disconnected)
        assertFalse(run.timedOutWeakSignal)
    }

    @Test
    fun `early cutoff is scoped to YCBT and preserves default 60s window for CRP`() {
        val noopWriter = object : RingCommandWriter {
            override fun enqueue(command: ByteArray) {}
        }
        val ycbt = YCBTSyncEngine(noopWriter, YCBTHistoryTransfer(noopWriter))
        val crp = CRPSyncEngine(noopWriter)

        assertTrue(ycbt.spotSpo2Seconds in 28..30)
        assertEquals(RingSyncEngine.DEFAULT_SPOT_SPO2_SECONDS, crp.spotSpo2Seconds)
        assertEquals(60, crp.spotSpo2Seconds)
    }
}
