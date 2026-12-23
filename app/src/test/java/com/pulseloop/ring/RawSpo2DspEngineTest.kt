package com.pulseloop.ring

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class RawSpo2DspEngineTest {

    @Test
    fun `03 f9 wire commands match hardware-verified Red+IR and Green+IR payloads`() {
        val redIr = YCBTWaveControl.configurePpgRedIr()
        assertEquals(18, redIr.size)
        assertArrayEquals(
            byteArrayOf(
                0x03, 0xf9.toByte(),
                0x06, 0x04, 0x01, 0x01, 0x00, 0x01, 0x01, 0x00,
                0, 0, 0, 0, 0, 0, 0, 0,
            ),
            redIr,
        )

        val greenIr = YCBTWaveControl.configurePpgGreenIr()
        assertEquals(18, greenIr.size)
        assertArrayEquals(
            byteArrayOf(
                0x03, 0xf9.toByte(),
                0x05, 0x04, 0x00, 0x01, 0x01, 0x00, 0x01, 0x01,
                0, 0, 0, 0, 0, 0, 0, 0,
            ),
            greenIr,
        )
    }

    @Test
    fun `recovers known ratio R and Maxim SpO2 from clean Red+IR cardiac waveform`() {
        val engine = RawSpo2DspEngine()
        val fs = 25.0
        val freqHz = 1.2 // 72 bpm
        val dcIr = 40_000.0
        val dcRed = 38_000.0
        val acIrAmp = 400.0 // PI_ir = 1.0% (peak), ~0.707% RMS
        val targetR = 0.50
        val acRedAmp = targetR * (acIrAmp / dcIr) * dcRed // exact R = 0.50

        val samplesPerPacket = 21
        var state = engine.snapshot()
        for (pkt in 0 until 15) { // ~12.6 s
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * freqHz * t)
                ir.add((dcIr + acIrAmp * wave).roundToInt())
                red.add((dcRed + acRedAmp * wave).roundToInt())
            }
            state = engine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                )
            )
        }

        assertFalse(state.isArtifact)
        assertTrue((state.sqi ?: 0.0) >= 0.99)
        assertTrue(state.cleanWindowCount >= 6)
        assertEquals(state.totalWindowCount, state.cleanWindowCount)
        assertEquals(1.0, state.cleanWindowCoverage!!, 1e-6)
        assertNotNull(state.medianRatioR)
        assertEquals(targetR, state.medianRatioR!!, 0.02)
        val expectedSpo2 = RawSpo2DspEngine.ratioToSpo2(targetR)
        assertEquals(expectedSpo2, state.medianSpo2Percent!!, 0.5)
        assertTrue((state.irPiPercent ?: 0.0) in 0.5..0.9)
        assertTrue((state.redPiPercent ?: 0.0) in 0.25..0.45)
        assertEquals(125, state.recentIrWaveform.size)
        assertEquals(125, state.recentRedWaveform.size)

        // Calibration offset shifts SpO2 cleanly without altering Ratio R
        engine.setCalibrationOffset(1.0)
        val shifted = engine.snapshot()
        assertEquals(state.medianRatioR!!, shifted.medianRatioR!!, 1e-9)
        assertEquals(
            (state.medianSpo2Percent!! + 1.0).coerceIn(70.0, 100.0),
            shifted.medianSpo2Percent!!,
            1e-6,
        )
    }

    @Test
    fun `rejects anti-phase motion artifact and flat off-finger signal`() {
        val engine = RawSpo2DspEngine()
        val fs = 25.0
        val samplesPerPacket = 21
        var state = engine.snapshot()

        // Anti-phase Red vs IR (motion artifact -> negative correlation)
        for (pkt in 0 until 10) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * 1.2 * t)
                ir.add((40_000.0 + 400.0 * wave).roundToInt())
                red.add((38_000.0 - 200.0 * wave).roundToInt())
            }
            state = engine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                )
            )
        }
        assertTrue(state.isArtifact)
        assertEquals(0, state.cleanWindowCount)
        assertNull(state.medianSpo2Percent)

        // Reset and feed flat zero-AC signal (off-finger)
        engine.reset()
        for (pkt in 0 until 10) {
            state = engine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt,
                    green = emptyList(),
                    ir = List(samplesPerPacket) { 38_000 },
                    red = List(samplesPerPacket) { 37_000 },
                    _timestamp = Instant.EPOCH,
                )
            )
        }
        assertTrue(state.isArtifact)
        assertEquals(0, state.cleanWindowCount)
        assertNull(state.medianSpo2Percent)
    }

    @Test
    fun `ignores green-ir frames with empty red channel and splits segment on packet gap`() {
        val engine = RawSpo2DspEngine()
        val ignored = engine.ingest(
            RingDecodedEvent.MulPpgWaveform(
                sampleType = 0x05,
                seq = 0,
                green = List(21) { 36_000 },
                ir = List(21) { 38_000 },
                red = emptyList(),
                _timestamp = Instant.EPOCH,
            )
        )
        assertEquals(0L, ignored.sampleCount)
        assertEquals(0, ignored.segmentId)

        engine.ingest(
            RingDecodedEvent.MulPpgWaveform(
                sampleType = 0x06,
                seq = 1,
                green = emptyList(),
                ir = List(21) { 38_000 },
                red = List(21) { 37_000 },
                _timestamp = Instant.EPOCH,
            )
        )
        val afterGap = engine.ingest(
            RingDecodedEvent.MulPpgWaveform(
                sampleType = 0x06,
                seq = 4, // skipped 2 & 3
                green = emptyList(),
                ir = List(21) { 38_000 },
                red = List(21) { 37_000 },
                _timestamp = Instant.EPOCH,
            )
        )
        assertEquals(1, afterGap.segmentId)
    }

    @Test
    fun `RawSpo2SpotSettler settles only after lock-in and clean windows and tags confidence`() {
        val settler = RawSpo2SpotSettler()
        // Rejected when only 1 clean window
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                mode = RawPpgMode.RED_IR,
                isLocked = true,
                sqi = 0.96,
                isArtifact = false,
                cleanSqiWindowCount = 1,
                totalSqiWindowCount = 1,
                cleanWindowCoverage = 1.0,
                medianSpo2Percent = 98.4,
                medianRatioR = 0.52,
            )
        )
        assertNull(settler.settle())

        // Accepted when >= 2 clean windows (uncalibrated -> confidenceRaw = "partial")
        settler.record(
            RawPpgLiveState(
                isSupported = true,
                isConnected = true,
                isStreaming = true,
                mode = RawPpgMode.RED_IR,
                isLocked = true,
                sqi = 0.97,
                isArtifact = false,
                cleanSqiWindowCount = 4,
                totalSqiWindowCount = 4,
                cleanWindowCoverage = 1.0,
                medianSpo2Percent = 98.4,
                medianRatioR = 0.52,
                spo2CalibrationOffsetPercent = 0.0,
            )
        )
        val settled = settler.settle()
        assertNotNull(settled)
        assertFalse(settled!!.isCalibrated)
        val uncalEntities = RawSpo2SpotSettler.buildMeasurementEntities(settled, timestampMillis = 1234L)
        assertEquals(1, uncalEntities.size)
        assertEquals(MeasurementKind.SPO2.name, uncalEntities[0].kindRaw)
        assertEquals(98.0, uncalEntities[0].value, 1e-6)
        assertEquals(RawPpgSpotSettler.SOURCE_RAW_PPG, uncalEntities[0].sourceRaw)
        assertEquals("partial", uncalEntities[0].confidenceRaw)

        // Calibrated offset -> confidenceRaw = "known"
        val calEntities = RawSpo2SpotSettler.buildMeasurementEntities(
            settled.copy(spo2Percent = 99.1, calibrationOffsetPercent = 1.0),
            timestampMillis = 5678L,
        )
        assertEquals(99.0, calEntities[0].value, 1e-6)
        assertEquals("known", calEntities[0].confidenceRaw)
    }

    @Test
    fun `03 0a and 03 f8 sample rate wire builders match Yucheng SDK layout`() {
        assertArrayEquals(
            byteArrayOf(0x03, 0x0a, 0x00),
            YCBTWaveControl.querySampleRate(),
        )
        assertArrayEquals(
            byteArrayOf(0x03, 0xf8.toByte(), 0x00, 0x88.toByte(), 0x13, 0x00, 0x00),
            YCBTWaveControl.configureSampleRate(sampleRateTimes100 = 5000),
        )
        assertArrayEquals(
            byteArrayOf(0x03, 0xf8.toByte(), 0x00, 0x10, 0x27, 0x00, 0x00),
            YCBTWaveControl.configureSampleRate(sampleRateTimes100 = 10000),
        )
    }

    @Test
    fun `0_75 Hz high-pass suppresses slow respiratory drift leakage into R and clamps offset to 15`() {
        val engine = RawSpo2DspEngine()
        val fs = 25.0
        val dcIr = 36_687.0
        val dcRed = 36_303.0
        val cardiacIr = 220.0
        val targetR = 0.55
        val cardiacRed = targetR * (cardiacIr / dcIr) * dcRed
        // Inject a strong 0.25 Hz respiratory slow wave whose R_drift = 1.64 (real 9676 capture behavior)
        val driftIr = 220.0
        val driftRed = 1.64 * (driftIr / dcIr) * dcRed

        val samplesPerPacket = 21
        var state = engine.snapshot()
        for (pkt in 0 until 16) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val heart = sin(2.0 * PI * 1.45 * t)
                val breath = sin(2.0 * PI * 0.25 * t)
                ir.add((dcIr + cardiacIr * heart + driftIr * breath).roundToInt())
                red.add((dcRed + cardiacRed * heart + driftRed * breath).roundToInt())
            }
            state = engine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                )
            )
        }
        assertNotNull(state.medianRatioR)
        assertEquals(targetR, state.medianRatioR!!, 0.04)
        assertFalse(state.isLowPerfusion)

        assertEquals(15.0, RawSpo2DspEngine.clampCalibrationOffset(22.0), 1e-9)
        assertEquals(-15.0, RawSpo2DspEngine.clampCalibrationOffset(-22.0), 1e-9)
    }

    @Test
    fun `rejects loose-fit low-perfusion Smart Ring 9676 signal and accepts snug firm contact`() {
        // Loose-fit capture profile: IR PI ~0.14%, R ~1.03 -> must be rejected as artifact / low perfusion
        val looseEngine = RawSpo2DspEngine(sampleRateHz = 100.0)
        val samplesPerPacket = 21
        var looseState = looseEngine.snapshot()
        for (pkt in 0 until 50) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / 100.0
                val heart = sin(2.0 * PI * 1.33 * t)
                ir.add((39_150.0 + 76.0 * heart).roundToInt())
                red.add((40_900.0 + 82.0 * heart).roundToInt())
            }
            looseState = looseEngine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt and 0xFF,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                ),
            )
        }
        assertTrue(looseState.isArtifact)
        assertTrue(looseState.isLowPerfusion)
        assertEquals(0, looseState.cleanWindowCount)
        assertNull(looseState.medianSpo2Percent)

        // Firm thumb-pinch capture profile: IR PI ~0.55%, R ~0.75 -> accepted cleanly
        val firmEngine = RawSpo2DspEngine(sampleRateHz = 100.0, calibrationOffsetPercent = 5.5)
        var firmState = firmEngine.snapshot()
        for (pkt in 0 until 50) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / 100.0
                val heart = sin(2.0 * PI * 1.33 * t)
                ir.add((43_150.0 + 340.0 * heart).roundToInt())
                red.add((43_550.0 + 257.0 * heart).roundToInt())
            }
            firmState = firmEngine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt and 0xFF,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                ),
            )
        }
        assertFalse(firmState.isArtifact)
        assertFalse(firmState.isLowPerfusion)
        assertTrue(firmState.cleanWindowCount >= 4)
        assertEquals(0.75, firmState.medianRatioR!!, 0.03)
        assertEquals(97.8, firmState.medianSpo2Percent!!, 0.8)

        // Comfortable snug contact (~0.22% IR PI, R ~0.75): passes cleanly with no low-perfusion warning
        val moderateEngine = RawSpo2DspEngine(sampleRateHz = 100.0, calibrationOffsetPercent = 5.5)
        var moderateState = moderateEngine.snapshot()
        for (pkt in 0 until 50) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / 100.0
                val heart = sin(2.0 * PI * 1.33 * t)
                ir.add((40_000.0 + 125.0 * heart).roundToInt()) // RMS PI ~0.22%
                red.add((40_000.0 + 94.0 * heart).roundToInt())  // R ~0.75
            }
            moderateState = moderateEngine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt and 0xFF,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                ),
            )
        }
        assertFalse(moderateState.isArtifact)
        assertFalse(moderateState.isLowPerfusion)
        assertTrue((moderateState.irPiPercent ?: 0.0) in 0.20..0.25)
        assertTrue(moderateState.cleanWindowCount >= 4)
    }

    @Test
    fun `100Hz Red+IR stream yields accurate Ratio R and SpO2`() {
        val engine = RawSpo2DspEngine(sampleRateHz = 100.0)
        val fs = 100.0
        val dcIr = 36_687.0
        val dcRed = 36_303.0
        val cardiacIr = 220.0
        val targetR = 0.55
        val cardiacRed = targetR * (cardiacIr / dcIr) * dcRed
        val samplesPerPacket = 21
        val packets = 50 // ~10.5 s @ 100 Hz
        var state = engine.snapshot()
        for (pkt in 0 until packets) {
            val ir = ArrayList<Int>(samplesPerPacket)
            val red = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val heart = sin(2.0 * PI * 1.25 * t)
                ir.add((dcIr + cardiacIr * heart).roundToInt())
                red.add((dcRed + cardiacRed * heart).roundToInt())
            }
            state = engine.ingest(
                RingDecodedEvent.MulPpgWaveform(
                    sampleType = 0x06,
                    seq = pkt and 0xFF,
                    green = emptyList(),
                    ir = ir,
                    red = red,
                    _timestamp = Instant.EPOCH,
                ),
            )
        }
        assertEquals(100.0, engine.sampleRateHz, 0.01)
        assertNotNull(state.medianRatioR)
        assertEquals(targetR, state.medianRatioR!!, 0.03)
        assertNotNull(state.medianSpo2Percent)
        assertEquals(RawSpo2DspEngine.ratioToSpo2(targetR), state.medianSpo2Percent!!, 1.0)
    }
}
