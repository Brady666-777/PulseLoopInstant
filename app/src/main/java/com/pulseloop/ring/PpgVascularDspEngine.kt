package com.pulseloop.ring

import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin Multi-Rate (25 / 50 / 100 Hz) PPG Pulse-Wave Morphology & Arterial Elasticity DSP Engine.
 *
 * Designed for Smart Ring 9676 (`03 f8` high-rate PPG mode + `06 0f` Green/IR stream), with automatic
 * fallback support for 50 Hz or 25 Hz if firmware caps `06 0f` throughput below 100 Hz.
 * Pipeline:
 *  1. Rate-matched 3rd-order Butterworth bandpass (`0.5–8.0 Hz`, 3-section SOS) — wide enough to
 *     preserve the dicrotic notch and reflected diastolic wave without phase-smearing.
 *  2. 4 s Green–IR AC Pearson SQI gating (`r >= 0.80`) to exclude motion segments.
 *  3. Foot-to-foot beat segmentation + Catmull-Rom 100-point phase resampling + foot-to-foot
 *     linear drift removal + median ensemble averaging over clean cardiac cycles (`>= 6` beats).
 *  4. Morphological feature extraction (Millasseau 2002 / Takazawa 1998):
 *     - Peak-to-peak time `ΔT` (ms) between systolic crest and diastolic reflected wave
 *     - Stiffness Index `SI = height(m) / ΔT(s)` (m/s)
 *     - Reflection Index `RI = h_diastolic / h_systolic * 100` (%)
 *     - Second-derivative APG `b/a` ratio
 *     - Wellness-only estimated vascular age trend relative to chronological age.
 */
class PpgVascularDspEngine(
    initialSampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
    var userHeightMeters: Double? = null,
    var userAgeYears: Int? = null,
) {
    enum class ElasticityTier {
        ELASTIC,
        NORMAL,
        STIFF_TREND,
    }

    data class VascularDspState(
        val sampleCount: Long = 0L,
        val effectiveSampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
        val sqi: Double? = null,
        val isArtifact: Boolean = false,
        val cleanBeatCount: Int = 0,
        val meanHrBpm: Double? = null,
        val deltaTMs: Double? = null,
        val stiffnessIndexMps: Double? = null,
        val reflectionIndexPercent: Double? = null,
        val apgBOverA: Double? = null,
        val estimatedVascularAge: Int? = null,
        val vascularAgeDeltaYears: Int? = null,
        val elasticityTier: ElasticityTier? = null,
        val usesReferenceHeight: Boolean = true,
        val systolicPeakIndex: Int? = null,
        val dicroticNotchIndex: Int? = null,
        val diastolicPeakIndex: Int? = null,
        /** Normalized [0..1] 100-point ensemble-averaged single-beat contour for UI visualization. */
        val ensembleTemplate: List<Float> = emptyList(),
        /** Recent bandpass Green waveform (~3 s) for live scrolling chart. */
        val recentWaveform: List<Float> = emptyList(),
    )

    private data class Sample(
        val logicalIndex: Long,
        val greenBp: Double,
        val irBp: Double,
        var isArtifact: Boolean = false,
    )

    var sampleRateHz: Double = snapSupportedRate(initialSampleRateHz)
        private set

    private var transientSamples: Int = ceil(TRANSIENT_SECONDS * sampleRateHz).toInt()
    private var sqiWindowSamples: Int = (SQI_WINDOW_SECONDS * sampleRateHz).toInt()
    private var sqiStepSamples: Int = (SQI_STEP_SECONDS * sampleRateHz).toInt()
    private var minPeakDistanceSamples: Int = (MIN_PEAK_DIST_SECONDS * sampleRateHz).toInt()
    private var waveformDisplaySamples: Int = (WAVEFORM_DISPLAY_SECONDS * sampleRateHz).toInt()

    private var greenFilter = SosCascade.forSampleRate(sampleRateHz)
    private var irFilter = SosCascade.forSampleRate(sampleRateHz)

    private var lastSeq: Int? = null
    private var lastPacketSize: Int = 0
    private var logicalIndex: Long = 0L
    private var samplesInSegment: Int = 0
    private var samplesSinceSqi: Int = 0
    private var sqiWindowsInSegment: Int = 0
    private var latestSqi: Double? = null
    private var latestIsArtifact: Boolean = false

    private val segSamples = ArrayList<Sample>()
    private val recentWaveform = ArrayDeque<Float>()
    private val beatTemplates = ArrayDeque<DoubleArray>()
    private val beatDurationsMs = ArrayDeque<Double>()
    private var lastAnalyzedPeakLogical: Long = -1L

    private var cachedState: VascularDspState = VascularDspState(
        effectiveSampleRateHz = sampleRateHz,
        usesReferenceHeight = userHeightMeters == null,
    )

    /**
     * Switches the DSP engine to the closest supported rate (`25.0`, `50.0`, or `100.0` Hz),
     * installs the matching Butterworth SOS coefficients, and resets internal buffers.
     */
    fun setSampleRateHz(rateHz: Double) {
        val snapped = snapSupportedRate(rateHz)
        sampleRateHz = snapped
        transientSamples = ceil(TRANSIENT_SECONDS * sampleRateHz).toInt()
        sqiWindowSamples = (SQI_WINDOW_SECONDS * sampleRateHz).toInt()
        sqiStepSamples = (SQI_STEP_SECONDS * sampleRateHz).toInt()
        minPeakDistanceSamples = (MIN_PEAK_DIST_SECONDS * sampleRateHz).toInt()
        waveformDisplaySamples = (WAVEFORM_DISPLAY_SECONDS * sampleRateHz).toInt()
        greenFilter = SosCascade.forSampleRate(sampleRateHz)
        irFilter = SosCascade.forSampleRate(sampleRateHz)
        reset()
    }

    fun reset() {
        greenFilter.reset()
        irFilter.reset()
        lastSeq = null
        lastPacketSize = 0
        logicalIndex = 0L
        samplesInSegment = 0
        samplesSinceSqi = 0
        sqiWindowsInSegment = 0
        latestSqi = null
        latestIsArtifact = false
        segSamples.clear()
        recentWaveform.clear()
        beatTemplates.clear()
        beatDurationsMs.clear()
        lastAnalyzedPeakLogical = -1L
        cachedState = VascularDspState(
            effectiveSampleRateHz = sampleRateHz,
            usesReferenceHeight = userHeightMeters == null,
        )
    }

    fun ingest(frame: RingDecodedEvent.MulPpgWaveform): VascularDspState =
        ingest(seq = frame.seq, green = frame.green, ir = frame.ir)

    fun ingest(seq: Int, green: List<Int>, ir: List<Int>): VascularDspState {
        val count = minOf(green.size, ir.size)
        if (count == 0) return cachedState

        val normSeq = seq and 0xFF
        val prevSeq = lastSeq
        if (prevSeq != null) {
            val expected = (prevSeq + 1) and 0xFF
            if (normSeq != expected) {
                val dropped = (normSeq - expected) and 0xFF
                val gap = if (dropped in 1..128) dropped else 1
                logicalIndex += gap.toLong() * lastPacketSize.coerceAtLeast(count)
                startNewSegment()
            }
        }
        lastSeq = normSeq
        lastPacketSize = count

        var ranSqi = false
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
                recentWaveform.addLast(gBp.toFloat())
                while (recentWaveform.size > waveformDisplaySamples) {
                    recentWaveform.removeFirst()
                }
                segSamples.add(Sample(logicalIndex, gBp, irBp))
                samplesSinceSqi++
                val readyFirst = sqiWindowsInSegment == 0 && segSamples.size >= sqiWindowSamples
                val readyStep = sqiWindowsInSegment > 0 && samplesSinceSqi >= sqiStepSamples
                if (readyFirst || readyStep) {
                    evaluateSqi(segSamples.size - sqiWindowSamples, segSamples.size)
                    samplesSinceSqi = 0
                    extractCleanBeats()
                    trimBuffer()
                    ranSqi = true
                }
            }
            logicalIndex++
        }

        if (ranSqi) {
            recomputeState()
        } else {
            cachedState = cachedState.copy(
                sampleCount = logicalIndex,
                effectiveSampleRateHz = sampleRateHz,
                recentWaveform = recentWaveform.toList(),
            )
        }
        return cachedState
    }

    fun flush(): VascularDspState {
        if (segSamples.size >= sqiWindowSamples && samplesSinceSqi > 0) {
            evaluateSqi(segSamples.size - sqiWindowSamples, segSamples.size)
            samplesSinceSqi = 0
        }
        extractCleanBeats()
        recomputeState()
        return cachedState
    }

    fun snapshot(): VascularDspState = cachedState

    private fun startNewSegment() {
        greenFilter.reset()
        irFilter.reset()
        samplesInSegment = 0
        samplesSinceSqi = 0
        sqiWindowsInSegment = 0
        segSamples.clear()
    }

    private fun evaluateSqi(start: Int, end: Int) {
        val n = end - start
        if (n < 4) return
        var sumG = 0.0
        var sumIr = 0.0
        for (k in start until end) {
            sumG += segSamples[k].greenBp
            sumIr += segSamples[k].irBp
        }
        val mG = sumG / n
        val mIr = sumIr / n
        var num = 0.0
        var dG = 0.0
        var dIr = 0.0
        for (k in start until end) {
            val dg = segSamples[k].greenBp - mG
            val di = segSamples[k].irBp - mIr
            num += dg * di
            dG += dg * dg
            dIr += di * di
        }
        val den = sqrt(dG * dIr)
        val r = if (den > 1e-12) (num / den).coerceIn(-1.0, 1.0) else 0.0
        val isArt = !r.isFinite() || r < SQI_THRESHOLD
        latestSqi = r
        latestIsArtifact = isArt
        sqiWindowsInSegment++
        if (isArt) {
            for (k in start until end) segSamples[k].isArtifact = true
        }
    }

    private fun extractCleanBeats() {
        val n = segSamples.size
        if (n < sqiWindowSamples) return

        val cleanVals = ArrayList<Double>(n)
        for (s in segSamples) {
            if (!s.isArtifact) cleanVals.add(s.greenBp)
        }
        if (cleanVals.size < (sampleRateHz * 2).toInt()) return
        cleanVals.sort()
        val iqr = cleanVals[(cleanVals.size * 3) / 4] - cleanVals[cleanVals.size / 4]
        val minProm = iqr * 0.30
        if (minProm <= 1e-6) return

        val look = (0.35 * sampleRateHz).toInt().coerceAtLeast(3)
        val peaks = ArrayList<Int>()
        var i = look
        while (i < n - look) {
            if (segSamples[i].isArtifact) {
                i++
                continue
            }
            val y = segSamples[i].greenBp
            if (y > segSamples[i - 1].greenBp && y >= segSamples[i + 1].greenBp) {
                var leftMin = Double.POSITIVE_INFINITY
                for (k in (i - look) until i) {
                    if (segSamples[k].greenBp < leftMin) leftMin = segSamples[k].greenBp
                }
                var rightMin = Double.POSITIVE_INFINITY
                for (k in (i + 1)..(i + look)) {
                    if (segSamples[k].greenBp < rightMin) rightMin = segSamples[k].greenBp
                }
                if (y - maxOf(leftMin, rightMin) >= minProm) {
                    if (peaks.isEmpty() || i - peaks.last() >= minPeakDistanceSamples) {
                        peaks.add(i)
                    } else if (y > segSamples[peaks.last()].greenBp) {
                        peaks[peaks.lastIndex] = i
                    }
                }
            }
            i++
        }

        val footBackMin = (0.04 * sampleRateHz).toInt().coerceAtLeast(1)
        val footBackMax = (0.32 * sampleRateHz).toInt().coerceAtLeast(footBackMin + 2)
        val minFootSpan = (0.20 * sampleRateHz).toInt().coerceAtLeast(5)

        for (pIdx in 0 until peaks.size - 1) {
            val p0 = peaks[pIdx]
            val p1 = peaks[pIdx + 1]
            val logicalP1 = segSamples[p1].logicalIndex
            if (logicalP1 <= lastAnalyzedPeakLogical) continue

            val ibiSamples = p1 - p0
            val ibiMs = ibiSamples * 1000.0 / sampleRateHz
            if (ibiMs !in MIN_IBI_MS..MAX_IBI_MS) continue

            val f0 = findFoot(p0, footBackMin, footBackMax) ?: continue
            val f1 = findFoot(p1, footBackMin, footBackMax) ?: continue
            if (f1 <= f0 + minFootSpan) continue

            var clean = true
            for (k in f0..f1) {
                if (segSamples[k].isArtifact) {
                    clean = false
                    break
                }
            }
            if (!clean) continue

            // Resample [f0..f1] onto 100-point grid using Catmull-Rom cubic interpolation,
            // remove foot-to-foot linear drift, and normalize [0, 1].
            val span = (f1 - f0).toDouble()
            val rawBeat = DoubleArray(TEMPLATE_POINTS)
            for (t in 0 until TEMPLATE_POINTS) {
                val pos = f0 + (t.toDouble() / (TEMPLATE_POINTS - 1)) * span
                rawBeat[t] = sampleCatmullRom(pos)
            }
            val startV = rawBeat[0]
            val endV = rawBeat[TEMPLATE_POINTS - 1]
            var minV = Double.POSITIVE_INFINITY
            var maxV = Double.NEGATIVE_INFINITY
            for (t in 0 until TEMPLATE_POINTS) {
                val frac = t.toDouble() / (TEMPLATE_POINTS - 1)
                val v = rawBeat[t] - (startV + (endV - startV) * frac)
                rawBeat[t] = v
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            val range = maxV - minV
            if (range <= 1e-6) continue
            for (t in 0 until TEMPLATE_POINTS) {
                rawBeat[t] = (rawBeat[t] - minV) / range
            }

            beatTemplates.addLast(rawBeat)
            beatDurationsMs.addLast((f1 - f0) * 1000.0 / sampleRateHz)
            while (beatTemplates.size > MAX_ENSEMBLE_BEATS) {
                beatTemplates.removeFirst()
                beatDurationsMs.removeFirst()
            }
            lastAnalyzedPeakLogical = logicalP1
        }
    }

    private fun sampleCatmullRom(pos: Double): Double {
        val last = segSamples.size - 1
        val i1 = pos.toInt().coerceIn(0, last)
        val i0 = (i1 - 1).coerceAtLeast(0)
        val i2 = (i1 + 1).coerceAtMost(last)
        val i3 = (i1 + 2).coerceAtMost(last)
        val u = (pos - i1).coerceIn(0.0, 1.0)
        val u2 = u * u
        val u3 = u2 * u
        val y0 = segSamples[i0].greenBp
        val y1 = segSamples[i1].greenBp
        val y2 = segSamples[i2].greenBp
        val y3 = segSamples[i3].greenBp
        return 0.5 * (
            (2.0 * y1) +
                (-y0 + y2) * u +
                (2.0 * y0 - 5.0 * y1 + 4.0 * y2 - y3) * u2 +
                (-y0 + 3.0 * y1 - 3.0 * y2 + y3) * u3
            )
    }

    private fun findFoot(peakIdx: Int, backMin: Int, backMax: Int): Int? {
        val lo = (peakIdx - backMax).coerceAtLeast(0)
        val hi = peakIdx - backMin
        if (hi <= lo) return null
        var minIdx = lo
        var minVal = segSamples[lo].greenBp
        for (k in (lo + 1)..hi) {
            if (segSamples[k].greenBp < minVal) {
                minVal = segSamples[k].greenBp
                minIdx = k
            }
        }
        return minIdx
    }

    private fun trimBuffer() {
        val maxKeep = (6.0 * sampleRateHz).toInt()
        val excess = segSamples.size - maxKeep
        if (excess > 0) {
            segSamples.subList(0, excess).clear()
        }
    }

    private fun recomputeState() {
        val beatCount = beatTemplates.size
        if (beatCount < MIN_BEATS_FOR_MORPHOLOGY) {
            val hr = if (beatDurationsMs.isNotEmpty()) {
                60_000.0 / (beatDurationsMs.sum() / beatDurationsMs.size)
            } else null
            cachedState = VascularDspState(
                sampleCount = logicalIndex,
                effectiveSampleRateHz = sampleRateHz,
                sqi = latestSqi,
                isArtifact = latestIsArtifact,
                cleanBeatCount = beatCount,
                meanHrBpm = hr?.let(::round1),
                usesReferenceHeight = userHeightMeters == null,
                recentWaveform = recentWaveform.toList(),
            )
            return
        }

        // Median ensemble average across beats (robust against single-beat outliers)
        val template = DoubleArray(TEMPLATE_POINTS)
        val col = DoubleArray(beatCount)
        for (t in 0 until TEMPLATE_POINTS) {
            var k = 0
            for (b in beatTemplates) col[k++] = b[t]
            col.sort()
            template[t] = if (beatCount % 2 == 1) {
                col[beatCount / 2]
            } else {
                0.5 * (col[beatCount / 2 - 1] + col[beatCount / 2])
            }
        }
        val smooth = smooth5(template)
        val minT = smooth.min()
        val maxT = smooth.max()
        val rng = (maxT - minT).coerceAtLeast(1e-6)
        for (t in smooth.indices) smooth[t] = (smooth[t] - minT) / rng

        val meanDurationMs = beatDurationsMs.sum() / beatDurationsMs.size
        val meanHr = 60_000.0 / meanDurationMs

        // 1. Systolic peak in phase 5..45
        var sysIdx = 5
        var sysVal = smooth[5]
        for (t in 6..45) {
            if (smooth[t] > sysVal) {
                sysVal = smooth[t]
                sysIdx = t
            }
        }

        // 2. First and second derivatives of ensemble template
        val d1 = DoubleArray(TEMPLATE_POINTS)
        val d2 = DoubleArray(TEMPLATE_POINTS)
        for (t in 1 until TEMPLATE_POINTS - 1) {
            d1[t] = 0.5 * (smooth[t + 1] - smooth[t - 1])
        }
        for (t in 2 until TEMPLATE_POINTS - 2) {
            d2[t] = smooth[t + 1] - 2.0 * smooth[t] + smooth[t - 1]
        }

        // 3. Diastolic / reflected wave peak or inflection shoulder in (sysIdx + 12)..78
        val diaSearchStart = (sysIdx + 12).coerceAtMost(74)
        val diaSearchEnd = 78
        var diaIdx: Int? = null
        var bestLocalPeak = -1.0
        for (t in diaSearchStart..diaSearchEnd) {
            if (smooth[t] >= smooth[t - 1] && smooth[t] > smooth[t + 1] && smooth[t] in 0.12..0.96) {
                if (smooth[t] > bestLocalPeak) {
                    bestLocalPeak = smooth[t]
                    diaIdx = t
                }
            }
        }
        if (diaIdx == null) {
            val infStart = (sysIdx + 14).coerceAtMost(70)
            val infEnd = 72
            var bestD1 = Double.NEGATIVE_INFINITY
            var bestIdx = -1
            for (t in infStart..infEnd) {
                if (d1[t] > bestD1 && smooth[t] in 0.12..0.92) {
                    bestD1 = d1[t]
                    bestIdx = t
                }
            }
            if (bestIdx >= 0) diaIdx = bestIdx
        }

        // 4. Dicrotic notch: minimum between systolic peak and diastolic peak
        val notchIdx: Int? = diaIdx?.let { dIdx ->
            val nStart = (sysIdx + 4).coerceAtMost(dIdx - 1)
            val nEnd = (dIdx - 1).coerceAtLeast(nStart)
            var minI = nStart
            var minV = smooth[nStart]
            for (t in (nStart + 1)..nEnd) {
                if (smooth[t] < minV) {
                    minV = smooth[t]
                    minI = t
                }
            }
            minI
        }

        // 5. Peak-to-peak time ΔT, Reflection Index RI, Stiffness Index SI
        val deltaTMs = diaIdx?.let { dIdx ->
            val ms = ((dIdx - sysIdx).toDouble() / TEMPLATE_POINTS) * meanDurationMs
            ms.takeIf { it in 100.0..450.0 }
        }
        val riPercent = diaIdx?.let { dIdx ->
            ((smooth[dIdx] / sysVal.coerceAtLeast(1e-6)) * 100.0).coerceIn(10.0, 98.0)
        }
        val heightM = userHeightMeters?.takeIf { it in 1.20..2.30 } ?: REFERENCE_HEIGHT_METERS
        val siMps = deltaTMs?.let { dt ->
            (heightM / (dt / 1000.0)).takeIf { it in 3.5..20.0 }
        }

        // 6. APG b/a ratio around systolic upstroke
        val bOverA: Double? = run {
            var aIdx = 2
            var aVal = Double.NEGATIVE_INFINITY
            for (t in 2..sysIdx) {
                if (d2[t] > aVal) {
                    aVal = d2[t]
                    aIdx = t
                }
            }
            if (aVal <= 1e-6) return@run null
            val bEnd = (sysIdx + 10).coerceAtMost(TEMPLATE_POINTS - 3)
            var bVal = Double.POSITIVE_INFINITY
            for (t in (aIdx + 1)..bEnd) {
                if (d2[t] < bVal) bVal = d2[t]
            }
            if (bVal < 0.0) (bVal / aVal).coerceIn(-1.5, -0.05) else null
        }

        // 7. Wellness vascular age trend relative to chronological age (Millasseau reference curve)
        val refAge = userAgeYears?.coerceIn(18, 90)
        val ageDelta = if (siMps != null && refAge != null) {
            val expectedSi = EXPECTED_SI_INTERCEPT + EXPECTED_SI_SLOPE_PER_YEAR * refAge
            ((siMps - expectedSi) / EXPECTED_SI_SLOPE_PER_YEAR).roundToInt().coerceIn(-10, 10)
        } else null
        val estVascularAge = if (refAge != null && ageDelta != null) {
            (refAge + ageDelta).coerceIn(18, 90)
        } else null
        val tier = when {
            ageDelta != null -> when {
                ageDelta <= -2 -> ElasticityTier.ELASTIC
                ageDelta <= 2 -> ElasticityTier.NORMAL
                else -> ElasticityTier.STIFF_TREND
            }
            siMps != null -> when {
                siMps < 7.2 -> ElasticityTier.ELASTIC
                siMps <= 9.8 -> ElasticityTier.NORMAL
                else -> ElasticityTier.STIFF_TREND
            }
            else -> null
        }

        cachedState = VascularDspState(
            sampleCount = logicalIndex,
            effectiveSampleRateHz = sampleRateHz,
            sqi = latestSqi,
            isArtifact = latestIsArtifact,
            cleanBeatCount = beatCount,
            meanHrBpm = round1(meanHr),
            deltaTMs = deltaTMs?.let(::round1),
            stiffnessIndexMps = siMps?.let(::round2),
            reflectionIndexPercent = riPercent?.let(::round1),
            apgBOverA = bOverA?.let(::round2),
            estimatedVascularAge = estVascularAge,
            vascularAgeDeltaYears = ageDelta,
            elasticityTier = tier,
            usesReferenceHeight = userHeightMeters == null,
            systolicPeakIndex = sysIdx,
            dicroticNotchIndex = notchIdx,
            diastolicPeakIndex = diaIdx,
            ensembleTemplate = smooth.map { it.toFloat() },
            recentWaveform = recentWaveform.toList(),
        )
    }

    private fun smooth5(src: DoubleArray): DoubleArray {
        val n = src.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val s0 = src[(i - 2).coerceAtLeast(0)]
            val s1 = src[(i - 1).coerceAtLeast(0)]
            val s2 = src[i]
            val s3 = src[(i + 1).coerceAtMost(n - 1)]
            val s4 = src[(i + 2).coerceAtMost(n - 1)]
            out[i] = (s0 + 2.0 * s1 + 3.0 * s2 + 2.0 * s3 + s4) / 9.0
        }
        return out
    }

    /**
     * Exact 3-section SOS biquad cascade (Direct Form II Transposed):
     * 3rd-order Butterworth bandpass `0.5–8.0 Hz` (`-3.01 dB` at 0.5/8.0 Hz, `0.00 dB` at 2.0 Hz)
     * parameterized for 25 Hz, 50 Hz, or 100 Hz sampling.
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
                25.0 -> SosCascade(SOS_25, ZI_25)
                50.0 -> SosCascade(SOS_50, ZI_50)
                else -> SosCascade(SOS_100, ZI_100)
            }
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 100.0
        const val TRANSIENT_SECONDS = 1.5
        const val SQI_WINDOW_SECONDS = 4.0
        const val SQI_STEP_SECONDS = 1.0
        const val SQI_THRESHOLD = 0.80
        const val MIN_PEAK_DIST_SECONDS = 0.40
        const val MIN_IBI_MS = 450.0
        const val MAX_IBI_MS = 1350.0
        const val TEMPLATE_POINTS = 100
        const val MIN_BEATS_FOR_MORPHOLOGY = 6
        const val MAX_ENSEMBLE_BEATS = 40
        const val WAVEFORM_DISPLAY_SECONDS = 3.0
        const val REFERENCE_HEIGHT_METERS = 1.70
        private const val EXPECTED_SI_INTERCEPT = 5.4
        private const val EXPECTED_SI_SLOPE_PER_YEAR = 0.085

        fun snapSupportedRate(rateHz: Double): Double = when {
            rateHz >= 75.0 -> 100.0
            rateHz >= 37.5 -> 50.0
            else -> 25.0
        }

        private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
        private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

        private val SOS_25 = arrayOf(
            doubleArrayOf(2.5691560124846330e-01, 5.1383120249692660e-01, 2.5691560124846330e-01, 1.0, 5.7567576416326827e-01, 4.0072224257516714e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -6.8979510199258876e-01, -1.5838444032453627e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.8715944480935343e+00, 8.8701530488594216e-01),
        )
        private val ZI_25 = arrayOf(
            doubleArrayOf(2.6305173402008430e-01, 4.8553124593817124e-02),
            doubleArrayOf(-5.1996733526854766e-01, -5.1996733526854766e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_50 = arrayOf(
            doubleArrayOf(4.9532996357253174e-02, 9.9065992714506348e-02, 4.9532996357253174e-02, 1.0, -8.0163020317858580e-01, 4.4959933277646735e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.2799166268639646e+00, 3.2491969623290645e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9390043038360352e+00, 9.4303006708021686e-01),
        )
        private val ZI_50 = arrayOf(
            doubleArrayOf(2.5624080732992244e-01, -8.7942701761023506e-02),
            doubleArrayOf(-3.0577380368717555e-01, -3.0577380368717560e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_100 = arrayOf(
            doubleArrayOf(8.5986860863219456e-03, 1.7197372172643891e-02, 8.5986860863219456e-03, 1.0, -1.4543775493164128e+00, 6.4864818637634025e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.5998427471499066e+00, 6.1280078813993188e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9702236431403235e+00, 9.7124785599424479e-01),
        )
        private val ZI_100 = arrayOf(
            doubleArrayOf(1.6844682560713017e-01, -1.0624156397970691e-01),
            doubleArrayOf(-1.7704551169345220e-01, -1.7704551169345217e-01),
            doubleArrayOf(0.0, 0.0),
        )
    }
}
