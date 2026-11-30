package com.pulseloop.ring

import kotlin.math.abs
import kotlin.math.ceil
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
    val sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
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
        val sdnnMs: Double?,
        val rmssdMs: Double?,
        val totalBeats: Int,
        val artifactWindows: List<SqiWindowOutput>,
        val sqiWindows: List<SqiWindowOutput>,
        val validBeats: List<BeatOutput>,
        val rejectedIbisMs: List<Double>,
        val recentWaveform: List<Float> = emptyList(),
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

    private val transientSamples = ceil(transientSeconds * sampleRateHz).toInt().coerceAtLeast(0)
    private val sqiWindowSamples = (sqiWindowSeconds * sampleRateHz).toInt().coerceAtLeast(10)
    private val sqiStepSamples = (sqiStepSeconds * sampleRateHz).toInt().coerceAtLeast(1)
    private val minPeakDistanceSamples = (minPeakDistanceSeconds * sampleRateHz).toInt().coerceAtLeast(1)
    private val troughLookSamples = (0.8 * sampleRateHz).toInt().coerceAtLeast(4) // 20 samples @ 25 Hz
    private val segSampleRetentionLimit = maxOf(
        DEFAULT_MAX_SEG_SAMPLES,
        sqiWindowSamples + troughLookSamples + ceil(maxIbiMs / 1000.0 * sampleRateHz).toInt() + 64,
    )
    private val maxRetainedBeats = maxOf(hrvWindowBeats, DEFAULT_MAX_RETAINED_BEATS)
    private val maxRetainedSqiWindows = DEFAULT_MAX_RETAINED_SQI_WINDOWS
    private val maxRetainedRejectedIbis = DEFAULT_MAX_RETAINED_REJECTED_IBIS
    private val maxWaveformSamples = waveformWindowSamples.coerceAtLeast(1)

    private var greenFilter = SosCascade()
    private var irFilter = SosCascade()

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

    private val allSqiWindows = ArrayList<SqiWindowOutput>()
    private val allBeats = ArrayList<BeatOutput>()
    private val allRejectedIbis = ArrayList<Double>()
    private val recentGreenWaveform = ArrayDeque<Float>()

    internal val debugSegSamplesSize: Int get() = segSamples.size
    internal val debugPendingRunIbisSize: Int get() = pendingRunIbis.size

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
        allSqiWindows.clear()
        allBeats.clear()
        allRejectedIbis.clear()
        recentGreenWaveform.clear()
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

    fun currentState(): PpgDspState {
        val windowBeats = if (allBeats.size > hrvWindowBeats) {
            allBeats.subList(allBeats.size - hrvWindowBeats, allBeats.size)
        } else {
            allBeats
        }
        val (meanHr, sdnn, rmssd) = computeHrvMetrics(windowBeats)
        val latest = allBeats.lastOrNull()
        return PpgDspState(
            segmentId = segmentId,
            sampleCount = logicalSampleIndex,
            sqi = latestSqi,
            isArtifact = latestIsArtifact,
            latestBeat = latest,
            latestHrBpm = latest?.hrBpm,
            meanHrBpm = meanHr,
            sdnnMs = sdnn,
            rmssdMs = rmssd,
            totalBeats = totalBeatsCount,
            artifactWindows = allSqiWindows.filter { it.isArtifact },
            sqiWindows = allSqiWindows.toList(),
            validBeats = allBeats.toList(),
            rejectedIbisMs = allRejectedIbis.toList(),
            recentWaveform = recentGreenWaveform.toList(),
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
    }

    private fun finalizeActiveSegment() {
        if (segSamples.size >= sqiWindowSamples && samplesSinceSqiEval > 0) {
            evaluateSqiWindow(segSamples.size - sqiWindowSamples, segSamples.size)
            samplesSinceSqiEval = 0
        }
        confirmedSampleCount = segSamples.size
        processConfirmedPeaks(flushTail = true)
        flushContiguousRun(flushTail = true)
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
        latestSqi = r
        latestIsArtifact = isArt

        if (isArt) {
            for (k in startIdx until endIdxExclusive) {
                segSamples[k].isArtifact = true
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

    private fun computeHrvMetrics(beats: List<BeatOutput>): Triple<Double?, Double?, Double?> {
        if (beats.size < 2) return Triple(beats.firstOrNull()?.hrBpm, null, null)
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
        for (k in 1 until beats.size) {
            if (beats[k].segmentId == beats[k - 1].segmentId && beats[k].runId == beats[k - 1].runId) {
                val d = beats[k].ibiMs - beats[k - 1].ibiMs
                diffSqSum += d * d
                diffCount++
            }
        }
        val rmssd = if (diffCount > 0) sqrt(diffSqSum / diffCount) else null
        return Triple(meanHr, sdnn, rmssd)
    }

    /**
     * 3-section SOS biquad cascade (Direct Form II Transposed):
     * `butter(3, [0.5 / 12.5, 3.5 / 12.5], btype='band', output='sos')`.
     */
    private class SosCascade {
        private val w0 = DoubleArray(3)
        private val w1 = DoubleArray(3)

        fun reset() {
            w0.fill(0.0)
            w1.fill(0.0)
        }

        fun initSteadyState(x0: Double) {
            for (s in 0 until 3) {
                w0[s] = ZI_UNIT[s][0] * x0
                w1[s] = ZI_UNIT[s][1] * x0
            }
        }

        fun step(input: Double): Double {
            var x = input
            for (s in 0 until 3) {
                val b0 = SOS[s][0]
                val b1 = SOS[s][1]
                val b2 = SOS[s][2]
                val a1 = SOS[s][4]
                val a2 = SOS[s][5]
                val y = b0 * x + w0[s]
                w0[s] = b1 * x - a1 * y + w1[s]
                w1[s] = b2 * x - a2 * y
                x = y
            }
            return x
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
        const val DEFAULT_HRV_WINDOW_BEATS = 60
        const val DEFAULT_WAVEFORM_WINDOW_SAMPLES = 125
        const val DEFAULT_MAX_SEG_SAMPLES = 256
        const val DEFAULT_MAX_RETAINED_BEATS = 120
        const val DEFAULT_MAX_RETAINED_SQI_WINDOWS = 120
        const val DEFAULT_MAX_RETAINED_REJECTED_IBIS = 120
        private const val PROMINENCE_STD_RATIO = 0.45
        private const val IQR_TO_STD_FACTOR = 0.58

        private val SOS = arrayOf(
            doubleArrayOf(0.02863530017091791, 0.05727060034183582, 0.02863530017091791, 1.0, -1.0234917048893437, 0.5434991543510238),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.3503443698718076, 0.4327386422474258),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.8851980943810518, 0.9015823459272296),
        )

        private val ZI_UNIT = arrayOf(
            doubleArrayOf(0.19163308406520502, -0.09108038039168129),
            doubleArrayOf(-0.2202683842361226, -0.2202683842361231),
            doubleArrayOf(0.0, 0.0),
        )
    }
}
