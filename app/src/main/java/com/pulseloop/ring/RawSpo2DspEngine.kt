package com.pulseloop.ring

import kotlin.math.sqrt

/**
 * Pure-Kotlin real-time optical SpO₂ DSP engine for Red + IR `06 0f` MulPPG streams
 * (enabled via YCBT `03 f9` `AppConfigureRealTimeAcquisitionOfPpg`, `sampleType = 0x06`).
 *
 * Pipeline:
 *  1. Logical 25 Hz clock driven by wrapping 8-bit packet `seq`; packet drops increment
 *     [segmentId], reset filters, and discard [transientSeconds] (1.5 s) of IIR startup transient.
 *  2. Symmetric 3rd-order Butterworth bandpass filter (`0.75–3.5 Hz` @ 25 Hz, identical SOS
 *     coefficients on Red and IR so filter magnitude/phase cancels identically in the AC ratio
 *     while suppressing `0.15–0.45 Hz` respiratory/vasomotor common-mode leakage).
 *  3. 4 s sliding windows (1 s step):
 *       - DC = raw channel mean; AC = bandpass-filtered RMS
 *       - Perfusion Index PI = (AC / DC) * 100 %
 *       - Cross-channel SQI = Pearson correlation between bandpass Red and IR
 *       - Motion / slip guard: rejects windows with SQI < [sqiThreshold], low DC/PI, or large DC step
 *       - Ratio-of-Ratios R = (AC_red / DC_red) / (AC_ir / DC_ir)
 *       - Standard reflective optical curve (Maxim quadratic):
 *           SpO2_raw = -45.060 * R^2 + 30.354 * R + 94.845
 *       - Optional user-supplied single-point calibration offset (default 0.0 % = uncalibrated).
 *  4. Robust settlement uses the median of all clean windows to resist isolated motion glitches.
 */
class RawSpo2DspEngine(
    sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
    val transientSeconds: Double = DEFAULT_TRANSIENT_SECONDS,
    val windowSeconds: Double = DEFAULT_WINDOW_SECONDS,
    val stepSeconds: Double = DEFAULT_STEP_SECONDS,
    val sqiThreshold: Double = DEFAULT_SQI_THRESHOLD,
    val waveformWindowSamples: Int = DEFAULT_WAVEFORM_WINDOW_SAMPLES,
    calibrationOffsetPercent: Double = 0.0,
) {
    data class Spo2WindowOutput(
        val segmentId: Int,
        val startTimeSec: Double,
        val endTimeSec: Double,
        val sqi: Double,
        val isArtifact: Boolean,
        val ratioR: Double?,
        val spo2Percent: Double?,
        val irPiPercent: Double?,
        val redPiPercent: Double?,
        val dcIr: Double? = null,
        val dcRed: Double? = null,
        val acIr: Double? = null,
        val acRed: Double? = null,
        val rawRatioR: Double? = null,
    )

    data class RawSpo2DspState(
        val segmentId: Int,
        val sampleCount: Long,
        val sqi: Double?,
        val isArtifact: Boolean,
        val latestSpo2Percent: Double?,
        val medianSpo2Percent: Double?,
        val latestRatioR: Double?,
        val medianRatioR: Double?,
        val irPiPercent: Double?,
        val redPiPercent: Double?,
        val calibrationOffsetPercent: Double,
        val cleanWindowCount: Int,
        val totalWindowCount: Int,
        val cleanWindowCoverage: Double?,
        val windows: List<Spo2WindowOutput>,
        val recentIrWaveform: List<Float> = emptyList(),
        val recentRedWaveform: List<Float> = emptyList(),
    ) {
        val isLowPerfusion: Boolean
            get() = irPiPercent != null && irPiPercent < LOW_PERFUSION_IR_PI_PERCENT
    }

    private data class FilteredSample(
        val logicalIndex: Long,
        val timeSec: Double,
        val irRaw: Double,
        val redRaw: Double,
        val irBp: Double,
        val redBp: Double,
    )

    var sampleRateHz: Double = snapSupportedRate(sampleRateHz)
        private set

    @Volatile
    private var offsetPercent: Double = clampCalibrationOffset(calibrationOffsetPercent)

    private var transientSamples = kotlin.math.ceil(transientSeconds * this.sampleRateHz).toInt().coerceAtLeast(0)
    private var windowSamples = (windowSeconds * this.sampleRateHz).toInt().coerceAtLeast(10)
    private var stepSamples = (stepSeconds * this.sampleRateHz).toInt().coerceAtLeast(1)
    private var minFlushWindowSamples = (2.0 * this.sampleRateHz).toInt().coerceAtLeast(10)
    private var segRetentionLimit = maxOf(DEFAULT_MAX_SEG_SAMPLES, windowSamples + 64)
    private val maxRetainedWindows = DEFAULT_MAX_RETAINED_WINDOWS
    private var maxWaveformSamples = computeWaveformSamples(waveformWindowSamples, this.sampleRateHz)

    private var irFilter = SosCascade.forSampleRate(this.sampleRateHz)
    private var redFilter = SosCascade.forSampleRate(this.sampleRateHz)

    private var lastSeq: Int? = null
    private var lastPacketSize: Int = 0
    private var segmentId: Int = 0
    private var logicalSampleIndex: Long = 0L
    private var samplesInSegment: Int = 0
    private var samplesSinceEval: Int = 0
    private var windowsInSegment: Int = 0

    private val segSamples = ArrayList<FilteredSample>()
    private val allWindows = ArrayList<Spo2WindowOutput>()
    private val cleanRatios = ArrayList<Double>()
    private val recentIrWave = ArrayDeque<Float>()
    private val recentRedWave = ArrayDeque<Float>()

    private var latestSqi: Double? = null
    private var latestIsArtifact: Boolean = false
    private var latestRatioR: Double? = null
    private var latestIrPi: Double? = null
    private var latestRedPi: Double? = null
    private var totalWindowsCount: Int = 0
    private var cleanWindowsCount: Int = 0

    fun setCalibrationOffset(offset: Double) {
        offsetPercent = clampCalibrationOffset(offset)
    }

    fun getCalibrationOffset(): Double = offsetPercent

    /**
     * Switches the SpO₂ DSP engine to the nearest supported sample rate (`25.0`, `50.0`, or `100.0` Hz),
     * installs the matching symmetric `0.75–3.5 Hz` Butterworth SOS cascade on Red & IR, and resets state.
     */
    fun setSampleRateHz(rateHz: Double) {
        sampleRateHz = snapSupportedRate(rateHz)
        transientSamples = kotlin.math.ceil(transientSeconds * sampleRateHz).toInt().coerceAtLeast(0)
        windowSamples = (windowSeconds * sampleRateHz).toInt().coerceAtLeast(10)
        stepSamples = (stepSeconds * sampleRateHz).toInt().coerceAtLeast(1)
        minFlushWindowSamples = (2.0 * sampleRateHz).toInt().coerceAtLeast(10)
        segRetentionLimit = maxOf(DEFAULT_MAX_SEG_SAMPLES, windowSamples + 64)
        maxWaveformSamples = computeWaveformSamples(waveformWindowSamples, sampleRateHz)
        irFilter = SosCascade.forSampleRate(sampleRateHz)
        redFilter = SosCascade.forSampleRate(sampleRateHz)
        reset()
    }

    fun reset() {
        irFilter.reset()
        redFilter.reset()
        lastSeq = null
        lastPacketSize = 0
        segmentId = 0
        logicalSampleIndex = 0L
        samplesInSegment = 0
        samplesSinceEval = 0
        windowsInSegment = 0
        segSamples.clear()
        allWindows.clear()
        cleanRatios.clear()
        recentIrWave.clear()
        recentRedWave.clear()
        latestSqi = null
        latestIsArtifact = false
        latestRatioR = null
        latestIrPi = null
        latestRedPi = null
        totalWindowsCount = 0
        cleanWindowsCount = 0
    }

    fun ingest(frame: RingDecodedEvent.MulPpgWaveform): RawSpo2DspState {
        val count = minOf(frame.ir.size, frame.red.size)
        if (count == 0) return snapshot()

        val seq = frame.seq and 0xFF
        val prevSeq = lastSeq
        if (prevSeq != null) {
            val expected = (prevSeq + 1) and 0xFF
            if (seq != expected) {
                val droppedPackets = (seq - expected) and 0xFF
                val gapSamples = droppedPackets * (if (lastPacketSize > 0) lastPacketSize else count)
                logicalSampleIndex += gapSamples.toLong()
                startNewSegment()
            }
        }
        lastSeq = seq
        lastPacketSize = count

        for (i in 0 until count) {
            processSample(
                irRaw = frame.ir[i].toDouble(),
                redRaw = frame.red[i].toDouble(),
            )
        }
        return snapshot()
    }

    /** Evaluates any trailing partial window (>= 2 s) when closing a capture. */
    fun flush(): RawSpo2DspState {
        if (segSamples.size >= minFlushWindowSamples &&
            (windowsInSegment == 0 || samplesSinceEval >= minFlushWindowSamples / 2)
        ) {
            val start = (segSamples.size - windowSamples).coerceAtLeast(0)
            evaluateWindow(start, segSamples.size)
            samplesSinceEval = 0
        }
        return snapshot()
    }

    fun snapshot(): RawSpo2DspState {
        val off = offsetPercent
        val medR = medianOf(cleanRatios)
        val latestR = latestRatioR
        val coverage = if (totalWindowsCount > 0) {
            cleanWindowsCount.toDouble() / totalWindowsCount.toDouble()
        } else {
            null
        }
        return RawSpo2DspState(
            segmentId = segmentId,
            sampleCount = logicalSampleIndex,
            sqi = latestSqi,
            isArtifact = latestIsArtifact,
            latestSpo2Percent = latestR?.let { ratioToSpo2(it, off) },
            medianSpo2Percent = medR?.let { ratioToSpo2(it, off) },
            latestRatioR = latestR,
            medianRatioR = medR,
            irPiPercent = latestIrPi,
            redPiPercent = latestRedPi,
            calibrationOffsetPercent = off,
            cleanWindowCount = cleanWindowsCount,
            totalWindowCount = totalWindowsCount,
            cleanWindowCoverage = coverage,
            windows = allWindows.toList(),
            recentIrWaveform = recentIrWave.toList(),
            recentRedWaveform = recentRedWave.toList(),
        )
    }

    private fun startNewSegment() {
        segmentId++
        irFilter.reset()
        redFilter.reset()
        samplesInSegment = 0
        samplesSinceEval = 0
        windowsInSegment = 0
        segSamples.clear()
    }

    private fun processSample(irRaw: Double, redRaw: Double) {
        if (samplesInSegment == 0) {
            irFilter.initSteadyState(irRaw)
            redFilter.initSteadyState(redRaw)
        }
        val irBp = irFilter.step(irRaw)
        val redBp = redFilter.step(redRaw)
        val idx = logicalSampleIndex
        val tSec = idx / sampleRateHz
        logicalSampleIndex++
        samplesInSegment++

        if (samplesInSegment <= transientSamples) return

        segSamples.add(
            FilteredSample(
                logicalIndex = idx,
                timeSec = tSec,
                irRaw = irRaw,
                redRaw = redRaw,
                irBp = irBp,
                redBp = redBp,
            )
        )
        recentIrWave.addLast(irBp.toFloat())
        if (recentIrWave.size > maxWaveformSamples) recentIrWave.removeFirst()
        recentRedWave.addLast(redBp.toFloat())
        if (recentRedWave.size > maxWaveformSamples) recentRedWave.removeFirst()

        samplesSinceEval++
        if (segSamples.size >= windowSamples && (windowsInSegment == 0 || samplesSinceEval >= stepSamples)) {
            evaluateWindow(segSamples.size - windowSamples, segSamples.size)
            samplesSinceEval = 0
        }

        if (segSamples.size > segRetentionLimit) {
            val drop = segSamples.size - windowSamples
            if (drop > 0) {
                segSamples.subList(0, drop).clear()
            }
        }
    }

    private fun evaluateWindow(startIdx: Int, endIdxExclusive: Int) {
        val n = endIdxExclusive - startIdx
        if (n < 10) return

        var sumIrRaw = 0.0
        var sumRedRaw = 0.0
        var minIrRaw = Double.POSITIVE_INFINITY
        var maxIrRaw = Double.NEGATIVE_INFINITY
        var minRedRaw = Double.POSITIVE_INFINITY
        var maxRedRaw = Double.NEGATIVE_INFINITY

        var sumIrBp = 0.0
        var sumRedBp = 0.0
        for (i in startIdx until endIdxExclusive) {
            val s = segSamples[i]
            sumIrRaw += s.irRaw
            sumRedRaw += s.redRaw
            if (s.irRaw < minIrRaw) minIrRaw = s.irRaw
            if (s.irRaw > maxIrRaw) maxIrRaw = s.irRaw
            if (s.redRaw < minRedRaw) minRedRaw = s.redRaw
            if (s.redRaw > maxRedRaw) maxRedRaw = s.redRaw
            sumIrBp += s.irBp
            sumRedBp += s.redBp
        }

        val dcIr = sumIrRaw / n
        val dcRed = sumRedRaw / n
        val meanIrBp = sumIrBp / n
        val meanRedBp = sumRedBp / n

        var ssIr = 0.0
        var ssRed = 0.0
        var cov = 0.0
        for (i in startIdx until endIdxExclusive) {
            val s = segSamples[i]
            val di = s.irBp - meanIrBp
            val dr = s.redBp - meanRedBp
            ssIr += di * di
            ssRed += dr * dr
            cov += di * dr
        }

        val acIr = sqrt(ssIr / n)
        val acRed = sqrt(ssRed / n)
        val denom = sqrt(ssIr * ssRed)
        val sqi = if (denom > 1e-12) (cov / denom).coerceIn(-1.0, 1.0) else 0.0

        val dcValid = dcIr >= MIN_DC_COUNTS && dcRed >= MIN_DC_COUNTS &&
            dcIr <= MAX_DC_COUNTS && dcRed <= MAX_DC_COUNTS
        val irDriftRatio = if (dcIr > 1e-6) (maxIrRaw - minIrRaw) / dcIr else 1.0
        val redDriftRatio = if (dcRed > 1e-6) (maxRedRaw - minRedRaw) / dcRed else 1.0
        val dcStable = irDriftRatio <= MAX_DC_DRIFT_RATIO && redDriftRatio <= MAX_DC_DRIFT_RATIO

        val piIr = if (dcIr > 1e-6) (acIr / dcIr) * 100.0 else 0.0
        val piRed = if (dcRed > 1e-6) (acRed / dcRed) * 100.0 else 0.0
        val piValid = piIr >= MIN_IR_PI_PERCENT && piRed >= MIN_RED_PI_PERCENT

        val rawR = if (dcValid && piValid && acIr > 1e-9) {
            (acRed / dcRed) / (acIr / dcIr)
        } else {
            null
        }
        val rValid = rawR != null && rawR in MIN_RATIO_R..MAX_RATIO_R

        val isArtifact = !dcValid || !dcStable || !piValid || !rValid || sqi < sqiThreshold
        val acceptedR = if (!isArtifact) rawR else null
        val spo2 = acceptedR?.let { ratioToSpo2(it, offsetPercent) }

        windowsInSegment++
        totalWindowsCount++
        latestSqi = sqi
        latestIsArtifact = isArtifact
        latestIrPi = if (dcValid) piIr else null
        latestRedPi = if (dcValid) piRed else null
        if (!isArtifact && acceptedR != null) {
            cleanWindowsCount++
            latestRatioR = acceptedR
            cleanRatios.add(acceptedR)
            if (cleanRatios.size > maxRetainedWindows) {
                cleanRatios.removeAt(0)
            }
        }

        allWindows.add(
            Spo2WindowOutput(
                segmentId = segmentId,
                startTimeSec = segSamples[startIdx].timeSec,
                endTimeSec = segSamples[endIdxExclusive - 1].timeSec,
                sqi = sqi,
                isArtifact = isArtifact,
                ratioR = acceptedR,
                spo2Percent = spo2,
                irPiPercent = if (dcValid) piIr else null,
                redPiPercent = if (dcValid) piRed else null,
                dcIr = dcIr,
                dcRed = dcRed,
                acIr = acIr,
                acRed = acRed,
                rawRatioR = rawR,
            )
        )
        if (allWindows.size > maxRetainedWindows) {
            allWindows.removeAt(0)
        }
    }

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
        const val DEFAULT_WINDOW_SECONDS = 4.0
        const val DEFAULT_STEP_SECONDS = 1.0
        const val DEFAULT_SQI_THRESHOLD = 0.85
        const val DEFAULT_WAVEFORM_WINDOW_SAMPLES = 125
        const val DEFAULT_MAX_SEG_SAMPLES = 256
        const val DEFAULT_MAX_RETAINED_WINDOWS = 120

        const val MIN_DC_COUNTS = 1_000.0
        const val MAX_DC_COUNTS = 16_000_000.0
        const val MAX_DC_DRIFT_RATIO = 0.15
        const val MIN_IR_PI_PERCENT = 0.16
        const val LOW_PERFUSION_IR_PI_PERCENT = 0.20
        const val MIN_RED_PI_PERCENT = 0.06
        const val MIN_RATIO_R = 0.25
        const val MAX_RATIO_R = 1.80
        const val MIN_SPO2_PERCENT = 70.0
        const val MAX_SPO2_PERCENT = 100.0
        const val MIN_CALIBRATION_OFFSET = -15.0
        const val MAX_CALIBRATION_OFFSET = 15.0

        /**
         * Standard reflective oximetry quadratic calibration curve (Maxim empirical Beer-Lambert
         * fit for ~660 nm Red / ~880–940 nm IR PPG) plus an optional user single-point offset.
         */
        fun ratioToSpo2(ratioR: Double, calibrationOffsetPercent: Double = 0.0): Double {
            val uncalibrated = -45.060 * ratioR * ratioR + 30.354 * ratioR + 94.845
            return (uncalibrated + clampCalibrationOffset(calibrationOffsetPercent))
                .coerceIn(MIN_SPO2_PERCENT, MAX_SPO2_PERCENT)
        }

        fun clampCalibrationOffset(offset: Double): Double =
            if (offset.isFinite()) offset.coerceIn(MIN_CALIBRATION_OFFSET, MAX_CALIBRATION_OFFSET) else 0.0

        private fun medianOf(values: List<Double>): Double? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
        }

        fun snapSupportedRate(rateHz: Double): Double = when {
            rateHz >= 75.0 -> 100.0
            rateHz >= 37.5 -> 50.0
            else -> 25.0
        }

        private fun computeWaveformSamples(configured: Int, rateHz: Double): Int =
            if (configured == DEFAULT_WAVEFORM_WINDOW_SAMPLES) {
                kotlin.math.round(5.0 * rateHz).toInt().coerceAtLeast(1)
            } else {
                configured.coerceAtLeast(1)
            }

        // 3rd-order Butterworth bandpass [0.75, 3.5] Hz SOS sections for 25 / 50 / 100 Hz
        private val SOS_25 = arrayOf(
            doubleArrayOf(2.3033552196294153e-02, 4.6067104392588307e-02, 2.3033552196294153e-02, 1.0, -1.3453101838367061e+00, 4.7056428121225125e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.0627219693879058e+00, 5.9193006215107846e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.8359810256576936e+00, 8.7279126139901875e-01),
        )
        private val ZI_25 = arrayOf(
            doubleArrayOf(7.1254484975357324e-01, -3.2310336979250165e-01),
            doubleArrayOf(-7.3557840194986768e-01, -7.3557840194986757e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_50 = arrayOf(
            doubleArrayOf(3.7562010279208824e-03, 7.5124020558417649e-03, 3.7562010279208824e-03, 1.0, -1.6672867493786137e+00, 7.0281177124035710e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.6081689198639035e+00, 7.5946591713999945e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9257448005339242e+00, 9.3529433943677387e-01),
        )
        private val ZI_50 = arrayOf(
            doubleArrayOf(4.1917961503314122e-01, -2.9348806897894003e-01),
            doubleArrayOf(-4.2293581606106262e-01, -4.2293581606106151e-01),
            doubleArrayOf(0.0, 0.0),
        )

        private val SOS_100 = arrayOf(
            doubleArrayOf(5.4646231255301369e-04, 1.0929246251060274e-03, 5.4646231255301369e-04, 1.0, -1.8310351940881138e+00, 8.4058781876813671e-01),
            doubleArrayOf(1.0, 0.0, -1.0, 1.0, -1.8296496952661125e+00, 8.7018767964982546e-01),
            doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.9648112417490320e+00, 9.6724047360903265e-01),
        )
        private val ZI_100 = arrayOf(
            doubleArrayOf(2.2827538753812110e-01, -1.9179839733991522e-01),
            doubleArrayOf(-2.2882184985067436e-01, -2.2882184985067439e-01),
            doubleArrayOf(0.0, 0.0),
        )
    }
}
