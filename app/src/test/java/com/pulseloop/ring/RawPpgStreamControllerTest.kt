package com.pulseloop.ring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class RawPpgStreamControllerTest {

    @Test
    fun `acquire and release are reference counted and idempotent per token`() {
        val bleState = MutableStateFlow(
            RingBLEClient.BLEState(
                connectionState = RingConnectionState.CONNECTED,
                activeDeviceType = RingDeviceType.YCBT,
            )
        )
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertTrue(controller.isSupportedAndConnected)
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT))
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT)) // idempotent
            assertEquals(1, commands.size)
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[0])
            assertEquals(1, controller.state.value.activeConsumerCount)
            assertTrue(controller.state.value.isStreaming)

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_MEASURE))
            assertEquals(1, commands.size) // no duplicate start
            assertEquals(2, controller.state.value.activeConsumerCount)

            controller.release(RawPpgStreamController.TOKEN_SPOT_MEASURE)
            assertEquals(1, commands.size) // workout still holds token -> must NOT stop ring
            assertEquals(1, controller.state.value.activeConsumerCount)
            assertTrue(controller.state.value.isStreaming)

            controller.release(RawPpgStreamController.TOKEN_WORKOUT)
            assertEquals(2, commands.size)
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[1])
            assertEquals(0, controller.state.value.activeConsumerCount)
            assertFalse(controller.state.value.isStreaming)

            // Releasing again is a no-op
            controller.release(RawPpgStreamController.TOKEN_WORKOUT)
            assertEquals(2, commands.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `non-YCBT or disconnected ring refuses acquire without sending commands`() {
        val bleState = MutableStateFlow(
            RingBLEClient.BLEState(
                connectionState = RingConnectionState.CONNECTED,
                activeDeviceType = RingDeviceType.COLMI_R02,
            )
        )
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 16)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertFalse(controller.isSupportedAndConnected)
            assertFalse(controller.acquire(RawPpgStreamController.TOKEN_SPOT_MEASURE))
            assertTrue(commands.isEmpty())
            assertFalse(controller.state.value.isStreaming)

            bleState.value = RingBLEClient.BLEState(
                connectionState = RingConnectionState.DISCONNECTED,
                activeDeviceType = RingDeviceType.COLMI_SMART_HEALTH,
            )
            assertFalse(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT))
            assertTrue(commands.isEmpty())

            bleState.value = RingBLEClient.BLEState(
                connectionState = RingConnectionState.CONNECTED,
                activeDeviceType = RingDeviceType.COLMI_SMART_HEALTH,
            )
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT))
            assertEquals(1, commands.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disconnect resets active consumers and state without queuing stop on dead link`() {
        val bleState = MutableStateFlow(
            RingBLEClient.BLEState(
                connectionState = RingConnectionState.CONNECTED,
                activeDeviceType = RingDeviceType.TK5,
            )
        )
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT))
            assertEquals(1, commands.size)

            bleState.value = RingBLEClient.BLEState(
                connectionState = RingConnectionState.DISCONNECTED,
                activeDeviceType = RingDeviceType.TK5,
            )

            assertFalse(controller.state.value.isStreaming)
            assertEquals(0, controller.state.value.activeConsumerCount)
            // Must NOT enqueue stopMulPpg() onto a disconnected link
            assertEquals(1, commands.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `incoming MulPpgWaveform events drive DSP and unlock clean SQI metrics`() {
        val bleState = MutableStateFlow(
            RingBLEClient.BLEState(
                connectionState = RingConnectionState.CONNECTED,
                activeDeviceType = RingDeviceType.YCBT,
            )
        )
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var nowMs = 1_000L

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_MEASURE))

            // Feed 15 packets (12.6 s @ 25 Hz) of clean 75 BPM signal
            val fs = 25.0
            val samplesPerPacket = 21
            val freqHz = 75.0 / 60.0
            for (pkt in 0 until 15) {
                nowMs += 840L
                val g = ArrayList<Int>(samplesPerPacket)
                val ir = ArrayList<Int>(samplesPerPacket)
                for (k in 0 until samplesPerPacket) {
                    val t = (pkt * samplesPerPacket + k) / fs
                    val wave = sin(2.0 * PI * freqHz * t)
                    g.add((38_800.0 + 300.0 * wave).roundToInt())
                    ir.add((36_200.0 + 120.0 * wave).roundToInt())
                }
                val waveform = RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x05,
                    seq = pkt,
                    green = g,
                    ir = ir,
                    _timestamp = Instant.ofEpochMilli(nowMs),
                )
                bus.tryEmit(
                    PulseEvent.RawPacket(
                        direction = PacketDirection.INCOMING,
                        data = byteArrayOf(0x06, 0x0f),
                        decoded = waveform,
                        deviceType = RingDeviceType.YCBT,
                    )
                )
            }

            val live = controller.state.value
            assertTrue(live.isStreaming)
            assertTrue(live.isLocked)
            assertTrue(live.hasCleanSqi)
            assertFalse(live.isArtifact)
            assertTrue((live.sqi ?: 0.0) >= 0.98)
            assertEquals(75.0, live.meanHrBpm!!, 1.5)
            assertEquals(125, live.recentWaveform.size)
            assertTrue(live.totalBeats > 0)

            val flushed = controller.flush()
            assertTrue(flushed.totalBeats >= live.totalBeats)
            assertEquals(flushed, controller.state.value)
        } finally {
            scope.cancel()
        }
    }
}
