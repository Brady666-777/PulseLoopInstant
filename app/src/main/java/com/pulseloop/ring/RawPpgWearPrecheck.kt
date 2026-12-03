package com.pulseloop.ring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class WearPrecheckOutcome {
    /** Confirmed physiological pulse (clean Green-IR SQI + >=2 valid beats + real AC amplitude). */
    VERIFIED_WORN,
    /** Ring accepted `03 0b` MulPPG, but no physiological pulse was detected (e.g. desk / loose fit). */
    NOT_WORN,
    /** Ring BLE link dropped during pre-check. */
    DISCONNECTED,
    /** Pre-check does not apply (non-YCBT, stream already owned by another feature, or `03 0b` unsupported). */
    SKIPPED,
}

/**
 * Live-pulse wear gate for YCBT on-demand SpO₂ measurements.
 *
 * Some JieLi/YCBT ring firmwares (e.g. Smart Ring 9676 FW 1.18) validate `03 2f 01 02` (SpO₂)
 * wear state using only static optical DC reflectance and clamp noisy non-pulsatile readings to
 * 97–99% + `SUCCESS`, causing a ring resting on a wooden desk to report a fake 99% SpO₂ reading.
 *
 * Before starting `03 2f 01 02`, this gate briefly acquires the ring's `03 0b 02 04` (MulPPG
 * Green+IR @ 25 Hz) stream through [RawPpgStreamController] and verifies a real physiological
 * pulse via [PpgDspEngine] (clean Green–IR SQI, >= 2 jump-filtered beats, physiological HR, and
 * non-trivial bandpass AC amplitude). If the ring explicitly rejects `03 0b`, the gate fails open
 * ([WearPrecheckOutcome.SKIPPED]) so unrelated YCBT rings without `03 0b` remain unaffected.
 */
object RawPpgWearPrecheck {
    const val DEFAULT_MAX_WAIT_MS: Long = 12_000L
    const val DEFAULT_NO_FRAME_TIMEOUT_MS: Long = 7_000L
    const val DEFAULT_POLL_INTERVAL_MS: Long = 250L
    const val DEFAULT_POST_STOP_SETTLE_MS: Long = 500L
    /** Extra seconds budgeted into the SpO₂ countdown UI when the YCBT pre-check will run. */
    const val COUNTDOWN_ALLOWANCE_SECONDS: Int = 10

    const val MIN_VERIFIED_BEATS: Int = 2
    const val MIN_WAVEFORM_SAMPLES: Int = 25
    const val MIN_GREEN_BP_PEAK_TO_PEAK: Float = 15.0f
    private val VALID_HR_RANGE = 40.0..220.0

    /**
     * Pure predicate: returns `true` only when [state] proves a live physiological pulse on a
     * worn finger rather than static surface reflectance or electronic noise.
     */
    fun isLivePulseVerified(state: RawPpgLiveState): Boolean {
        if (!state.isStreaming || !state.isLocked || !state.hasCleanSqi) return false
        if (state.totalBeats < MIN_VERIFIED_BEATS) return false
        val hr = state.meanHrBpm ?: state.latestHrBpm ?: return false
        if (hr !in VALID_HR_RANGE) return false
        if (state.recentWaveform.size < MIN_WAVEFORM_SAMPLES) return false

        var minVal = Float.POSITIVE_INFINITY
        var maxVal = Float.NEGATIVE_INFINITY
        for (sample in state.recentWaveform) {
            if (sample < minVal) minVal = sample
            if (sample > maxVal) maxVal = sample
        }
        return (maxVal - minVal) >= MIN_GREEN_BP_PEAK_TO_PEAK
    }

    /**
     * Returns `true` if [event] is an incoming YCBT `03 0b` (`appControlWave`) reply carrying a
     * non-zero error/rejection status byte.
     */
    fun isWaveControlRejection(event: PulseEvent.RawPacket): Boolean {
        if (event.direction != PacketDirection.INCOMING) return false
        val raw = event.data
        if (raw.size < 5) return false
        val group = raw[0].toInt() and 0xFF
        val cmd = raw[1].toInt() and 0xFF
        if (group != YCBTGroup.APP_CONTROL || cmd != YCBTCommand.WAVE_CONTROL) return false
        val status = raw[4].toInt() and 0xFF
        return status != 0x00
    }

    suspend fun verifyWorn(
        controller: RawPpgStreamController,
        busEvents: Flow<PulseEvent> = PulseEventBus.events,
        maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
        noFrameTimeoutMs: Long = DEFAULT_NO_FRAME_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        postStopSettleMs: Long = DEFAULT_POST_STOP_SETTLE_MS,
    ): WearPrecheckOutcome {
        if (!controller.isSupportedAndConnected) return WearPrecheckOutcome.SKIPPED
        // Never disrupt an active consumer (e.g. Live Workout or Raw PPG Spot Dialog).
        if (controller.state.value.activeConsumerCount > 0) return WearPrecheckOutcome.SKIPPED

        val waveRejected = AtomicBoolean(false)
        var outcome: WearPrecheckOutcome = WearPrecheckOutcome.NOT_WORN

        coroutineScope {
            val rejectionWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                busEvents.collect { event ->
                    if (event is PulseEvent.RawPacket && isWaveControlRejection(event)) {
                        waveRejected.set(true)
                    }
                }
            }

            if (!controller.acquire(RawPpgStreamController.TOKEN_SPO2_WEAR_PRECHECK)) {
                rejectionWatcher.cancel()
                outcome = WearPrecheckOutcome.SKIPPED
                return@coroutineScope
            }

            try {
                var elapsedMs = 0L
                var decided = false
                while (elapsedMs < maxWaitMs) {
                    if (!controller.isSupportedAndConnected) {
                        outcome = WearPrecheckOutcome.DISCONNECTED
                        decided = true
                        break
                    }
                    if (waveRejected.get()) {
                        outcome = WearPrecheckOutcome.SKIPPED
                        decided = true
                        break
                    }
                    val snap = controller.state.value
                    if (isLivePulseVerified(snap)) {
                        outcome = WearPrecheckOutcome.VERIFIED_WORN
                        decided = true
                        break
                    }
                    if (elapsedMs >= noFrameTimeoutMs && snap.sampleCount == 0L) {
                        outcome = WearPrecheckOutcome.NOT_WORN
                        decided = true
                        break
                    }
                    val step = minOf(pollIntervalMs, maxWaitMs - elapsedMs)
                    delay(step)
                    elapsedMs += step
                }

                if (!decided) {
                    outcome = when {
                        !controller.isSupportedAndConnected -> WearPrecheckOutcome.DISCONNECTED
                        waveRejected.get() -> WearPrecheckOutcome.SKIPPED
                        isLivePulseVerified(controller.flush()) -> WearPrecheckOutcome.VERIFIED_WORN
                        else -> WearPrecheckOutcome.NOT_WORN
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                rejectionWatcher.cancel()
                controller.release(RawPpgStreamController.TOKEN_SPO2_WEAR_PRECHECK)
            }
        }

        // Give the ring's optical AFE a brief settle window after `03 0b 00 04` before `03 2f 01 02`.
        if (outcome == WearPrecheckOutcome.VERIFIED_WORN && postStopSettleMs > 0L) {
            delay(postStopSettleMs)
            if (!controller.isSupportedAndConnected) return WearPrecheckOutcome.DISCONNECTED
        }
        return outcome
    }
}
