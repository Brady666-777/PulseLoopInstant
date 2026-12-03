package com.pulseloop.ring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class RawPpgWearPrecheckTest {

    @Test
    fun `worn finger 75 bpm pulse verifies worn and releases stream cleanly`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 128)
        var nowMs = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )

            val job = async {
                RawPpgWearPrecheck.verifyWorn(
                    controller = controller,
                    busEvents = bus,
                    maxWaitMs = 2_000L,
                    noFrameTimeoutMs = 1_000L,
                    pollIntervalMs = 20L,
                    postStopSettleMs = 0L,
                )
            }

            delay(40)
            // Feed 10 packets (~8.4 s @ 25 Hz) of clean 75 BPM Green + IR pulsatile waveform
            val fs = 25.0
            val samplesPerPkt = 21
            for (pkt in 0 until 10) {
                nowMs = 1_000L + ((pkt + 1) * samplesPerPkt * 1000L / 25L)
                val g = ArrayList<Int>(samplesPerPkt)
                val ir = ArrayList<Int>(samplesPerPkt)
                for (k in 0 until samplesPerPkt) {
                    val t = (pkt * samplesPerPkt + k) / fs
                    val wave = sin(2.0 * PI * 1.25 * t)
                    g.add((38_800.0 + 260.0 * wave).roundToInt())
                    ir.add((36_200.0 + 110.0 * wave).roundToInt())
                }
                emitWaveform(bus, pkt, g, ir)
            }

            assertEquals(WearPrecheckOutcome.VERIFIED_WORN, job.await())
            assertEquals(2, commands.size)
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[0])
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[1])
            assertEquals(0, controller.state.value.activeConsumerCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `wooden desk static DC with uncorrelated noise fails as NOT_WORN`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 128)
        var nowMs = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )

            val job = async {
                RawPpgWearPrecheck.verifyWorn(
                    controller = controller,
                    busEvents = bus,
                    maxWaitMs = 300L,
                    noFrameTimeoutMs = 200L,
                    pollIntervalMs = 20L,
                    postStopSettleMs = 0L,
                )
            }

            delay(40)
            val rng = Random(42)
            val samplesPerPkt = 21
            for (pkt in 0 until 10) {
                nowMs = 1_000L + ((pkt + 1) * samplesPerPkt * 1000L / 25L)
                val g = List(samplesPerPkt) { 35_000 + rng.nextInt(-3, 4) }
                val ir = List(samplesPerPkt) { 34_000 + rng.nextInt(-3, 4) }
                emitWaveform(bus, pkt, g, ir)
            }

            assertEquals(WearPrecheckOutcome.NOT_WORN, job.await())
            assertEquals(2, commands.size)
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[0])
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[1])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `tiny correlated desk ripple below AC peak-to-peak floor fails as NOT_WORN`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 128)
        var nowMs = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )

            val job = async {
                RawPpgWearPrecheck.verifyWorn(
                    controller = controller,
                    busEvents = bus,
                    maxWaitMs = 300L,
                    noFrameTimeoutMs = 200L,
                    pollIntervalMs = 20L,
                    postStopSettleMs = 0L,
                )
            }

            delay(40)
            // Perfectly correlated 1.25 Hz ripple, but only ±3 ADC counts (peak-to-peak ~6 < 15.0)
            val fs = 25.0
            val samplesPerPkt = 21
            for (pkt in 0 until 10) {
                nowMs = 1_000L + ((pkt + 1) * samplesPerPkt * 1000L / 25L)
                val g = ArrayList<Int>(samplesPerPkt)
                val ir = ArrayList<Int>(samplesPerPkt)
                for (k in 0 until samplesPerPkt) {
                    val t = (pkt * samplesPerPkt + k) / fs
                    val tinyRipple = sin(2.0 * PI * 1.25 * t)
                    g.add((35_000.0 + 3.0 * tinyRipple).roundToInt())
                    ir.add((34_000.0 + 3.0 * tinyRipple).roundToInt())
                }
                emitWaveform(bus, pkt, g, ir)
            }

            assertEquals(WearPrecheckOutcome.NOT_WORN, job.await())
            assertEquals(2, commands.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `open air with zero MulPPG frames fast-fails NOT_WORN`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 32)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            val outcome = RawPpgWearPrecheck.verifyWorn(
                controller = controller,
                busEvents = bus,
                maxWaitMs = 2_000L,
                noFrameTimeoutMs = 120L,
                pollIntervalMs = 20L,
                postStopSettleMs = 0L,
            )

            assertEquals(WearPrecheckOutcome.NOT_WORN, outcome)
            assertEquals(2, commands.size)
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[0])
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[1])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `explicit 03 0b rejection fails open as SKIPPED`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 32)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            val job = async {
                RawPpgWearPrecheck.verifyWorn(
                    controller = controller,
                    busEvents = bus,
                    maxWaitMs = 2_000L,
                    noFrameTimeoutMs = 1_000L,
                    pollIntervalMs = 20L,
                    postStopSettleMs = 0L,
                )
            }

            delay(40)
            // Incoming `03 0b 07 00 01 <crc>` rejection frame
            val rejection = YCBTFrame.frame(byteArrayOf(0x03, 0x0b, 0x01))
            bus.tryEmit(
                PulseEvent.RawPacket(
                    direction = PacketDirection.INCOMING,
                    data = rejection,
                    decoded = RingDecodedEvent.CommandAck(commandId = 0x0bu),
                )
            )

            assertEquals(WearPrecheckOutcome.SKIPPED, job.await())
            assertEquals(0, controller.state.value.activeConsumerCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disconnect mid-precheck returns DISCONNECTED without queuing stop on dead link`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 32)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            val job = async {
                RawPpgWearPrecheck.verifyWorn(
                    controller = controller,
                    busEvents = bus,
                    maxWaitMs = 2_000L,
                    noFrameTimeoutMs = 1_000L,
                    pollIntervalMs = 20L,
                    postStopSettleMs = 0L,
                )
            }

            delay(50)
            bleState.value = bleState.value.copy(connectionState = RingConnectionState.DISCONNECTED)

            assertEquals(WearPrecheckOutcome.DISCONNECTED, job.await())
            assertEquals(1, commands.size) // start only; no stop on dead link
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `skips without disturbing existing active workout consumer`() = runBlocking {
        val bleState = connectedYcbt()
        val commands = mutableListOf<ByteArray>()
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 32)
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

            val outcome = RawPpgWearPrecheck.verifyWorn(
                controller = controller,
                busEvents = bus,
                maxWaitMs = 500L,
                noFrameTimeoutMs = 200L,
                pollIntervalMs = 20L,
                postStopSettleMs = 0L,
            )

            assertEquals(WearPrecheckOutcome.SKIPPED, outcome)
            assertEquals(1, commands.size) // workout stream untouched
            assertEquals(1, controller.state.value.activeConsumerCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `wave control rejection helper distinguishes status 00 from error status`() {
        val okFrame = PulseEvent.RawPacket(
            direction = PacketDirection.INCOMING,
            data = YCBTFrame.frame(byteArrayOf(0x03, 0x0b, 0x00)),
            decoded = RingDecodedEvent.CommandAck(commandId = 0x0bu),
        )
        val errFrame = PulseEvent.RawPacket(
            direction = PacketDirection.INCOMING,
            data = YCBTFrame.frame(byteArrayOf(0x03, 0x0b, 0xfc.toByte())),
            decoded = RingDecodedEvent.CommandAck(commandId = 0x0bu),
        )
        val txFrame = PulseEvent.RawPacket(
            direction = PacketDirection.OUTGOING,
            data = YCBTFrame.frame(byteArrayOf(0x03, 0x0b, 0x02, 0x04)),
            decoded = RingDecodedEvent.CommandAck(commandId = 0x0bu),
        )

        assertFalse(RawPpgWearPrecheck.isWaveControlRejection(okFrame))
        assertTrue(RawPpgWearPrecheck.isWaveControlRejection(errFrame))
        assertFalse(RawPpgWearPrecheck.isWaveControlRejection(txFrame))
    }

    private fun connectedYcbt() = MutableStateFlow(
        RingBLEClient.BLEState(
            connectionState = RingConnectionState.CONNECTED,
            activeDeviceType = RingDeviceType.COLMI_SMART_HEALTH,
        )
    )

    private fun emitWaveform(
        bus: MutableSharedFlow<PulseEvent>,
        seq: Int,
        green: List<Int>,
        ir: List<Int>,
    ) {
        val waveform = RingDecodedEvent.MulPpgWaveform(
            sampleType = 0x05,
            seq = seq and 0xFF,
            green = green,
            ir = ir,
            red = emptyList(),
            _timestamp = Instant.now(),
        )
        bus.tryEmit(
            PulseEvent.RawPacket(
                direction = PacketDirection.INCOMING,
                data = byteArrayOf(0x06, 0x0f),
                decoded = waveform,
            )
        )
    }
}
