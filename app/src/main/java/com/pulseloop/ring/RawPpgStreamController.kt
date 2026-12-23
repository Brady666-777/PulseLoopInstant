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

/** Active optical LED configuration for the `06 0f` MulPPG stream. */
enum class RawPpgMode {
    /** Green + IR (`sampleType = 0x05`, 25 Hz or 100 Hz) for HR / HRV / Respiratory Rate / live workout. */
    GREEN_IR,
    /** Red + IR (`sampleType = 0x06`, configured via `03 f9`, 25 Hz or 100 Hz) for optical SpO₂ computation. */
    RED_IR,
    /** High-rate Green + IR (`03 f8` 100 Hz) for pulse-wave morphology & arterial elasticity analysis. */
    GREEN_IR_100HZ,
}

/**
 * Real-time UI/service snapshot produced by [RawPpgStreamController] from `06 0f` MulPPG frames.
 */
data class RawPpgLiveState(
    val isSupported: Boolean = false,
    val isConnected: Boolean = false,
    val isStreaming: Boolean = false,
    val mode: RawPpgMode = RawPpgMode.GREEN_IR,
    val effectiveSampleRateHz: Double = PpgDspEngine.DEFAULT_SAMPLE_RATE_HZ,
    val activeConsumerCount: Int = 0,
    val elapsedSeconds: Double = 0.0,
    val isLocked: Boolean = false,
    val sqi: Double? = null,
    val isArtifact: Boolean = false,
    val latestHrBpm: Double? = null,
    val meanHrBpm: Double? = null,
    val meanIbiMs: Double? = null,
    val rmssdMs: Double? = null,
    val sdnnMs: Double? = null,
    val pnn50Percent: Double? = null,
    val respiratoryRateBrpm: Double? = null,
    val totalBeats: Int = 0,
    val cleanSqiWindowCount: Int = 0,
    val totalSqiWindowCount: Int = 0,
    val cleanWindowCoverage: Double? = null,
    val recentWaveform: List<Float> = emptyList(),
    val recentRedWaveform: List<Float> = emptyList(),
    val validBeats: List<PpgDspEngine.BeatOutput> = emptyList(),
    val sampleCount: Long = 0L,
    val latestSpo2Percent: Double? = null,
    val medianSpo2Percent: Double? = null,
    val latestRatioR: Double? = null,
    val medianRatioR: Double? = null,
    val irPiPercent: Double? = null,
    val redPiPercent: Double? = null,
    val spo2CalibrationOffsetPercent: Double = 0.0,
    val vascular: PpgVascularDspEngine.VascularDspState? = null,
    val wearRejected: Boolean = false,
    val sensorFault: Boolean = false,
) {
    /** True once initial lock-in has passed and the current SQI window is artifact-free. */
    val hasCleanSqi: Boolean
        get() = isLocked && !isArtifact && (sqi ?: 0.0) >= PpgDspEngine.DEFAULT_SQI_THRESHOLD
}

/**
 * Shared ref-counted controller for YCBT `03 0b 02 04` (`mulPpgStart`) / `03 0b 00 04` (`mulPpgStop`),
 * optional `03 f9` LED mode switching (`GREEN_IR` vs `RED_IR`), optional `03 f8` sample-rate
 * switching (`25 Hz` vs `100 Hz`), and the resulting `06 0f` [RingDecodedEvent.MulPpgWaveform] stream.
 *
 * Multiple consumers (e.g. Live Workout + Spot Measure modal) register distinct [token] strings via
 * [acquire] and [release]. The hardware start command is issued only on the `0 -> 1` transition,
 * and the hardware stop command is issued only on `1 -> 0` while the YCBT link is still active.
 * Acquiring `RED_IR` or `100 Hz` automatically restores Green + IR (`03 f9`) and `25 Hz` (`03 f8`)
 * when the last consumer releases. Disconnecting automatically resets active consumers and DSP
 * state without queuing commands onto a dead link.
 */
class RawPpgStreamController(
    private val bleState: StateFlow<RingBLEClient.BLEState>,
    private val sendCommand: (ByteArray) -> Unit,
    private val busEvents: Flow<PulseEvent> = PulseEventBus.events,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val lockInSeconds: Double = DEFAULT_LOCK_IN_SECONDS,
    private val engine: PpgDspEngine = PpgDspEngine(),
    private val spo2Engine: RawSpo2DspEngine = RawSpo2DspEngine(),
    private val vascularEngine: PpgVascularDspEngine = PpgVascularDspEngine(),
    private val logger: (String) -> Unit = {},
) {
    private val lock = Any()
    private val activeTokens = linkedSetOf<String>()
    private var activeMode: RawPpgMode = RawPpgMode.GREEN_IR
    private var activeRequestedSampleRateHz: Int = 25
    private var ringConfiguredRedIr: Boolean = false
    private var ringConfigured100Hz: Boolean = false
    private var streamStartedAtMs: Long? = null

    private var rateProbeLocked: Boolean = true
    private var rateProbeFirstFrameMs: Long? = null
    private var rateProbeSamplesAfterFirst: Int = 0
    private val rateProbeBuffer = ArrayList<RingDecodedEvent.MulPpgWaveform>()

    private val _state = MutableStateFlow(initialStateFor(bleState.value))
    val state: StateFlow<RawPpgLiveState> = _state.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            bleState.collect { ble -> handleBleState(ble) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            busEvents.collect { event ->
                if (event is PulseEvent.RawPacket) {
                    when (val decoded = event.decoded) {
                        is RingDecodedEvent.MulPpgWaveform -> handleWaveform(decoded)
                        is RingDecodedEvent.PpgWearStatus -> handleWearStatus(decoded)
                        else -> Unit
                    }
                }
            }
        }
    }

    val isSupportedAndConnected: Boolean
        get() = isReady(bleState.value)

    fun setSpo2CalibrationOffset(offsetPercent: Double) {
        synchronized(lock) {
            spo2Engine.setCalibrationOffset(offsetPercent)
            if (activeTokens.isNotEmpty() && activeMode == RawPpgMode.RED_IR) {
                _state.value = buildSpo2LiveStateLocked(spo2Engine.snapshot())
            } else {
                _state.update { it.copy(spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset()) }
            }
        }
    }

    fun getSpo2CalibrationOffset(): Double = synchronized(lock) { spo2Engine.getCalibrationOffset() }

    fun configureVascularProfile(heightMeters: Double?, ageYears: Int?) {
        synchronized(lock) {
            vascularEngine.userHeightMeters = heightMeters
            vascularEngine.userAgeYears = ageYears
        }
    }

    /**
     * Acquire the raw PPG stream for [token] in [mode] at [requestedSampleRateHz] (`25` or `100`).
     * Idempotent for an already-held [token] of the same [mode] and rate. Rejects acquisition
     * (`false`) if another consumer already holds a different [mode] or sample rate, or if no
     * YCBT-compatible ring is currently connected.
     */
    fun acquire(
        token: String,
        mode: RawPpgMode = RawPpgMode.GREEN_IR,
        requestedSampleRateHz: Int = defaultSampleRateFor(mode),
    ): Boolean {
        val ble = bleState.value
        if (!isReady(ble)) return false
        val normalizedRate = if (mode == RawPpgMode.GREEN_IR_100HZ || requestedSampleRateHz >= 100) 100 else 25

        val commandsToSend = mutableListOf<ByteArray>()
        synchronized(lock) {
            if (!isReady(bleState.value)) return false
            if (activeTokens.isNotEmpty() && (activeMode != mode || activeRequestedSampleRateHz != normalizedRate)) {
                return false
            }
            if (token in activeTokens) return true
            val wasEmpty = activeTokens.isEmpty()
            activeTokens.add(token)
            if (wasEmpty) {
                activeMode = mode
                activeRequestedSampleRateHz = normalizedRate
                val use100Hz = normalizedRate == 100
                val targetRateDouble = normalizedRate.toDouble()
                engine.setSampleRateHz(if (mode == RawPpgMode.GREEN_IR) targetRateDouble else PpgDspEngine.DEFAULT_SAMPLE_RATE_HZ)
                spo2Engine.setSampleRateHz(if (mode == RawPpgMode.RED_IR) targetRateDouble else RawSpo2DspEngine.DEFAULT_SAMPLE_RATE_HZ)
                vascularEngine.setSampleRateHz(if (mode == RawPpgMode.GREEN_IR_100HZ) targetRateDouble else PpgVascularDspEngine.DEFAULT_SAMPLE_RATE_HZ)
                resetRateProbeLocked(enableProbe = use100Hz)
                streamStartedAtMs = clockMillis()

                if (use100Hz) {
                    commandsToSend.add(YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_100_HZ))
                    ringConfigured100Hz = true
                } else if (ringConfigured100Hz) {
                    commandsToSend.add(YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_25_HZ))
                    ringConfigured100Hz = false
                }

                when (mode) {
                    RawPpgMode.RED_IR -> {
                        commandsToSend.add(YCBTWaveControl.configurePpgRedIr())
                        commandsToSend.add(YCBTWaveControl.startMulPpg())
                        ringConfiguredRedIr = true
                    }
                    RawPpgMode.GREEN_IR, RawPpgMode.GREEN_IR_100HZ -> {
                        if (ringConfiguredRedIr) {
                            commandsToSend.add(YCBTWaveControl.configurePpgGreenIr())
                            ringConfiguredRedIr = false
                        }
                        commandsToSend.add(YCBTWaveControl.startMulPpg())
                    }
                }
                logger("acquire token=$token mode=$mode rate=${normalizedRate}Hz cmds=${commandsToSend.size}")
                _state.value = RawPpgLiveState(
                    isSupported = true,
                    isConnected = true,
                    isStreaming = true,
                    mode = mode,
                    effectiveSampleRateHz = targetRateDouble,
                    activeConsumerCount = activeTokens.size,
                    spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset(),
                )
            } else {
                _state.update {
                    it.copy(
                        isSupported = true,
                        isConnected = true,
                        isStreaming = true,
                        mode = activeMode,
                        activeConsumerCount = activeTokens.size,
                    )
                }
            }
        }
        for (cmd in commandsToSend) {
            sendCommand(cmd)
        }
        return true
    }

    /**
     * Release [token]. Sends [YCBTWaveControl.stopMulPpg] (and restores Green + IR or 25 Hz
     * sample rate when releasing a `RED_IR` or `100 Hz` session) only when the last consumer
     * releases while the ring is still connected.
     */
    fun release(token: String) {
        val commandsToSend = mutableListOf<ByteArray>()
        synchronized(lock) {
            if (!activeTokens.remove(token)) return
            if (activeTokens.isEmpty()) {
                val connected = isReady(bleState.value)
                val wasRedIr = activeMode == RawPpgMode.RED_IR
                val was100Hz = ringConfigured100Hz
                if (connected) {
                    commandsToSend.add(YCBTWaveControl.stopMulPpg())
                    if (wasRedIr) {
                        commandsToSend.add(YCBTWaveControl.configurePpgGreenIr())
                        ringConfiguredRedIr = false
                    }
                    if (was100Hz) {
                        commandsToSend.add(YCBTWaveControl.configureSampleRate(YCBTWaveControl.SAMPLE_TYPE_PPG, YCBTWaveControl.SAMPLE_RATE_25_HZ))
                        ringConfigured100Hz = false
                    }
                }
                resetStreamingLocked(bleState.value)
            } else {
                _state.update { it.copy(activeConsumerCount = activeTokens.size) }
            }
        }
        for (cmd in commandsToSend) {
            sendCommand(cmd)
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
     * Flushes any trailing partial-step SQI / lookahead beats in the active DSP engine before
     * settling a measurement, updating and returning the latest [RawPpgLiveState].
     */
    fun flush(): RawPpgLiveState {
        synchronized(lock) {
            if (activeTokens.isEmpty()) return _state.value
            val updated = when (activeMode) {
                RawPpgMode.GREEN_IR -> buildLiveStateLocked(engine.flush())
                RawPpgMode.RED_IR -> buildSpo2LiveStateLocked(spo2Engine.flush())
                RawPpgMode.GREEN_IR_100HZ -> buildVascularLiveStateLocked(vascularEngine.flush())
            }
            _state.value = updated
            return updated
        }
    }

    /**
     * Resets the active DSP engine and elapsed timer in-place without stopping or restarting the
     * ring's optical LED stream. Lets the user keep the Red LED lit while positioning and shielding
     * the sensor, then start a clean timed capture from zero without dropping the hardware link.
     */
    fun resetActiveDsp(token: String): Boolean {
        synchronized(lock) {
            if (token !in activeTokens) return false
            if (!isReady(bleState.value)) return false
            if (_state.value.wearRejected) return false
            when (activeMode) {
                RawPpgMode.GREEN_IR -> engine.reset()
                RawPpgMode.RED_IR -> spo2Engine.reset()
                RawPpgMode.GREEN_IR_100HZ -> vascularEngine.reset()
            }
            if (!rateProbeLocked) {
                rateProbeFirstFrameMs = null
                rateProbeSamplesAfterFirst = 0
                rateProbeBuffer.clear()
            }
            streamStartedAtMs = clockMillis()
            val activeRate = activeEngineRateLocked()
            logger("resetActiveDsp token=$token mode=$activeMode rate=${activeRate.toInt()}Hz")
            _state.value = RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                mode = activeMode,
                effectiveSampleRateHz = activeRate,
                activeConsumerCount = activeTokens.size,
                spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset(),
            )
            return true
        }
    }

    private fun handleWaveform(frame: RingDecodedEvent.MulPpgWaveform) {
        synchronized(lock) {
            if (activeTokens.isEmpty()) return
            _state.value = ingestWithRateProbeLocked(frame)
        }
    }

    private fun handleWearStatus(status: RingDecodedEvent.PpgWearStatus) {
        synchronized(lock) {
            if (activeTokens.isEmpty()) return
            if (!status.isWorn) {
                logger("wear check rejected by ring (03 14): ecg=${status.ecgStatus} ppg=${status.ppgStatus}")
                _state.update {
                    it.copy(
                        isStreaming = false,
                        wearRejected = true,
                        sensorFault = status.isSensorFault,
                    )
                }
            }
        }
    }

    /**
     * Ingests a `06 0f` frame into the active DSP engine while measuring actual hardware arrival
     * rate during the first ~2 s of any 100 Hz session. If firmware caps throughput at 50 Hz or
     * 25 Hz instead of 100 Hz, switches the active engine's SOS filter and replays buffered frames.
     */
    private fun ingestWithRateProbeLocked(frame: RingDecodedEvent.MulPpgWaveform): RawPpgLiveState {
        if (!rateProbeLocked) {
            val nowMs = clockMillis()
            val sampleCount = when (activeMode) {
                RawPpgMode.RED_IR -> minOf(frame.red.size, frame.ir.size)
                RawPpgMode.GREEN_IR, RawPpgMode.GREEN_IR_100HZ -> minOf(frame.green.size, frame.ir.size)
            }
            if (rateProbeBuffer.size < MAX_PROBE_FRAMES) {
                rateProbeBuffer.add(frame)
            }
            val firstMs = rateProbeFirstFrameMs
            if (firstMs == null) {
                rateProbeFirstFrameMs = nowMs
            } else {
                rateProbeSamplesAfterFirst += sampleCount
                val elapsedMs = nowMs - firstMs
                if (elapsedMs >= RATE_PROBE_WINDOW_MS && rateProbeSamplesAfterFirst > 0) {
                    val measuredHz = rateProbeSamplesAfterFirst / (elapsedMs / 1000.0)
                    val snappedHz = PpgDspEngine.snapSupportedRate(measuredHz)
                    rateProbeLocked = true
                    logger(
                        "rate probe ($activeMode): measured=${"%.1f".format(measuredHz)}Hz -> snapped=${snappedHz.toInt()}Hz " +
                            "(frames=${rateProbeBuffer.size}, samples=$rateProbeSamplesAfterFirst, dt=${elapsedMs}ms)",
                    )
                    val currentRate = activeEngineRateLocked()
                    if (snappedHz != currentRate) {
                        val replayed = replayBufferedFramesAtRateLocked(snappedHz)
                        rateProbeBuffer.clear()
                        return replayed
                    }
                    rateProbeBuffer.clear()
                }
            }
        }
        return when (activeMode) {
            RawPpgMode.GREEN_IR -> buildLiveStateLocked(engine.ingest(frame))
            RawPpgMode.RED_IR -> buildSpo2LiveStateLocked(spo2Engine.ingest(frame))
            RawPpgMode.GREEN_IR_100HZ -> buildVascularLiveStateLocked(vascularEngine.ingest(frame))
        }
    }

    private fun activeEngineRateLocked(): Double = when (activeMode) {
        RawPpgMode.GREEN_IR -> engine.sampleRateHz
        RawPpgMode.RED_IR -> spo2Engine.sampleRateHz
        RawPpgMode.GREEN_IR_100HZ -> vascularEngine.sampleRateHz
    }

    private fun replayBufferedFramesAtRateLocked(snappedHz: Double): RawPpgLiveState = when (activeMode) {
        RawPpgMode.GREEN_IR -> {
            engine.setSampleRateHz(snappedHz)
            var last = engine.snapshot()
            for (f in rateProbeBuffer) last = engine.ingest(f)
            buildLiveStateLocked(last)
        }
        RawPpgMode.RED_IR -> {
            spo2Engine.setSampleRateHz(snappedHz)
            var last = spo2Engine.snapshot()
            for (f in rateProbeBuffer) last = spo2Engine.ingest(f)
            buildSpo2LiveStateLocked(last)
        }
        RawPpgMode.GREEN_IR_100HZ -> {
            vascularEngine.setSampleRateHz(snappedHz)
            var last = vascularEngine.snapshot()
            for (f in rateProbeBuffer) last = vascularEngine.ingest(f)
            buildVascularLiveStateLocked(last)
        }
    }

    private fun resetRateProbeLocked(enableProbe: Boolean) {
        rateProbeLocked = !enableProbe
        rateProbeFirstFrameMs = null
        rateProbeSamplesAfterFirst = 0
        rateProbeBuffer.clear()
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
            mode = RawPpgMode.GREEN_IR,
            effectiveSampleRateHz = engine.sampleRateHz,
            activeConsumerCount = activeTokens.size,
            elapsedSeconds = elapsedSec,
            isLocked = locked,
            sqi = dsp.sqi,
            isArtifact = dsp.isArtifact,
            latestHrBpm = dsp.latestHrBpm,
            meanHrBpm = dsp.meanHrBpm,
            meanIbiMs = dsp.meanIbiMs,
            rmssdMs = dsp.rmssdMs,
            sdnnMs = dsp.sdnnMs,
            pnn50Percent = dsp.pnn50Percent,
            respiratoryRateBrpm = dsp.respiratoryRateBrpm,
            totalBeats = dsp.totalBeats,
            cleanSqiWindowCount = dsp.cleanSqiWindowCount,
            totalSqiWindowCount = dsp.totalSqiWindowCount,
            cleanWindowCoverage = dsp.cleanWindowCoverage,
            recentWaveform = dsp.recentWaveform,
            validBeats = dsp.validBeats,
            sampleCount = dsp.sampleCount,
            spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset(),
        )
    }

    private fun buildSpo2LiveStateLocked(dsp: RawSpo2DspEngine.RawSpo2DspState): RawPpgLiveState {
        val wallElapsedSec = streamStartedAtMs
            ?.let { ((clockMillis() - it).coerceAtLeast(0L)) / 1000.0 }
            ?: 0.0
        val sampleElapsedSec = dsp.sampleCount / spo2Engine.sampleRateHz
        val elapsedSec = maxOf(wallElapsedSec, sampleElapsedSec)
        val locked = elapsedSec >= lockInSeconds && dsp.sqi != null
        val ble = bleState.value
        return RawPpgLiveState(
            isSupported = ble.activeDeviceType?.usesYcbtProtocol == true,
            isConnected = ble.connectionState == RingConnectionState.CONNECTED,
            isStreaming = true,
            mode = RawPpgMode.RED_IR,
            effectiveSampleRateHz = spo2Engine.sampleRateHz,
            activeConsumerCount = activeTokens.size,
            elapsedSeconds = elapsedSec,
            isLocked = locked,
            sqi = dsp.sqi,
            isArtifact = dsp.isArtifact,
            cleanSqiWindowCount = dsp.cleanWindowCount,
            totalSqiWindowCount = dsp.totalWindowCount,
            cleanWindowCoverage = dsp.cleanWindowCoverage,
            recentWaveform = dsp.recentIrWaveform,
            recentRedWaveform = dsp.recentRedWaveform,
            sampleCount = dsp.sampleCount,
            latestSpo2Percent = dsp.latestSpo2Percent,
            medianSpo2Percent = dsp.medianSpo2Percent,
            latestRatioR = dsp.latestRatioR,
            medianRatioR = dsp.medianRatioR,
            irPiPercent = dsp.irPiPercent,
            redPiPercent = dsp.redPiPercent,
            spo2CalibrationOffsetPercent = dsp.calibrationOffsetPercent,
        )
    }

    private fun buildVascularLiveStateLocked(dsp: PpgVascularDspEngine.VascularDspState): RawPpgLiveState {
        val wallElapsedSec = streamStartedAtMs
            ?.let { ((clockMillis() - it).coerceAtLeast(0L)) / 1000.0 }
            ?: 0.0
        val sampleElapsedSec = dsp.sampleCount / vascularEngine.sampleRateHz
        val elapsedSec = maxOf(wallElapsedSec, sampleElapsedSec)
        val locked = elapsedSec >= lockInSeconds && dsp.sqi != null
        val ble = bleState.value
        return RawPpgLiveState(
            isSupported = ble.activeDeviceType?.usesYcbtProtocol == true,
            isConnected = ble.connectionState == RingConnectionState.CONNECTED,
            isStreaming = true,
            mode = RawPpgMode.GREEN_IR_100HZ,
            effectiveSampleRateHz = dsp.effectiveSampleRateHz,
            activeConsumerCount = activeTokens.size,
            elapsedSeconds = elapsedSec,
            isLocked = locked,
            sqi = dsp.sqi,
            isArtifact = dsp.isArtifact,
            meanHrBpm = dsp.meanHrBpm,
            totalBeats = dsp.cleanBeatCount,
            recentWaveform = dsp.recentWaveform,
            sampleCount = dsp.sampleCount,
            spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset(),
            vascular = dsp,
        )
    }

    private fun resetStreamingLocked(ble: RingBLEClient.BLEState) {
        streamStartedAtMs = null
        activeMode = RawPpgMode.GREEN_IR
        activeRequestedSampleRateHz = 25
        engine.reset()
        spo2Engine.reset()
        vascularEngine.reset()
        resetRateProbeLocked(enableProbe = false)
        _state.value = initialStateFor(ble)
    }

    private fun isReady(ble: RingBLEClient.BLEState): Boolean =
        ble.connectionState == RingConnectionState.CONNECTED &&
            ble.activeDeviceType?.usesYcbtProtocol == true

    private fun initialStateFor(ble: RingBLEClient.BLEState): RawPpgLiveState =
        RawPpgLiveState(
            isSupported = ble.activeDeviceType?.usesYcbtProtocol == true,
            isConnected = ble.connectionState == RingConnectionState.CONNECTED,
            spo2CalibrationOffsetPercent = spo2Engine.getCalibrationOffset(),
        )

    companion object {
        const val DEFAULT_LOCK_IN_SECONDS = 6.0
        const val RATE_PROBE_WINDOW_MS = 2000L
        const val MAX_PROBE_FRAMES = 40
        const val TOKEN_WORKOUT = "live_workout"
        const val TOKEN_SPOT_MEASURE = "spot_measure_raw_ppg"
        const val TOKEN_SPOT_SPO2 = "spot_measure_raw_spo2"
        const val TOKEN_SPOT_VASCULAR = "spot_measure_raw_vascular"
        const val TOKEN_SPO2_WEAR_PRECHECK = "spo2_wear_precheck"

        fun defaultSampleRateFor(mode: RawPpgMode): Int =
            if (mode == RawPpgMode.GREEN_IR_100HZ) 100 else 25
    }
}
