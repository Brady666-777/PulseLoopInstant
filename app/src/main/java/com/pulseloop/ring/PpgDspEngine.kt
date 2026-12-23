package com.pulseloop.ring

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin real-time PPG DSP engine (no Android framework dependencies).
 *
 * Pipeline calibrated against Smart Ring 9676 (`06 0f` MulPPG @ 25 Hz):
 *  1. Logical 25 Hz sample clock driven by 8-bit wrapping packet `seq`; packet-drop gaps
 *     split [segmentId], reset IIR filters, and discard 1.5 s of startup transient.
 *  2. Causal 3rd-order Butterworth bandpass filter (`0.5–3.5 Hz`, 3-section SOS biquad)
 *     with DC steady-state initialization per segment.
 *  3. 4 s sliding-window (1 s step) Green–IR AC Pearson correlation SQI gating (`< 0.85`
 *     marks window samples as motion artifact).
 *  4. `+Green BP` systolic-crest peak detection + 3-point parabolic sub-sample interpolation
 *     + physiological IBI filter (`350–1500 ms` and `> 20%` jump rejection guarded by a
 *     5-beat local median so a startup outlier cannot poison subsequent valid beats).
 */
class PpgDspEngine(
    sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
    val transientSeconds: Double = DEFAULT_TRANSIENT_SECONDS,
    val sqiWindowSeconds: Double = DEFAULT_SQI_WINDOW_SECONDS,
    val sqiStepSeconds: Double = DEFAULT_SQI_STEP_SECONDS,
    val sqiThreshold: Double = DEFAULT_SQI_THRESHOLD,
    val minPeakDistanceSeconds: Double = DEFAULT_MIN_PEAK_DISTANCE_SECONDS,
    val minIbiMs: Double = DEFAULT_MIN_IBI_MS,
    val maxIbiMs: Double = DEFAULT_MAX_IBI_MS,
    val maxIbiJumpRatio: Double = DEFAULT_MAX_IBI_JUMP_RATIO,
    val hrvWindowBeats: Int = DEFAULT_HRV_WINDOW_BEATS,
    val waveformWindowSamples: Int = DEFAULT_WAVEFORM_WINDOW_SAMPLES,
) {
    data class BeatOutput(
        val segmentId: Int,
        val runId: Int,
        val peakSampleIndex: Long,
        val peakTimeSec: Double,
        val ibiMs: Double,
        val hrBpm: Double,
    )

    data class SqiWindowOutput(
        val segmentId: Int,
        val startTimeSec: Double,
        val endTimeSec: Double,
        val sqi: Double,
        val isArtifact: Boolean,
    )

    data class PpgDspState(
        val segmentId: Int,
        val sampleCount: Long,
        val sqi: Double?,
        val isArtifact: Boolean,
        val latestBeat: BeatOutput?,
        val latestHrBpm: Double?,
        val meanHrBpm: Double?,
        val meanIbiMs: Double?,
        val sdnnMs: Double?,
        val rmssdMs: Double?,
        val pnn50Percent: Double?,
        val totalBeats: Int,
        val cleanSqiWindowCount: Int,
        val totalSqiWindowCount: Int,
        val cleanWindowCoverage: Double?,
        val artifactWindows: List<SqiWindowOutput>,
        val sqiWindows: List<SqiWindowOutput>,
        val validBeats: List<BeatOutput>,
        val rejectedIbisMs: List<Double>,
        val recentWaveform: List<Float> = emptyList(),
        /** On-device respiratory rate (breaths/min) fused from RSA (IBI) + RIIV (IR baseline) in 0.12–0.45 Hz. */
        val respiratoryRateBrpm: Double? = null,
    )

    internal data class HrvMetrics(
        val meanHrBpm: Double?,
        val meanIbiMs: Double?,
        val sdnnMs: Double?,
        val rmssdMs: Double?,
        val pnn50Percent: Double?,
    )

    private data class FilteredSample(
        val logicalIndex: Long,
        val timeSec: Double,
        val greenBp: Double,
        val irBp: Double,
        var isArtifact: Boolean = false,
    )

    private data class CandidatePeak(
        val segLocalIndex: Int,
        val logicalIndex: Long,
        val timeSec: Double,
        val amplitude: Double,
    )

    private data class CandidateIbi(
        val peakSampleIndex: Long,
        val peakTimeSec: Double,
        val ibiMs: Double,
        var rejected: Boolean = false,
    )

    var sampleRateHz: Double = snapSupportedRate(sampleRateHz)
        private set

    private var transientSamples = ceil(transientSeconds * this.sampleRateHz).toInt().coerceAtLeast(0)
    private var sqiWindowSamples = (sqiWindowSeconds * this.sampleRateHz).toInt().coerceAtLeast(10)
    private var sqiStepSamples = (sqiStepSeconds * this.sampleRateHz).toInt().coerceAtLeast(1)
    private var minPeakDistanceSamples = (minPeakDistanceSeconds * this.sampleRateHz).toInt().coerceAtLeast(1)
    private var troughLookSamples = (0.8 * this.sampleRateHz).toInt().coerceAtLeast(4)
    private var segSampleRetentionLimit = maxOf(
        DEFAULT_MAX_SEG_SAMPLES,
        sqiWindowSamples + troughLookSamples + ceil(maxIbiMs / 1000.0 * this.sampleRateHz).toInt() + 64,
    )
    private val maxRetainedBeats = maxOf(hrvWindowBeats, DEFAULT_MAX_RETAINED_BEATS)
    private val maxRetainedSqiWindows = DEFAULT_MAX_RETAINED_SQI_WINDOWS
    private val maxRetainedRejectedIbis = DEFAULT_MAX_RETAINED_REJECTED_IBIS
    private var maxWaveformSamples = computeWaveformSamples(waveformWindowSamples, this.sampleRateHz)

    private var greenFilter = SosCascade.forSampleRate(this.sampleRateHz)
    private var irFilter = SosCascade.forSampleRate(this.sampleRateHz)

    private var lastSeq: Int? = null
    private var lastPacketSize: Int = 0
    private var segmentId: Int = 0
    private var runId: Int = 0
    private var logicalSampleIndex: Long = 0L
    private var samplesInSegment: Int = 0

    private val segSamples = ArrayList<FilteredSample>()
    private var samplesSinceSqiEval: Int = 0
    private var sqiWindowsInSegment: Int = 0
    private var confirmedSampleCount: Int = 0
    private var nextPeakScanIdx: Int = 1

    private var stagedPeak: CandidatePeak? = null
    private var lastFinalizedPeak: CandidatePeak? = null
    private var artifactSinceLastFinalizedPeak: Boolean = false

    private val pendingRunIbis = ArrayList<CandidateIbi>()
    private var resolvedUpToInRun: Int = 0
    private var lastAcceptedIbiInRun: Double? = null

    private var latestSqi: Double? = null
    private var latestIsArtifact: Boolean = false
    private var totalBeatsCount: Int = 0
    private var totalSqiWindowsCount: Int = 0
    private var cleanSqiWindowsCount: Int = 0

    private val allSqiWindows = ArrayList<SqiWindowOutput>()
    private val allBeats = ArrayList<BeatOutput>()
    private val allRejectedIbis = ArrayList<Double>()
    private val recentGreenWaveform = ArrayDeque<Float>()

    // 5 Hz decimated raw IR baseline buffer for RIIV respiratory modulation (up to 60 s).
    private data class RespSample(val timeSec: Double, val value: Double)
    private var respDecimFactor = (this.sampleRateHz / RESP_TARGET_HZ).roundToInt().coerceAtLeast(1)
    private val respBuffer = ArrayDeque<RespSample>()
    private var respAccumSum: Double = 0.0
    private var respAccumCount: Int = 0
    private var lastArtifactTimeSec: Double = Double.NEGATIVE_INFINITY
    private var latestRespiratoryRateBrpm: Double? = null

    internal val debugSegSamplesSize: Int get() = segSamples.size
    internal val debugPendingRunIbisSize: Int get() = pendingRunIbis.size

    /**
     * Switches the DSP engine to the nearest supported sample rate (`25.0`, `50.0`, or `100.0` Hz),
     * installs the matching `0.5–3.5 Hz` 3rd-order Butterworth SOS cascade, and resets state.
     */
    fun setSampleRateHz(rateHz: Double) {
        sampleRateHz = snapSupportedRate(rateHz)
        transientSamples = ceil(transientSeconds * sampleRateHz).toInt().coerceAtLeast(0)
        sqiWindowSamples = (sqiWindowSeconds * sampleRateHz).toInt().coerceAtLeast(10)
        sqiStepSamples = (sqiStepSeconds * sampleRateHz).toInt().coerceAtLeast(1)
        minPeakDistanceSamples = (minPeakDistanceSeconds * sampleRateHz).toInt().coerceAtLeast(1)
        troughLookSamples = (0.8 * sampleRateHz).toInt().coerceAtLeast(4)
        segSampleRetentionLimit = maxOf(
            DEFAULT_MAX_SEG_SAMPLES,
            sqiWindowSamples + troughLookSamples + ceil(maxIbiMs / 1000.0 * sampleRateHz).toInt() + 64,
        )
        maxWaveformSamples = computeWaveformSamples(waveformWindowSamples, sampleRateHz)
        respDecimFactor = (sampleRateHz / RESP_TARGET_HZ).roundToInt().coerceAtLeast(1)
        greenFilter = SosCascade.forSampleRate(sampleRateHz)
        irFilter = SosCascade.forSampleRate(sampleRateHz)
        reset()
    }

    fun reset() {
        greenFilter.reset()
        irFilter.reset()
        lastSeq = null
        lastPacketSize = 0
        segmentId = 0
        runId = 0
        logicalSampleIndex = 0L
        samplesInSegment = 0
        segSamples.clear()
        samplesSinceSqiEval = 0
        sqiWindowsInSegment = 0
        confirmedSampleCount = 0
        nextPeakScanIdx = 1
        stagedPeak = null
        lastFinalizedPeak = null
        artifactSinceLastFinalizedPeak = false
        pendingRunIbis.clear()
        resolvedUpToInRun = 0
        lastAcceptedIbiInRun = null
        latestSqi = null
        latestIsArtifact = false
        totalBeatsCount = 0
        totalSqiWindowsCount = 0
        cleanSqiWindowsCount = 0
        allSqiWindows.clear()
        allBeats.clear()
        allRejectedIbis.clear()
        recentGreenWaveform.clear()
        respBuffer.clear()
        respAccumSum = 0.0
        respAccumCount = 0
        lastArtifactTimeSec = Double.NEGATIVE_INFINITY
        latestRespiratoryRateBrpm = null
    }

    fun ingest(frame: RingDecodedEvent.MulPpgWaveform): PpgDspState {
        return ingest(seq = frame.seq, green = frame.green, ir = frame.ir)
    }

    fun ingest(seq: Int, green: List<Int>, ir: List<Int>): PpgDspState {
        val count = minOf(green.size, ir.size)
        if (count == 0) return currentState()

        val normSeq = seq and 0xFF
        val prevSeq = lastSeq
        if (prevSeq != null) {
            val expectedSeq = (prevSeq + 1) and 0xFF
            if (normSeq != expectedSeq) {
                finalizeActiveSegment()
                val droppedPackets = (normSeq - expectedSeq) and 0xFF
                val gapPackets = if (droppedPackets in 1..128) droppedPackets else 1
                logicalSampleIndex += gapPackets.toLong() * lastPacketSize.coerceAtLeast(count)
                startNewSegment()
            }
        }
        lastSeq = normSeq
        lastPacketSize = count

        for (i in 0 until count) {
            val gRaw = green[i].toDouble()
            val irRaw = ir[i].toDouble()
            if (samplesInSegment == 0) {
                greenFilter.initSteadyState(gRaw)
                irFilter.initSteadyState(irRaw)
            }
            val gBp = greenFilter.step(gRaw)
            val irBp = irFilter.step(irRaw)
            samplesInSegment++

            if (samplesInSegment > transientSamples) {
                recentGreenWaveform.addLast(gBp.toFloat())
                while (recentGreenWaveform.size > maxWaveformSamples) {
                    recentGreenWaveform.removeFirst()
                }
                segSamples.add(
                    FilteredSample(
                        logicalIndex = logicalSampleIndex,
                        timeSec = logicalSampleIndex / sampleRateHz,
                        greenBp = gBp,
                        irBp = irBp,
                    )
                )
                // Decimate raw IR to ~5 Hz for RIIV respiratory baseline modulation.
                respAccumSum += irRaw
                respAccumCount++
                if (respAccumCount >= respDecimFactor) {
                    val tSec = logicalSampleIndex / sampleRateHz
                    respBuffer.addLast(RespSample(tSec, respAccumSum / respAccumCount))
                    while (respBuffer.size > MAX_RESP_SAMPLES) {
                        respBuffer.removeFirst()
                    }
                    respAccumSum = 0.0
                    respAccumCount = 0
                }
                samplesSinceSqiEval++
                val readyFirst = sqiWindowsInSegment == 0 && segSamples.size >= sqiWindowSamples
                val readyStep = sqiWindowsInSegment > 0 && samplesSinceSqiEval >= sqiStepSamples
                if (readyFirst || readyStep) {
                    evaluateSqiWindow(segSamples.size - sqiWindowSamples, segSamples.size)
                    samplesSinceSqiEval = 0
                    // Advance confirmedSampleCount immediately once the latest 4s window is evaluated
                    // (processConfirmedPeaks still keeps troughLookSamples right-context before finalizing).
                    confirmedSampleCount = segSamples.size
                    processConfirmedPeaks(flushTail = false)
                    trimSegSamplesIfNeeded()
                    updateRespiratoryRate()
                }
            }
            logicalSampleIndex++
        }

        return currentState()
    }

    /**
     * Evaluates any remaining partial-step SQI tail window and flushes pending candidate peaks
     * and IBIs at the end of a capture/recording.
     */
    fun flush(): PpgDspState {
        finalizeActiveSegment()
        return currentState()
    }

    fun snapshot(): PpgDspState = currentState()

    fun currentState(): PpgDspState {
        val windowBeats = if (allBeats.size > hrvWindowBeats) {
            allBeats.subList(allBeats.size - hrvWindowBeats, allBeats.size)
        } else {
            allBeats
        }
        val metrics = computeHrvMetrics(windowBeats)
        val latest = allBeats.lastOrNull()
        val coverage = if (totalSqiWindowsCount > 0) {
            cleanSqiWindowsCount.toDouble() / totalSqiWindowsCount.toDouble()
        } else {
            null
        }
        return PpgDspState(
            segmentId = segmentId,
            sampleCount = logicalSampleIndex,
            sqi = latestSqi,
            isArtifact = latestIsArtifact,
            latestBeat = latest,
            latestHrBpm = latest?.hrBpm,
            meanHrBpm = metrics.meanHrBpm,
            meanIbiMs = metrics.meanIbiMs,
            sdnnMs = metrics.sdnnMs,
            rmssdMs = metrics.rmssdMs,
            pnn50Percent = metrics.pnn50Percent,
            totalBeats = totalBeatsCount,
            cleanSqiWindowCount = cleanSqiWindowsCount,
            totalSqiWindowCount = totalSqiWindowsCount,
            cleanWindowCoverage = coverage,
            artifactWindows = allSqiWindows.filter { it.isArtifact },
            sqiWindows = allSqiWindows.toList(),
            validBeats = allBeats.toList(),
            rejectedIbisMs = allRejectedIbis.toList(),
            recentWaveform = recentGreenWaveform.toList(),
            respiratoryRateBrpm = latestRespiratoryRateBrpm,
        )
    }

    private fun startNewSegment() {
        segmentId++
        runId++
        greenFilter.reset()
        irFilter.reset()
        samplesInSegment = 0
        segSamples.clear()
        samplesSinceSqiEval = 0
        sqiWindowsInSegment = 0
        confirmedSampleCount = 0
        nextPeakScanIdx = 1
        stagedPeak = null
        lastFinalizedPeak = null
        artifactSinceLastFinalizedPeak = false
        pendingRunIbis.clear()
        resolvedUpToInRun = 0
        lastAcceptedIbiInRun = null
        respBuffer.clear()
        respAccumSum = 0.0
        respAccumCount = 0
        lastArtifactTimeSec = Double.NEGATIVE_INFINITY
    }

    private fun finalizeActiveSegment() {
        if (segSamples.size >= sqiWindowSamples && samplesSinceSqiEval > 0) {
            evaluateSqiWindow(segSamples.size - sqiWindowSamples, segSamples.size)
            samplesSinceSqiEval = 0
        }
        confirmedSampleCount = segSamples.size
        processConfirmedPeaks(flushTail = true)
        flushContiguousRun(flushTail = true)
        updateRespiratoryRate()
    }

    private fun evaluateSqiWindow(startIdx: Int, endIdxExclusive: Int) {
        if (endIdxExclusive <= startIdx) return
        val r = pearsonCorrelation(startIdx, endIdxExclusive)
        val isArt = !r.isFinite() || r < sqiThreshold
        val window = SqiWindowOutput(
            segmentId = segmentId,
            startTimeSec = segSamples[startIdx].timeSec,
            endTimeSec = segSamples[endIdxExclusive - 1].timeSec,
            sqi = r,
            isArtifact = isArt,
        )
        allSqiWindows.add(window)
        if (allSqiWindows.size > maxRetainedSqiWindows) {
            allSqiWindows.subList(0, allSqiWindows.size - maxRetainedSqiWindows).clear()
        }
        sqiWindowsInSegment++
        totalSqiWindowsCount++
        if (!isArt) cleanSqiWindowsCount++
        latestSqi = r
        latestIsArtifact = isArt

        if (isArt) {
            for (k in startIdx until endIdxExclusive) {
                segSamples[k].isArtifact = true
            }
            val endSec = segSamples[endIdxExclusive - 1].timeSec
            if (endSec > lastArtifactTimeSec) {
                lastArtifactTimeSec = endSec
            }
        }
    }

    private fun processConfirmedPeaks(flushTail: Boolean) {
        if (segSamples.size < 3) return
        val scanLimit = if (flushTail) {
            segSamples.size - 2
        } else {
            minOf(confirmedSampleCount - 1, segSamples.size - troughLookSamples - 1)
        }
        if (scanLimit < nextPeakScanIdx) {
            if (flushTail) {
                stagedPeak?.let { finalizePeak(it) }
                stagedPeak = null
            }
            return
        }

        for (i in nextPeakScanIdx..scanLimit) {
            val prevStaged = stagedPeak
            if (prevStaged != null && (i - prevStaged.segLocalIndex) >= minPeakDistanceSamples) {
                finalizePeak(prevStaged)
                stagedPeak = null
            }

            if (segSamples[i].isArtifact) continue

            val y0 = segSamples[i].greenBp
            val ym1 = segSamples[i - 1].greenBp
            val yp1 = segSamples[i + 1].greenBp
            if (!(y0 > ym1 && y0 >= yp1)) continue

            val minProminence = localAmplitudeScale(i) * PROMINENCE_STD_RATIO
            if (minProminence <= 1e-6) continue

            val lStart = (i - troughLookSamples).coerceAtLeast(0)
            val rEnd = (i + troughLookSamples + 1).coerceAtMost(segSamples.size)
            var leftMin = Double.POSITIVE_INFINITY
            for (k in lStart until i) {
                if (segSamples[k].greenBp < leftMin) leftMin = segSamples[k].greenBp
            }
            var rightMin = Double.POSITIVE_INFINITY
            for (k in (i + 1) until rEnd) {
                if (segSamples[k].greenBp < rightMin) rightMin = segSamples[k].greenBp
            }
            val prom = y0 - maxOf(leftMin, rightMin)
            if (prom < minProminence) continue

            val denom = ym1 - 2.0 * y0 + yp1
            val delta = if (denom < 0.0 && abs(denom) > 1e-12) {
                (0.5 * (ym1 - yp1) / denom).coerceIn(-0.5, 0.5)
            } else {
                0.0
            }
            val cand = CandidatePeak(
                segLocalIndex = i,
                logicalIndex = segSamples[i].logicalIndex,
                timeSec = (segSamples[i].logicalIndex + delta) / sampleRateHz,
                amplitude = y0,
            )

            val currentStaged = stagedPeak
            if (currentStaged == null) {
                stagedPeak = cand
            } else if (cand.amplitude > currentStaged.amplitude) {
                stagedPeak = cand
            }
        }
        nextPeakScanIdx = scanLimit + 1

        if (flushTail) {
            stagedPeak?.let { finalizePeak(it) }
            stagedPeak = null
        }
    }

    /**
     * Computes a robust local amplitude scale around [centerIdx] using both standard deviation
     * and interquartile range (IQR) over a short local window (~2.5s) of non-artifact samples.
     * Using `min(localStd, localIqr * 0.58)` prevents a transient large-amplitude in-phase
     * motion burst (where Green & IR move together with high SQI) from inflating the peak
     * prominence threshold once the hand becomes still again.
     */
    private fun localAmplitudeScale(centerIdx: Int): Double {
        val leftBack = (1.0 * sampleRateHz).toInt().coerceAtLeast(10)
        val rightAhead = (1.5 * sampleRateHz).toInt().coerceAtLeast(15)
        val wStart = (centerIdx - leftBack).coerceAtLeast(0)
        val wEnd = (centerIdx + rightAhead + 1).coerceAtMost(segSamples.size)
        val nTotal = wEnd - wStart
        if (nTotal < 4) return 0.0

        val values = ArrayList<Double>(nTotal)
        for (k in wStart until wEnd) {
            if (!segSamples[k].isArtifact) {
                values.add(segSamples[k].greenBp)
            }
        }
        if (values.size < 8) {
            values.clear()
            for (k in wStart until wEnd) {
                values.add(segSamples[k].greenBp)
            }
        }
        val n = values.size
        if (n < 4) return 0.0

        var sum = 0.0
        for (v in values) sum += v
        val mean = sum / n
        var sq = 0.0
        for (v in values) {
            val d = v - mean
            sq += d * d
        }
        val localStd = sqrt(sq / n)

        values.sort()
        val q1 = values[n / 4]
        val q3 = values[(n * 3) / 4]
        val iqrScale = (q3 - q1) * IQR_TO_STD_FACTOR
        return minOf(localStd, iqrScale)
    }

    private fun trimSegSamplesIfNeeded() {
        val excess = segSamples.size - segSampleRetentionLimit
        if (excess <= 0) return
        val safeMaxDrop = minOf(
            excess,
            (segSamples.size - sqiWindowSamples).coerceAtLeast(0),
            (nextPeakScanIdx - troughLookSamples - 1).coerceAtLeast(0),
            stagedPeak?.segLocalIndex ?: excess,
        )
        if (safeMaxDrop <= 0) return
        val lastPeak = lastFinalizedPeak
        if (lastPeak != null) {
            val startCheck = lastPeak.segLocalIndex.coerceAtLeast(0)
            for (k in startCheck until safeMaxDrop) {
                if (segSamples[k].isArtifact) {
                    artifactSinceLastFinalizedPeak = true
                    break
                }
            }
            lastFinalizedPeak = lastPeak.copy(segLocalIndex = lastPeak.segLocalIndex - safeMaxDrop)
        }
        stagedPeak = stagedPeak?.let { it.copy(segLocalIndex = it.segLocalIndex - safeMaxDrop) }
        confirmedSampleCount = (confirmedSampleCount - safeMaxDrop).coerceAtLeast(0)
        nextPeakScanIdx = (nextPeakScanIdx - safeMaxDrop).coerceAtLeast(1)
        segSamples.subList(0, safeMaxDrop).clear()
    }

    private fun finalizePeak(peak: CandidatePeak) {
        if (segSamples[peak.segLocalIndex].isArtifact) return
        val prev = lastFinalizedPeak
        if (prev != null) {
            var hasArtifactGap = artifactSinceLastFinalizedPeak
            if (!hasArtifactGap) {
                val from = prev.segLocalIndex.coerceAtLeast(0)
                for (k in from..peak.segLocalIndex) {
                    if (segSamples[k].isArtifact) {
                        hasArtifactGap = true
                        break
                    }
                }
            }
            if (hasArtifactGap) {
                flushContiguousRun(flushTail = true)
                runId++
                pendingRunIbis.clear()
                resolvedUpToInRun = 0
                lastAcceptedIbiInRun = null
            } else {
                val ibiMs = (peak.timeSec - prev.timeSec) * 1000.0
                if (ibiMs in minIbiMs..maxIbiMs) {
                    pendingRunIbis.add(
                        CandidateIbi(
                            peakSampleIndex = peak.logicalIndex,
                            peakTimeSec = peak.timeSec,
                            ibiMs = ibiMs,
                        )
                    )
                    flushContiguousRun(flushTail = false)
                } else {
                    recordRejectedIbi(ibiMs)
                }
            }
        }
        lastFinalizedPeak = peak
        artifactSinceLastFinalizedPeak = false
    }

    private fun flushContiguousRun(flushTail: Boolean) {
        val n = pendingRunIbis.size
        if (n == 0) return

        // Start emitting once 3 IBIs are buffered while keeping a 1-beat lookahead during
        // streaming, so live HR/HRV appears within ~1-2s of SQI turning green.
        val resolvableEnd = if (flushTail) {
            n
        } else {
            if (n < 3) return
            n - 1
        }

        while (resolvedUpToInRun < resolvableEnd) {
            val k = resolvedUpToInRun
            val cand = pendingRunIbis[k]
            val localRef = localNeighborMedian(k)
            val relLocal = abs(cand.ibiMs - localRef) / localRef
            val prevAccepted = lastAcceptedIbiInRun
            val relAdj = if (prevAccepted != null) abs(cand.ibiMs - prevAccepted) / prevAccepted else 0.0

            if (relLocal > maxIbiJumpRatio || relAdj > maxIbiJumpRatio) {
                cand.rejected = true
                recordRejectedIbi(cand.ibiMs)
            } else {
                allBeats.add(
                    BeatOutput(
                        segmentId = segmentId,
                        runId = runId,
                        peakSampleIndex = cand.peakSampleIndex,
                        peakTimeSec = cand.peakTimeSec,
                        ibiMs = cand.ibiMs,
                        hrBpm = 60_000.0 / cand.ibiMs,
                    )
                )
                totalBeatsCount++
                if (allBeats.size > maxRetainedBeats) {
                    allBeats.subList(0, allBeats.size - maxRetainedBeats).clear()
                }
                lastAcceptedIbiInRun = cand.ibiMs
            }
            resolvedUpToInRun++
        }

        if (resolvedUpToInRun > 8) {
            val drop = resolvedUpToInRun - 4
            pendingRunIbis.subList(0, drop).clear()
            resolvedUpToInRun -= drop
        }
    }

    private fun recordRejectedIbi(ibiMs: Double) {
        allRejectedIbis.add(ibiMs)
        if (allRejectedIbis.size > maxRetainedRejectedIbis) {
            allRejectedIbis.subList(0, allRejectedIbis.size - maxRetainedRejectedIbis).clear()
        }
    }

    private fun localNeighborMedian(index: Int): Double {
        val lo = (index - 2).coerceAtLeast(0)
        val hi = (index + 3).coerceAtMost(pendingRunIbis.size)
        val values = ArrayList<Double>(5)
        for (i in lo until hi) {
            val entry = pendingRunIbis[i]
            val alreadyRejected = i < index && entry.rejected
            if (i != index && !alreadyRejected) {
                values.add(entry.ibiMs)
            }
        }
        if (values.isEmpty()) {
            for (i in lo until hi) {
                values.add(pendingRunIbis[i].ibiMs)
            }
        }
        values.sort()
        val mid = values.size / 2
        return if (values.size % 2 == 1) values[mid] else 0.5 * (values[mid - 1] + values[mid])
    }

    private fun pearsonCorrelation(startIdx: Int, endIdxExclusive: Int): Double {
        val n = endIdxExclusive - startIdx
        if (n < 2) return Double.NaN
        var sumG = 0.0
        var sumIr = 0.0
        for (i in startIdx until endIdxExclusive) {
            sumG += segSamples[i].greenBp
            sumIr += segSamples[i].irBp
        }
        val meanG = sumG / n
        val meanIr = sumIr / n
        var num = 0.0
        var denG = 0.0
        var denIr = 0.0
        for (i in startIdx until endIdxExclusive) {
            val dg = segSamples[i].greenBp - meanG
            val dir = segSamples[i].irBp - meanIr
            num += dg * dir
            denG += dg * dg
            denIr += dir * dir
        }
        val den = sqrt(denG * denIr)
        return if (den > 1e-12) (num / den).coerceIn(-1.0, 1.0) else 0.0
    }

    private data class SpectralPeak(val freqHz: Double, val snr: Double)

    private fun updateRespiratoryRate() {
        val rsa = estimateRsaPeak()
        val riiv = estimateRiivPeak()
        val fusedHz: Double? = when {
            rsa != null && riiv != null -> {
                if (abs(rsa.freqHz - riiv.freqHz) <= RESP_FUSION_AGREE_HZ) {
                    val wRsa = rsa.snr * 1.15
                    val wRiiv = riiv.snr
                    (rsa.freqHz * wRsa + riiv.freqHz * wRiiv) / (wRsa + wRiiv)
                } else if (rsa.snr * 1.15 >= riiv.snr) {
                    rsa.freqHz
                } else {
                    riiv.freqHz
                }
            }
            rsa != null -> rsa.freqHz
            riiv != null -> riiv.freqHz
            else -> null
        }
        latestRespiratoryRateBrpm = fusedHz?.let { hz ->
            val brpm = (hz * 60.0).coerceIn(RESP_MIN_BRPM, RESP_MAX_BRPM)
            (brpm * 10.0).roundToInt() / 10.0
        }
    }

    /**
     * Respiratory Sinus Arrhythmia (RSA): resamples the longest clean contiguous IBI run
     * onto a uniform 4 Hz grid, linearly detrends, Hann-windows, and extracts the dominant
     * respiratory frequency in [RESP_MIN_HZ]..[RESP_MAX_HZ].
     */
    private fun estimateRsaPeak(): SpectralPeak? {
        if (allBeats.size < RESP_MIN_RSA_BEATS) return null
        // Pick the longest contiguous (segmentId, runId) run in the recent beats buffer.
        var bestStart = 0
        var bestEnd = 0
        var runStart = 0
        for (i in 1..allBeats.size) {
            val broke = i == allBeats.size ||
                allBeats[i].segmentId != allBeats[runStart].segmentId ||
                allBeats[i].runId != allBeats[runStart].runId
            if (broke) {
                if (i - runStart > bestEnd - bestStart) {
                    bestStart = runStart
                    bestEnd = i
                }
                runStart = i
            }
        }
        if (bestEnd - bestStart < RESP_MIN_RSA_BEATS) return null

        val t0 = allBeats[bestStart].peakTimeSec
        val t1 = allBeats[bestEnd - 1].peakTimeSec
        val span = t1 - t0
        if (span < RESP_MIN_SPAN_SEC) return null

        // Uniform 4 Hz linear interpolation of IBI(t)
        val dt = 1.0 / RESP_RSA_GRID_HZ
        val n = (span * RESP_RSA_GRID_HZ).toInt() + 1
        if (n < 32) return null
        val times = DoubleArray(n)
        val vals = DoubleArray(n)
        var cursor = bestStart
        for (k in 0 until n) {
            val t = t0 + k * dt
            times[k] = t
            while (cursor + 1 < bestEnd - 1 && allBeats[cursor + 1].peakTimeSec < t) {
                cursor++
            }
            val b0 = allBeats[cursor]
            val b1 = allBeats[(cursor + 1).coerceAtMost(bestEnd - 1)]
            val denom = b1.peakTimeSec - b0.peakTimeSec
            val frac = if (denom > 1e-6) ((t - b0.peakTimeSec) / denom).coerceIn(0.0, 1.0) else 0.0
            vals[k] = b0.ibiMs + frac * (b1.ibiMs - b0.ibiMs)
        }

        val detrended = linearDetrend(times, vals)
        val rms = rmsOf(detrended)
        if (rms < RESP_MIN_RSA_RMS_MS) return null

        return dominantRespiratoryPeak(times, detrended, minSnr = RESP_RSA_MIN_SNR)
    }

    /**
     * Respiratory-Induced Intensity Variation (RIIV): analyzes the 5 Hz decimated raw IR
     * baseline after the last artifact window for slow respiratory modulation in 0.12–0.45 Hz.
     */
    private fun estimateRiivPeak(): SpectralPeak? {
        if (respBuffer.size < RESP_MIN_RIIV_SAMPLES) return null
        val clean = ArrayList<RespSample>(respBuffer.size)
        for (s in respBuffer) {
            if (s.timeSec > lastArtifactTimeSec) {
                clean.add(s)
            }
        }
        if (clean.size < RESP_MIN_RIIV_SAMPLES) return null
        val span = clean.last().timeSec - clean.first().timeSec
        if (span < RESP_MIN_SPAN_SEC) return null

        val n = clean.size
        val times = DoubleArray(n) { clean[it].timeSec }
        val vals = DoubleArray(n) { clean[it].value }
        var meanAbs = 0.0
        for (v in vals) meanAbs += abs(v)
        meanAbs /= n

        val detrended = linearDetrend(times, vals)
        // Compute bandpass energy strictly in the respiratory band so cardiac ripples don't fool RMS.
        val peak = dominantRespiratoryPeak(times, detrended, minSnr = RESP_RIIV_MIN_SNR) ?: return null

        // Verify the respiratory peak itself carries meaningful physical modulation (not numerical sidelobe).
        var re = 0.0
        var im = 0.0
        var winSum = 0.0
        val tBase = times[0]
        val twoPiF = 2.0 * PI * peak.freqHz
        for (k in 0 until n) {
            val w = 0.5 * (1.0 - cos(2.0 * PI * k / (n - 1)))
            val x = detrended[k] * w
            val angle = twoPiF * (times[k] - tBase)
            re += x * cos(angle)
            im -= x * sin(angle)
            winSum += w
        }
        val amp = if (winSum > 1e-6) (2.0 * sqrt(re * re + im * im) / winSum) else 0.0
        val minAmp = maxOf(RESP_MIN_RIIV_ABS_COUNTS, meanAbs * RESP_MIN_RIIV_REL_DC)
        return if (amp >= minAmp) peak else null
    }

    private fun linearDetrend(times: DoubleArray, values: DoubleArray): DoubleArray {
        val n = values.size
        var sumT = 0.0
        var sumY = 0.0
        for (i in 0 until n) {
            sumT += times[i]
            sumY += values[i]
        }
        val meanT = sumT / n
        val meanY = sumY / n
        var num = 0.0
        var den = 0.0
        for (i in 0 until n) {
            val dt = times[i] - meanT
            num += dt * (values[i] - meanY)
            den += dt * dt
        }
        val slope = if (den > 1e-12) num / den else 0.0
        val out = DoubleArray(n)
        for (i in 0 until n) {
            out[i] = (values[i] - meanY) - slope * (times[i] - meanT)
        }
        return out
    }

    private fun rmsOf(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        var sq = 0.0
        for (v in values) sq += v * v
        return sqrt(sq / values.size)
    }

    private fun dominantRespiratoryPeak(
        times: DoubleArray,
        detrended: DoubleArray,
        minSnr: Double,
    ): SpectralPeak? {
        val n = detrended.size
        if (n < 16) return null
        val tBase = times[0]
        val windowed = DoubleArray(n) { k ->
            val w = 0.5 * (1.0 - cos(2.0 * PI * k / (n - 1)))
            detrended[k] * w
        }

        val steps = ((RESP_SCAN_MAX_HZ - RESP_SCAN_MIN_HZ) / RESP_FREQ_STEP_HZ).roundToInt() + 1
        var bestFreq = 0.0
        var bestPower = 0.0
        var bandPowerSum = 0.0
        var bandBins = 0

        for (s in 0 until steps) {
            val f = RESP_SCAN_MIN_HZ + s * RESP_FREQ_STEP_HZ
            val twoPiF = 2.0 * PI * f
            var re = 0.0
            var im = 0.0
            for (k in 0 until n) {
                val angle = twoPiF * (times[k] - tBase)
                re += windowed[k] * cos(angle)
                im -= windowed[k] * sin(angle)
            }
            val power = re * re + im * im
            bandPowerSum += power
            bandBins++
            if (f in RESP_MIN_HZ..RESP_MAX_HZ && power > bestPower) {
                bestPower = power
                bestFreq = f
            }
        }
        if (bandBins == 0 || bestPower <= 1e-9) return null
        val meanPower = bandPowerSum / bandBins
        if (meanPower <= 1e-12) return null
        val snr = bestPower / meanPower
        return if (snr >= minSnr) SpectralPeak(bestFreq, snr) else null
    }

    /**
     * 3-section SOS biquad cascade (Direct Form II Transposed):
     * `butter(3, [0.5 / 12.5, 3.5 / 12.5], btype='band', output='sos')`.
     */
    private class SosCascade(
        private val sos: Array<DoubleArray>,
        private val ziUnit: Array<DoubleArray>,
    ) {
        private val w0 = DoubleArray(3)
        private val w1 = DoubleArray(3)

        fun reset() {
            w0.fill(0.0)
            w1.fill(0.0)
        }

        fun initSteadyState(x0: Double) {
            for (s in 0 until 3) {
                w0[s] = ziUnit[s][0] * x0
                w1[s] = ziUnit[s][1] * x0
            }
        }

        fun step(input: Double): Double {
            var x = input
            for (s in 0 until 3) {
                val b0 = sos[s][0]
                val b1 = sos[s][1]
                val b2 = sos[s][2]
                val a1 = sos[s][4]
                val a2 = sos[s][5]
                val y = b0 * x + w0[s]
                w0[s] = b1 * x - a1 * y + w1[s]
                w1[s] = b2 * x - a2 * y
                x = y
            }
            return x
        }

        companion object {
            fun forSampleRate(rateHz: Double): SosCascade = when (snapSupportedRate(rateHz)) {
                50.0 -> SosCascade(SOS_50, ZI_50)
                100.0 -> SosCascade(SOS_100, ZI_100)
                else -> SosCascade(SOS_25, ZI_25)
            }
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 25.0
        const val DEFAULT_TRANSIENT_SECONDS = 1.5
        const val DEFAULT_SQI_WINDOW_SECONDS = 4.0
        const val DEFAULT_SQI_STEP_SECONDS = 1.0
        const val DEFAULT_SQI_THRESHOLD = 0.85
        const val DEFAULT_MIN_PEAK_DISTANCE_SECONDS = 0.4
        const val DEFAULT_MIN_IBI_MS = 350.0
        const val DEFAULT_MAX_IBI_MS = 1500.0
        const val DEFAULT_MAX_IBI_JUMP_RATIO = 0.20
        const val DEFAULT_HRV_WINDOW_BEATS = 90
        const val DEFAULT_WAVEFORM_WINDOW_SAMPLES = 125
        const val DEFAULT_MAX_SEG_SAMPLES = 256
        const val DEFAULT_MAX_RETAINED_BEATS = 120
        const val DEFAULT_MAX_RETAINED_SQI_WINDOWS = 120
        const val DEFAULT_MAX_RETAINED_REJECTED_IBIS = 120
        private const val PNN50_THRESHOLD_MS = 50.0
        private const val PROMINENCE_STD_RATIO = 0.45
        private const val IQR_TO_STD_FACTOR = 0.58

        // Respiratory rate (RSA + RIIV) spectral constants
        private const val RESP_TARGET_HZ = 5.0
        private const val MAX_RESP_SAMPLES = 300 // 60 s @ 5 Hz
        private const val RESP_MIN_RIIV_SAMPLES = 75 // 15 s @ 5 Hz
        private const val RESP_MIN_RSA_BEATS = 12
        private const val RESP_MIN_SPAN_SEC = 14.0
        private const val RESP_RSA_GRID_HZ = 4.0
        private const val RESP_SCAN_MIN_HZ = 0.10
        private const val RESP_SCAN_MAX_HZ = 0.50
        private const val RESP_MIN_HZ = 0.12 // 7.2 br/min
        private const val RESP_MAX_HZ = 0.45 // 27.0 br/min
        private const val RESP_FREQ_STEP_HZ = 0.005 // 0.3 br/min resolution
        private const val RESP_MIN_BRPM = 7.2
        private const val RESP_MAX_BRPM = 27.0
        private const val RESP_RSA_MIN_SNR = 2.6
        private const val RESP_RIIV_MIN_SNR = 3.0
        private const val RESP_FUSION_AGREE_HZ = 0.06 // 3.6 br/min
        private const val RESP_MIN_RSA_RMS_MS = 6.0
        private const val RESP_MIN_RIIV_ABS_COUNTS = 1.5
        private const val RESP_MIN_RIIV_REL_DC = 0.00015 // 0.015% of DC

        internal fun computeHrvMetrics(beats: List<BeatOutput>): HrvMetrics {
            if (beats.isEmpty()) return HrvMetrics(null, null, null, null, null)
            if (beats.size == 1) {
                val b = beats[0]
                return HrvMetrics(
                    meanHrBpm = b.hrBpm,
                    meanIbiMs = b.ibiMs,
                    sdnnMs = null,
                    rmssdMs = null,
                    pnn50Percent = null,
                )
            }
            var hrSum = 0.0
            var ibiSum = 0.0
            for (b in beats) {
                hrSum += b.hrBpm
                ibiSum += b.ibiMs
            }
            val meanHr = hrSum / beats.size
            val meanIbi = ibiSum / beats.size

            var varSum = 0.0
            for (b in beats) {
                val d = b.ibiMs - meanIbi
                varSum += d * d
            }
            val sdnn = sqrt(varSum / (beats.size - 1))

            var diffSqSum = 0.0
            var diffCount = 0
            var nn50Count = 0
            for (k in 1 until beats.size) {
                if (beats[k].segmentId == beats[k - 1].segmentId && beats[k].runId == beats[k - 1].runId) {
                    val d = beats[k].ibiMs - beats[k - 1].ibiMs
                    diffSqSum += d * d
                    if (abs(d) > PNN50_THRESHOLD_MS) nn50Count++
                    diffCount++
                }
            }
            val rmssd = if (diffCount > 0) sqrt(diffSqSum / diffCount) else null
            val pnn50 = if (diffCount > 0) (nn50Count * 100.0) / diffCount else null
            return HrvMetrics(
                meanHrBpm = meanHr,
                meanIbiMs = meanIbi,
                sdnnMs = sdnn,
                rmssdMs = rmssd,
                pnn50Percent = pnn50,
            )
        }

        fun snapSupportedRate(rateHz: Double): Double = when {
            rateHz >= 75.0 -> 100.0
            rateHz >= 37.5 -> 50.0
            else -> 25.0
        }

        private fun computeWaveformSamples(configured: Int, rateHz: Double): Int =
            if (configured == DEFAULT_WAVEFORM_WINDOW_SAMPLES) {
                (5.0 * rateHz).roundToInt().coerceAtLeast(1)
            } else {
                configured.coerceAtLeast(1)
            }

        private val SOS_25 = arrayOf(
            doubleArrayOf(2.8635300170917911e-02, 5.7270600341835821e-02, 2.8635300170917911e-02, 1.0, -1.0234917048893437e+00, 5.4349915435102381e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.3503443698718076e+00, 4.3273864224742581e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.8851980943810518e+00, 9.0158234592722963e-01),
        )
        private val ZI_25 = arrayOf(
            doubleArrayOf(1.9163308406520502e-01, -9.1080380391681287e-02),
            doubleArrayOf(-2.2026838423612261e-01, -2.2026838423612310e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_50 = arrayOf(
            doubleArrayOf(4.7505236109808627e-03, 9.5010472219617254e-03, 4.7505236109808627e-03, 1.0, -1.5748378908827723e+00, 7.2532981043886624e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.6561668661554063e+00, 6.7959929822452636e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9458353178793295e+00, 9.5005104647435168e-01),
        )
        private val ZI_50 = arrayOf(
            doubleArrayOf(1.2151601946969706e-01, -8.6834364146498200e-02),
            doubleArrayOf(-1.2626654308067792e-01, -1.2626654308067789e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_100 = arrayOf(
            doubleArrayOf(6.9934964990100491e-04, 1.3986992998020098e-03, 6.9934964990100491e-04, 1.0, -1.8094297309415421e+00, 8.5011632509268087e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.8209447782806536e+00, 8.2727194597247566e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9737050150101494e+00, 9.7477324080552641e-01),
        )
        private val ZI_100 = arrayOf(
            doubleArrayOf(6.8055449270168572e-02, -5.7750227340514763e-02),
            doubleArrayOf(-6.8754798920069499e-02, -6.8754798920069513e-02),
            doubleArrayOf(0.0, 0.0),
        )
    }
}
