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
            assertEquals(800.0, live.meanIbiMs!!, 20.0)
            assertNotNull(live.pnn50Percent)
            assertTrue(live.pnn50Percent!! in 0.0..100.0)
            assertTrue(live.totalSqiWindowCount > 0)
            assertEquals(live.totalSqiWindowCount, live.cleanSqiWindowCount)
            assertEquals(1.0, live.cleanWindowCoverage!!, 1e-6)
            assertEquals(125, live.recentWaveform.size)
            assertTrue(live.totalBeats > 0)

            val flushed = controller.flush()
            assertTrue(flushed.totalBeats >= live.totalBeats)
            assertEquals(flushed, controller.state.value)
        } finally {
            scope.cancel()
        }
    }

    private fun connectedYcbtState() = RingBLEClient.BLEState(
        connectionState = RingConnectionState.CONNECTED,
        activeDeviceType = RingDeviceType.YCBT,
    )

    @Test
    fun `red-ir mode configures 03 f9 on acquire, blocks opposite mode, and restores green-ir on release`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        val commands = mutableListOf<ByteArray>()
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

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_SPO2, RawPpgMode.RED_IR))
            assertEquals(2, commands.size)
            assertArrayEquals(YCBTWaveControl.configurePpgRedIr(), commands[0])
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[1])
            assertEquals(RawPpgMode.RED_IR, controller.state.value.mode)

            // Cannot hijack an active RED_IR stream with GREEN_IR
            assertFalse(controller.acquire(RawPpgStreamController.TOKEN_WORKOUT, RawPpgMode.GREEN_IR))
            assertEquals(2, commands.size)

            // Feed clean Red+IR frames and verify SpO2 live state populates
            val fs = 25.0
            val samplesPerPacket = 21
            for (pkt in 0 until 12) {
                nowMs += 840L
                val ir = ArrayList<Int>(samplesPerPacket)
                val red = ArrayList<Int>(samplesPerPacket)
                for (k in 0 until samplesPerPacket) {
                    val t = (pkt * samplesPerPacket + k) / fs
                    val wave = sin(2.0 * PI * 1.2 * t)
                    ir.add((40_000.0 + 400.0 * wave).roundToInt())
                    red.add((38_000.0 + 190.0 * wave).roundToInt())
                }
                bus.tryEmit(
                    PulseEvent.RawPacket(
                        direction = PacketDirection.INCOMING,
                        data = byteArrayOf(0x06, 0x0f),
                        decoded = RingDecodedEvent.MulPpgWaveform(
                            sampleType = 0x06,
                            seq = pkt,
                            green = emptyList(),
                            ir = ir,
                            red = red,
                            _timestamp = Instant.ofEpochMilli(nowMs),
                        ),
                        deviceType = RingDeviceType.YCBT,
                    )
                )
            }

            val live = controller.state.value
            assertTrue(live.isLocked)
            assertTrue(live.hasCleanSqi)
            assertNotNull(live.medianSpo2Percent)
            assertTrue(live.medianSpo2Percent!! in 95.0..100.0)
            assertTrue(live.recentRedWaveform.isNotEmpty())

            // Releasing sends stopMulPpg() + configurePpgGreenIr() restore
            controller.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
            assertEquals(4, commands.size)
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[2])
            assertArrayEquals(YCBTWaveControl.configurePpgGreenIr(), commands[3])
            assertFalse(controller.state.value.isStreaming)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disconnect during red-ir triggers green-ir restore before next green-ir acquire`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 16)
        val commands = mutableListOf<ByteArray>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_SPO2, RawPpgMode.RED_IR))
            assertEquals(2, commands.size)

            // Abrupt BLE disconnect before release()
            bleState.value = RingBLEClient.BLEState(
                connectionState = RingConnectionState.DISCONNECTED,
                activeDeviceType = RingDeviceType.YCBT,
            )
            assertEquals(2, commands.size) // no writes onto dead link

            // Reconnect and acquire normal GREEN_IR -> must restore Green+IR first
            bleState.value = connectedYcbtState()
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_MEASURE, RawPpgMode.GREEN_IR))
            assertEquals(4, commands.size)
            assertArrayEquals(YCBTWaveControl.configurePpgGreenIr(), commands[2])
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[3])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `100Hz vascular mode switches to 100Hz on acquire and restores 25Hz on release`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 16)
        val commands = mutableListOf<ByteArray>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_VASCULAR, RawPpgMode.GREEN_IR_100HZ))
            assertEquals(2, commands.size)
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_100_HZ),
                commands[0],
            )
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[1])
            assertEquals(RawPpgMode.GREEN_IR_100HZ, controller.state.value.mode)

            controller.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
            assertEquals(4, commands.size)
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[2])
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_25_HZ),
                commands[3],
            )
            assertFalse(controller.state.value.isStreaming)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `vascular mode auto-detects 25Hz firmware cap and adapts DSP rate`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        var nowMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_VASCULAR, RawPpgMode.GREEN_IR_100HZ))

            // Feed 4 frames of 21 samples spaced 840 ms apart (~25 Hz)
            for (seq in 0 until 4) {
                nowMs += 840L
                val samples = List(21) { i -> 38_000 + (i % 5) * 40 }
                bus.tryEmit(
                    PulseEvent.RawPacket(
                        direction = PacketDirection.INCOMING,
                        data = byteArrayOf(0x06, 0x0f),
                        decoded = RingDecodedEvent.MulPpgWaveform(
                            sampleType = 0x05,
                            seq = seq,
                            green = samples,
                            ir = samples,
                            red = emptyList(),
                            _timestamp = Instant.ofEpochMilli(nowMs),
                        ),
                    ),
                )
            }

            assertEquals(25.0, controller.state.value.vascular?.effectiveSampleRateHz ?: 0.0, 0.01)
            assertEquals(84L, controller.state.value.sampleCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `GREEN_IR and RED_IR honor explicit 100Hz request and restore 25Hz on release`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 16)
        val commands = mutableListOf<ByteArray>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            // 1. GREEN_IR @ 100 Hz (Raw PPG spot default)
            assertTrue(
                controller.acquire(
                    token = RawPpgStreamController.TOKEN_SPOT_MEASURE,
                    mode = RawPpgMode.GREEN_IR,
                    requestedSampleRateHz = 100,
                ),
            )
            assertEquals(2, commands.size)
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_100_HZ),
                commands[0],
            )
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[1])
            assertEquals(100.0, controller.state.value.effectiveSampleRateHz, 0.01)

            controller.release(RawPpgStreamController.TOKEN_SPOT_MEASURE)
            assertEquals(4, commands.size)
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[2])
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_25_HZ),
                commands[3],
            )

            // 2. RED_IR @ 100 Hz (optional SpO2 100 Hz toggle)
            commands.clear()
            assertTrue(
                controller.acquire(
                    token = RawPpgStreamController.TOKEN_SPOT_SPO2,
                    mode = RawPpgMode.RED_IR,
                    requestedSampleRateHz = 100,
                ),
            )
            assertEquals(3, commands.size)
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_100_HZ),
                commands[0],
            )
            assertArrayEquals(YCBTWaveControl.configurePpgRedIr(), commands[1])
            assertArrayEquals(YCBTWaveControl.startMulPpg(), commands[2])
            assertEquals(100.0, controller.state.value.effectiveSampleRateHz, 0.01)

            controller.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
            assertEquals(6, commands.size)
            assertArrayEquals(YCBTWaveControl.stopMulPpg(), commands[3])
            assertArrayEquals(YCBTWaveControl.configurePpgGreenIr(), commands[4])
            assertArrayEquals(
                YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_25_HZ),
                commands[5],
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `03 14 PpgWearStatus not-worn sets wearRejected and stops streaming until re-acquired`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 16)
        val commands = mutableListOf<ByteArray>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
            )

            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_SPO2, RawPpgMode.RED_IR))
            assertTrue(controller.state.value.isStreaming)
            assertFalse(controller.state.value.wearRejected)

            // Ring pushes 03 14 with PPGStatus = 0x01 (not worn)
            bus.tryEmit(
                PulseEvent.RawPacket(
                    direction = PacketDirection.INCOMING,
                    data = byteArrayOf(0x03, 0x14),
                    decoded = RingDecodedEvent.PpgWearStatus(
                        ecgStatus = 0x00,
                        ppgStatus = 0x01,
                        _timestamp = Instant.ofEpochMilli(1000L),
                    ),
                ),
            )
            assertTrue(controller.state.value.wearRejected)
            assertFalse(controller.state.value.sensorFault)
            assertFalse(controller.state.value.isStreaming)

            // Releasing and re-acquiring clears wearRejected for the retry
            controller.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
            assertFalse(controller.state.value.wearRejected)
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_SPO2, RawPpgMode.RED_IR))
            assertFalse(controller.state.value.wearRejected)
            assertTrue(controller.state.value.isStreaming)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resetActiveDsp clears RED_IR buffers and timer without sending BLE commands`() {
        val bleState = MutableStateFlow(connectedYcbtState())
        val bus = MutableSharedFlow<PulseEvent>(extraBufferCapacity = 64)
        val commands = mutableListOf<ByteArray>()
        var nowMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            val controller = RawPpgStreamController(
                bleState = bleState,
                sendCommand = { commands.add(it) },
                busEvents = bus,
                scope = scope,
                clockMillis = { nowMs },
            )
            controller.setSpo2CalibrationOffset(1.5)
            assertTrue(controller.acquire(RawPpgStreamController.TOKEN_SPOT_SPO2, RawPpgMode.RED_IR))
            assertEquals(2, commands.size)

            fun emitRedIrBurst(startSeq: Int, redAcAmplitude: Double) {
                val fs = 25.0
                val samplesPerPacket = 21
                for (pkt in 0 until 12) {
                    nowMs += 840L
                    val ir = ArrayList<Int>(samplesPerPacket)
                    val red = ArrayList<Int>(samplesPerPacket)
                    for (k in 0 until samplesPerPacket) {
                        val t = ((startSeq + pkt) * samplesPerPacket + k) / fs
                        val wave = sin(2.0 * PI * 1.2 * t)
                        ir.add((40_000.0 + 400.0 * wave).roundToInt())
                        red.add((38_000.0 + redAcAmplitude * wave).roundToInt())
                    }
                    bus.tryEmit(
                        PulseEvent.RawPacket(
                            direction = PacketDirection.INCOMING,
                            data = byteArrayOf(0x06, 0x0f),
                            decoded = RingDecodedEvent.MulPpgWaveform(
                                sampleType = 0x06,
                                seq = (startSeq + pkt) and 0xFF,
                                green = emptyList(),
                                ir = ir,
                                red = red,
                                _timestamp = Instant.ofEpochMilli(nowMs),
                            ),
                            deviceType = RingDeviceType.YCBT,
                        ),
                    )
                }
            }

            // First burst (higher R during finger adjustment)
            emitRedIrBurst(startSeq = 0, redAcAmplitude = 320.0)
            val beforeReset = controller.state.value
            assertTrue(beforeReset.isLocked)
            assertTrue(beforeReset.cleanSqiWindowCount > 0)
            val preResetRatio = beforeReset.medianRatioR!!
            assertTrue(preResetRatio > 0.75)

            // Wrong token is rejected
            assertFalse(controller.resetActiveDsp(RawPpgStreamController.TOKEN_WORKOUT))

            // In-place reset clears DSP state and elapsed timer with zero BLE commands
            assertTrue(controller.resetActiveDsp(RawPpgStreamController.TOKEN_SPOT_SPO2))
            assertEquals(2, commands.size)
            val afterReset = controller.state.value
            assertTrue(afterReset.isStreaming)
            assertFalse(afterReset.isLocked)
            assertEquals(0L, afterReset.sampleCount)
            assertEquals(0, afterReset.cleanSqiWindowCount)
            assertEquals(null, afterReset.medianRatioR)
            assertEquals(1.5, afterReset.spo2CalibrationOffsetPercent, 0.001)
            assertEquals(25.0, afterReset.effectiveSampleRateHz, 0.01)

            // Post-reset burst (lower, cleaner R) produces median solely from new samples
            emitRedIrBurst(startSeq = 12, redAcAmplitude = 180.0)
            val postReset = controller.state.value
            assertTrue(postReset.isLocked)
            assertTrue(postReset.cleanSqiWindowCount > 0)
            assertTrue(postReset.medianRatioR!! < 0.55)
            assertEquals(2, commands.size)

            // Rejected once ring reports not-worn
            bus.tryEmit(
                PulseEvent.RawPacket(
                    direction = PacketDirection.INCOMING,
                    data = byteArrayOf(0x03, 0x14),
                    decoded = RingDecodedEvent.PpgWearStatus(
                        ecgStatus = 0x00,
                        ppgStatus = 0x01,
                        _timestamp = Instant.ofEpochMilli(nowMs),
                    ),
                ),
            )
            assertFalse(controller.resetActiveDsp(RawPpgStreamController.TOKEN_SPOT_SPO2))
        } finally {
            scope.cancel()
        }
    }
}
