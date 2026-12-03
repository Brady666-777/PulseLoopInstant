package com.pulseloop.ring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Real-time UI/service snapshot produced by [RawPpgStreamController] from `06 0f` MulPPG frames.
 */
data class RawPpgLiveState(
    val isSupported: Boolean = false,
    val isConnected: Boolean = false,
    val isStreaming: Boolean = false,
    val activeConsumerCount: Int = 0,
    val elapsedSeconds: Double = 0.0,
    val isLocked: Boolean = false,
    val sqi: Double? = null,
    val isArtifact: Boolean = false,
    val latestHrBpm: Double? = null,
    val meanHrBpm: Double? = null,
    val rmssdMs: Double? = null,
    val sdnnMs: Double? = null,
    val totalBeats: Int = 0,
    val recentWaveform: List<Float> = emptyList(),
    val validBeats: List<PpgDspEngine.BeatOutput> = emptyList(),
    val sampleCount: Long = 0L,
) {
    /** True once initial lock-in has passed and the current SQI window is artifact-free. */
    val hasCleanSqi: Boolean
        get() = isLocked && !isArtifact && (sqi ?: 0.0) >= PpgDspEngine.DEFAULT_SQI_THRESHOLD
}

/**
 * Shared ref-counted controller for YCBT `03 0b 02 04` (`mulPpgStart`) / `03 0b 00 04` (`mulPpgStop`)
 * and the resulting `06 0f` [RingDecodedEvent.MulPpgWaveform] stream.
 *
 * Multiple consumers (e.g. Live Workout + Spot Measure modal) register distinct [token] strings via
 * [acquire] and [release]. The hardware start command is issued only on the `0 -> 1` transition,
 * and the hardware stop command is issued only on `1 -> 0` while the YCBT link is still active.
 * Disconnecting automatically resets active consumers and DSP state without queuing commands onto a
 * dead link.
 */
class RawPpgStreamController(
    private val bleState: StateFlow<RingBLEClient.BLEState>,
    private val sendCommand: (ByteArray) -> Unit,
    private val busEvents: Flow<PulseEvent> = PulseEventBus.events,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val lockInSeconds: Double = DEFAULT_LOCK_IN_SECONDS,
    private val engine: PpgDspEngine = PpgDspEngine(),
) {
    private val lock = Any()
    private val activeTokens = linkedSetOf<String>()
    private var streamStartedAtMs: Long? = null

    private val _state = MutableStateFlow(initialStateFor(bleState.value))
    val state: StateFlow<RawPpgLiveState> = _state.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            bleState.collect { ble -> handleBleState(ble) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            busEvents.collect { event ->
                if (event is PulseEvent.RawPacket && event.decoded is RingDecodedEvent.MulPpgWaveform) {
                    handleWaveform(event.decoded)
                }
            }
        }
    }

    val isSupportedAndConnected: Boolean
        get() = isReady(bleState.value)

    /**
     * Acquire the raw PPG stream for [token]. Idempotent for an already-held [token].
     * Sends [YCBTWaveControl.startMulPpg] only when transitioning from 0 to 1 consumer.
     * Returns `false` (without modifying state) if no YCBT-compatible ring is currently connected.
     */
    fun acquire(token: String): Boolean {
        val ble = bleState.value
        if (!isReady(ble)) return false

        var shouldSendStart = false
        synchronized(lock) {
            if (!isReady(bleState.value)) return false
            if (token in activeTokens) return true
            val wasEmpty = activeTokens.isEmpty()
            activeTokens.add(token)
            if (wasEmpty) {
                engine.reset()
                streamStartedAtMs = clockMillis()
                shouldSendStart = true
                _state.value = RawPpgLiveState(
                    isSupported = true,
                    isConnected = true,
                    isStreaming = true,
                    activeConsumerCount = activeTokens.size,
                )
            } else {
                _state.update {
                    it.copy(
                        isSupported = true,
                        isConnected = true,
                        isStreaming = true,
                        activeConsumerCount = activeTokens.size,
                    )
                }
            }
        }
        if (shouldSendStart) {
            sendCommand(YCBTWaveControl.startMulPpg())
        }
        return true
    }

    /**
     * Release [token]. Sends [YCBTWaveControl.stopMulPpg] only when the last consumer releases
     * while the ring is still connected.
     */
    fun release(token: String) {
        var shouldSendStop = false
        synchronized(lock) {
            if (!activeTokens.remove(token)) return
            if (activeTokens.isEmpty()) {
                shouldSendStop = isReady(bleState.value)
                resetStreamingLocked(bleState.value)
            } else {
                _state.update { it.copy(activeConsumerCount = activeTokens.size) }
            }
        }
        if (shouldSendStop) {
            sendCommand(YCBTWaveControl.stopMulPpg())
        }
    }

    private fun handleBleState(ble: RingBLEClient.BLEState) {
        val supported = ble.activeDeviceType?.usesYcbtProtocol == true
        val connected = ble.connectionState == RingConnectionState.CONNECTED
        val ready = supported && connected
        synchronized(lock) {
            if (!ready && activeTokens.isNotEmpty()) {
                activeTokens.clear()
                resetStreamingLocked(ble)
            } else {
                _state.update {
                    it.copy(
                        isSupported = supported,
                        isConnected = connected,
                    )
                }
            }
        }
    }

    /**
     * Flushes any trailing partial-step SQI / lookahead beats in the DSP engine before settling
     * a measurement, updating and returning the latest [RawPpgLiveState].
     */
    fun flush(): RawPpgLiveState {
        synchronized(lock) {
            if (activeTokens.isEmpty()) return _state.value
            val dsp = engine.flush()
            val updated = buildLiveStateLocked(dsp)
            _state.value = updated
            return updated
        }
    }

    private fun handleWaveform(frame: RingDecodedEvent.MulPpgWaveform) {
        synchronized(lock) {
            if (activeTokens.isEmpty()) return
            val dsp = engine.ingest(frame)
            _state.value = buildLiveStateLocked(dsp)
        }
    }

    private fun buildLiveStateLocked(dsp: PpgDspEngine.PpgDspState): RawPpgLiveState {
        val wallElapsedSec = streamStartedAtMs
            ?.let { ((clockMillis() - it).coerceAtLeast(0L)) / 1000.0 }
            ?: 0.0
        val sampleElapsedSec = dsp.sampleCount / engine.sampleRateHz
        val elapsedSec = maxOf(wallElapsedSec, sampleElapsedSec)
        val locked = elapsedSec >= lockInSeconds && dsp.sqi != null
        val ble = bleState.value
        return RawPpgLiveState(
            isSupported = ble.activeDeviceType?.usesYcbtProtocol == true,
            isConnected = ble.connectionState == RingConnectionState.CONNECTED,
            isStreaming = true,
            activeConsumerCount = activeTokens.size,
            elapsedSeconds = elapsedSec,
            isLocked = locked,
            sqi = dsp.sqi,
            isArtifact = dsp.isArtifact,
            latestHrBpm = dsp.latestHrBpm,
            meanHrBpm = dsp.meanHrBpm,
            rmssdMs = dsp.rmssdMs,
            sdnnMs = dsp.sdnnMs,
            totalBeats = dsp.totalBeats,
            recentWaveform = dsp.recentWaveform,
            validBeats = dsp.validBeats,
            sampleCount = dsp.sampleCount,
        )
    }

    private fun resetStreamingLocked(ble: RingBLEClient.BLEState) {
        streamStartedAtMs = null
        engine.reset()
        _state.value = initialStateFor(ble)
    }

    private fun isReady(ble: RingBLEClient.BLEState): Boolean =
        ble.connectionState == RingConnectionState.CONNECTED &&
            ble.activeDeviceType?.usesYcbtProtocol == true

    private fun initialStateFor(ble: RingBLEClient.BLEState): RawPpgLiveState =
        RawPpgLiveState(
            isSupported = ble.activeDeviceType?.usesYcbtProtocol == true,
            isConnected = ble.connectionState == RingConnectionState.CONNECTED,
        )

    companion object {
        const val DEFAULT_LOCK_IN_SECONDS = 6.0
        const val TOKEN_WORKOUT = "live_workout"
        const val TOKEN_SPOT_MEASURE = "spot_measure_raw_ppg"
        const val TOKEN_SPO2_WEAR_PRECHECK = "spo2_wear_precheck"
    }
}
