package com.pulseloop.ring

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class PpgDspEngineTest {

    @Test
    fun `captured worn 32s 06 0f stream masks 19 to 32s artifact and matches Python HR and HRV`() {
        val decoder = YCBTDecoder()
        val engine = PpgDspEngine()

        var latestState: PpgDspEngine.PpgDspState? = null
        for (hex in CAPTURED_WORN_060F_FRAMES) {
            val frame = YCBTFrame.validating(hexToBytes(hex))
            assertNotNull("Frame CRC/length should be valid", frame)
            val waveform = decoder.decode(frame!!).single() as RingDecodedEvent.MulPpgWaveform
            latestState = engine.ingest(waveform)
        }
        val state = engine.flush()

        assertNotNull(latestState)
        assertEquals(0, state.segmentId) // seq 0..38 had zero dropped packets
        assertEquals(819L, state.sampleCount)

        // SQI windows: 1.52..22.48s are clean (>= 0.96), while 19.52..32.72s drop below 0.85
        val cleanWindows = state.sqiWindows.filter { !it.isArtifact }
        val artifactWindows = state.artifactWindows
        assertTrue("Expected clean SQI windows before 19s", cleanWindows.isNotEmpty())
        assertTrue("All clean windows should exceed 0.95", cleanWindows.all { it.sqi >= 0.95 })
        assertTrue("Expected artifact windows covering 19.52..32.72s", artifactWindows.size >= 10)
        assertTrue(artifactWindows.first().startTimeSec in 19.0..20.0)
        assertTrue(artifactWindows.last().endTimeSec >= 32.0)
        assertTrue("Minimum SQI should capture severe decorrelation", artifactWindows.minOf { it.sqi } < 0.25)

        // All accepted beats must fall strictly before motion onset (~22.5s; 18.52..22.48s SQI >= 0.96,
        // while 22.5..32.72s is completely masked as artifact).
        assertTrue(
            "Expected 26..29 clean IBIs before motion onset (got ${state.totalBeats})",
            state.totalBeats in 26..29,
        )
        assertTrue(state.validBeats.all { it.peakTimeSec < 22.5 })

        val meanHr = state.meanHrBpm!!
        val meanIbi = state.meanIbiMs!!
        val sdnn = state.sdnnMs!!
        val rmssd = state.rmssdMs!!
        val pnn50 = state.pnn50Percent!!
        val coverage = state.cleanWindowCoverage!!

        // Python causal SOS reference: HR = 84.9 BPM, SDNN = 47.3 ms, RMSSD = 30.7 ms
        assertEquals(84.9, meanHr, 0.8)
        assertEquals(60_000.0 / meanHr, meanIbi, 15.0)
        assertEquals(47.3, sdnn, 3.0)
        assertEquals(30.7, rmssd, 2.5)
        assertTrue("Expected pNN50 in 0..100 (got $pnn50)", pnn50 in 0.0..100.0)
        assertEquals(state.sqiWindows.size, state.totalSqiWindowCount)
        assertEquals(cleanWindows.size, state.cleanSqiWindowCount)
        assertEquals(cleanWindows.size.toDouble() / state.sqiWindows.size, coverage, 1e-9)
    }

    @Test
    fun `packet seq gap splits segment resets filter and prevents cross gap IBI`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val bpm = 75.0 // IBI = 800 ms
        val freqHz = bpm / 60.0
        val samplesPerPacket = 21

        fun makePacket(packetIdx: Int): Pair<List<Int>, List<Int>> {
            val g = ArrayList<Int>(samplesPerPacket)
            val ir = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (packetIdx * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * freqHz * t)
                g.add((38_800.0 + 300.0 * wave).roundToInt())
                ir.add((36_800.0 + 120.0 * wave).roundToInt())
            }
            return g to ir
        }

        // Stream seq 0..9 (8.4 s clean), drop seq 10..11, resume seq 12..21 (wrap-safe 8-bit seq)
        for (seq in 0..9) {
            val (g, ir) = makePacket(seq)
            engine.ingest(seq = seq, green = g, ir = ir)
        }
        val beforeGap = engine.currentState()
        assertEquals(0, beforeGap.segmentId)

        for (seq in 12..21) {
            val (g, ir) = makePacket(seq)
            engine.ingest(seq = seq, green = g, ir = ir)
        }
        val state = engine.flush()

        assertEquals(1, state.segmentId)
        assertEquals(22L * samplesPerPacket, state.sampleCount)
        assertTrue(state.validBeats.any { it.segmentId == 0 })
        assertTrue(state.validBeats.any { it.segmentId == 1 })
        // Every IBI must stay near 800 ms — no ~2.5s cross-gap IBI emitted
        assertTrue(state.validBeats.all { it.ibiMs in 750.0..850.0 })
        assertEquals(75.0, state.meanHrBpm!!, 1.0)
    }

    @Test
    fun `outlier IBI greater than 20 percent is rejected without poisoning subsequent beats`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val samplesPerPacket = 21

        // Build ~14 s of 75 BPM (800 ms; crests at 0.2, 1.0, 1.8, 2.6, 3.4, 4.2, 5.0, 5.8...).
        // Inject correlated extra pulse crests:
        //  1) Startup outlier near t=2.24s (between 1.8s and 2.6s -> ~440 ms early IBI at start of stream)
        //  2) Mid-stream outlier near t=6.20s (between 5.8s and 6.6s -> ~400 ms split IBI)
        val totalPackets = 17
        val allG = ArrayList<Int>(totalPackets * samplesPerPacket)
        val allIr = ArrayList<Int>(totalPackets * samplesPerPacket)
        for (i in 0 until totalPackets * samplesPerPacket) {
            val t = i / fs
            val base = sin(2.0 * PI * 1.25 * t)
            var g = 38_800.0 + 250.0 * base
            var ir = 36_800.0 + 100.0 * base
            // Halfway between 1.8s (idx 45) and 2.6s (idx 65) -> idx 56 (2.24s)
            if (i in 54..58) {
                val bump = 550.0 * (1.0 - kotlin.math.abs(i - 56) / 3.0)
                g += bump
                ir += bump * 0.4
            }
            // Halfway between 5.8s (idx 145) and 6.6s (idx 165) -> idx 155 (6.20s)
            if (i in 153..157) {
                val bump = 550.0 * (1.0 - kotlin.math.abs(i - 155) / 3.0)
                g += bump
                ir += bump * 0.4
            }
            allG.add(g.roundToInt())
            allIr.add(ir.roundToInt())
        }

        for (p in 0 until totalPackets) {
            val from = p * samplesPerPacket
            val to = from + samplesPerPacket
            engine.ingest(seq = p, green = allG.subList(from, to), ir = allIr.subList(from, to))
        }
        val state = engine.flush()

        assertTrue("Outlier jumps > 20% should have been rejected", state.rejectedIbisMs.size >= 2)
        assertTrue("Subsequent normal beats must survive", state.totalBeats >= 8)
        assertTrue("Accepted beats stay within normal 75 BPM band", state.validBeats.all { it.ibiMs in 680.0..920.0 })
    }

    @Test
    fun `long continuous stream bounds internal buffers and exposes latest 125 green waveform points`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val samplesPerPacket = 21
        val freqHz = 72.0 / 60.0 // 72 BPM -> 833.3 ms IBI

        // Simulate 500 packets = 10,500 samples (~7 minutes @ 25 Hz)
        for (pkt in 0 until 500) {
            val g = ArrayList<Int>(samplesPerPacket)
            val ir = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * freqHz * t)
                g.add((39_000.0 + 320.0 * wave).roundToInt())
                ir.add((36_500.0 + 130.0 * wave).roundToInt())
            }
            engine.ingest(seq = pkt and 0xFF, green = g, ir = ir)
        }
        val state = engine.currentState()

        assertEquals(10_500L, state.sampleCount)
        assertEquals(125, state.recentWaveform.size)
        assertTrue(state.recentWaveform.all { it.isFinite() })
        assertTrue("Expected > 400 total beats over 7 minutes", state.totalBeats > 400)
        assertTrue(
            "segSamples must remain bounded (was ${engine.debugSegSamplesSize})",
            engine.debugSegSamplesSize <= PpgDspEngine.DEFAULT_MAX_SEG_SAMPLES + 32,
        )
        assertTrue(
            "pendingRunIbis must remain bounded (was ${engine.debugPendingRunIbisSize})",
            engine.debugPendingRunIbisSize <= 16,
        )
        assertTrue(state.validBeats.size <= PpgDspEngine.DEFAULT_MAX_RETAINED_BEATS)
        assertTrue(state.sqiWindows.size <= PpgDspEngine.DEFAULT_MAX_RETAINED_SQI_WINDOWS)
        assertEquals(72.0, state.meanHrBpm!!, 1.0)
        assertTrue(state.sqi!! >= 0.99)
    }

    @Test
    fun `60s continuous stream across multiple sliding window trims emits beats continuously without stalling`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val samplesPerPacket = 21
        val freqHz = 75.0 / 60.0 // 75 BPM -> 800 ms IBI
        val totalPackets = 72 // 1,512 samples = 60.48 s -> triggers >5 segSamples trims

        var beatsAt10s = 0
        var beatsAt30s = 0
        var beatsAt60s = 0

        for (pkt in 0 until totalPackets) {
            val g = ArrayList<Int>(samplesPerPacket)
            val ir = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * freqHz * t)
                g.add((38_800.0 + 300.0 * wave).roundToInt())
                ir.add((36_200.0 + 120.0 * wave).roundToInt())
            }
            val live = engine.ingest(seq = pkt and 0xFF, green = g, ir = ir)
            val sec = live.sampleCount / fs
            if (sec >= 10.0 && beatsAt10s == 0) beatsAt10s = live.totalBeats
            if (sec >= 30.0 && beatsAt30s == 0) beatsAt30s = live.totalBeats
            if (pkt == totalPackets - 1) beatsAt60s = live.totalBeats
        }

        val state = engine.currentState()
        assertEquals(1_512L, state.sampleCount)
        assertTrue("Expected beats already emitting by 10s (got $beatsAt10s)", beatsAt10s >= 6)
        assertTrue("Expected continuous growth to 30s (10s=$beatsAt10s, 30s=$beatsAt30s)", beatsAt30s >= beatsAt10s + 20)
        assertTrue("Expected continuous growth to 60s (30s=$beatsAt30s, 60s=$beatsAt60s)", beatsAt60s >= beatsAt30s + 30)
        assertTrue("Latest beat during streaming should track within ~3.5s of now (was ${state.latestBeat?.peakTimeSec})", (state.latestBeat?.peakTimeSec ?: 0.0) >= 56.5)
        assertEquals(75.0, state.meanHrBpm!!, 1.0)
        assertTrue(engine.debugSegSamplesSize <= PpgDspEngine.DEFAULT_MAX_SEG_SAMPLES + 32)

        val flushed = engine.flush()
        assertTrue("Flushed latest beat should reach ~59s (was ${flushed.latestBeat?.peakTimeSec})", (flushed.latestBeat?.peakTimeSec ?: 0.0) >= 58.5)
    }

    @Test
    fun `high amplitude in-phase motion with high SQI does not poison subsequent still beat detection`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val samplesPerPacket = 21
        val totalPackets = 24 // 504 samples = 20.16 s

        // 0..7.5s: Huge in-phase motion burst (amp = 6,000, ~1.5 Hz) where Green & IR remain
        // strongly correlated (SQI >= 0.85), simulating ring settling / big in-phase swing.
        // 7.5..20.16s: Quiet wearing at 75 BPM (amp = 220, SQI >= 0.99).
        for (pkt in 0 until totalPackets) {
            val g = ArrayList<Int>(samplesPerPacket)
            val ir = ArrayList<Int>(samplesPerPacket)
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                if (t < 7.5) {
                    val burst = sin(2.0 * PI * 1.45 * t)
                    g.add((38_800.0 + 6_000.0 * burst).roundToInt())
                    ir.add((36_200.0 + 2_400.0 * burst).roundToInt())
                } else {
                    val pulse = sin(2.0 * PI * 1.25 * t) // 75 BPM
                    g.add((38_800.0 + 220.0 * pulse).roundToInt())
                    ir.add((36_200.0 + 90.0 * pulse).roundToInt())
                }
            }
            engine.ingest(seq = pkt and 0xFF, green = g, ir = ir)
        }

        val state = engine.currentState()
        assertTrue("SQI should remain >= 0.98 in stillness", (state.sqi ?: 0.0) >= 0.98)
        val stillBeats = state.validBeats.filter { it.peakTimeSec >= 8.5 }
        assertTrue(
            "Peak detection must recover immediately after high-amplitude in-phase burst (stillBeats=${stillBeats.size})",
            stillBeats.size >= 9,
        )
        assertTrue(
            "Should already detect a beat within 2s after stillness starts (earliest=${stillBeats.firstOrNull()?.peakTimeSec})",
            stillBeats.first().peakTimeSec <= 10.0,
        )
        val meanStillHr = stillBeats.map { it.hrBpm }.average()
        assertEquals(75.0, meanStillHr, 1.5)
    }

    @Test
    fun `computeHrvMetrics computes pNN50 strictly above 50ms and excludes cross segment and cross run breaks`() {
        fun beat(seg: Int, run: Int, idx: Long, ibiMs: Double) = PpgDspEngine.BeatOutput(
            segmentId = seg,
            runId = run,
            peakSampleIndex = idx,
            peakTimeSec = idx / 25.0,
            ibiMs = ibiMs,
            hrBpm = 60_000.0 / ibiMs,
        )

        // Within same segment & run: diffs are +50.0 (not > 50), -60.0 (> 50), +50.1 (> 50) -> 2 / 3 = 66.667%
        val continuous = listOf(
            beat(0, 0, 10, 800.0),
            beat(0, 0, 30, 850.0),
            beat(0, 0, 50, 790.0),
            beat(0, 0, 70, 840.1),
        )
        val continuousMetrics = PpgDspEngine.computeHrvMetrics(continuous)
        assertEquals((800.0 + 850.0 + 790.0 + 840.1) / 4.0, continuousMetrics.meanIbiMs!!, 1e-6)
        assertEquals(200.0 / 3.0, continuousMetrics.pnn50Percent!!, 1e-6)
        assertNotNull(continuousMetrics.rmssdMs)

        // Across segmentId break: 800 -> 820 (seg 0, diff 20) and 1000 -> 1020 (seg 1, diff 20).
        // The 180 ms jump across seg 0 -> seg 1 must NOT be treated as consecutive.
        val acrossSegment = listOf(
            beat(0, 0, 10, 800.0),
            beat(0, 0, 30, 820.0),
            beat(1, 1, 80, 1000.0),
            beat(1, 1, 105, 1020.0),
        )
        val segMetrics = PpgDspEngine.computeHrvMetrics(acrossSegment)
        assertEquals(910.0, segMetrics.meanIbiMs!!, 1e-6)
        assertEquals(20.0, segMetrics.rmssdMs!!, 1e-6)
        assertEquals(0.0, segMetrics.pnn50Percent!!, 1e-6)

        // Across runId break (same segmentId, artifact gap): 800 -> 810 (run 0) and 950 -> 960 (run 1).
        val acrossRun = listOf(
            beat(0, 0, 10, 800.0),
            beat(0, 0, 30, 810.0),
            beat(0, 1, 80, 950.0),
            beat(0, 1, 105, 960.0),
        )
        val runMetrics = PpgDspEngine.computeHrvMetrics(acrossRun)
        assertEquals(880.0, runMetrics.meanIbiMs!!, 1e-6)
        assertEquals(10.0, runMetrics.rmssdMs!!, 1e-6)
        assertEquals(0.0, runMetrics.pnn50Percent!!, 1e-6)

        // Single beat per run -> zero consecutive pairs -> rmssd & pnn50 must be null, meanIbi & sdnn non-null.
        val allIsolated = listOf(
            beat(0, 0, 10, 800.0),
            beat(0, 1, 50, 900.0),
            beat(1, 2, 90, 850.0),
        )
        val isolatedMetrics = PpgDspEngine.computeHrvMetrics(allIsolated)
        assertEquals(850.0, isolatedMetrics.meanIbiMs!!, 1e-6)
        assertNotNull(isolatedMetrics.sdnnMs)
        assertNull(isolatedMetrics.rmssdMs)
        assertNull(isolatedMetrics.pnn50Percent)
    }

    @Test
    fun `cleanWindowCoverage tracks ratio of clean SQI windows and resets cleanly`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val samplesPerPacket = 21

        // 12 packets (~10 s) clean in-phase 75 BPM, then 6 packets (~5 s) anti-phase artifact (SQI ~ -1)
        for (pkt in 0 until 18) {
            val g = ArrayList<Int>(samplesPerPacket)
            val ir = ArrayList<Int>(samplesPerPacket)
            val isArtifactPart = pkt >= 12
            for (k in 0 until samplesPerPacket) {
                val t = (pkt * samplesPerPacket + k) / fs
                val wave = sin(2.0 * PI * 1.25 * t)
                g.add((38_800.0 + 300.0 * wave).roundToInt())
                ir.add((36_200.0 + (if (isArtifactPart) -120.0 else 120.0) * wave).roundToInt())
            }
            engine.ingest(seq = pkt, green = g, ir = ir)
        }
        val state = engine.flush()

        assertTrue("Expected total SQI windows > 0", state.totalSqiWindowCount >= 8)
        assertTrue("Expected some clean windows", state.cleanSqiWindowCount > 0)
        assertTrue("Expected some artifact windows", state.cleanSqiWindowCount < state.totalSqiWindowCount)
        assertEquals(
            state.cleanSqiWindowCount.toDouble() / state.totalSqiWindowCount.toDouble(),
            state.cleanWindowCoverage!!,
            1e-9,
        )
        assertEquals(800.0, state.meanIbiMs!!, 15.0)
        assertNotNull(state.pnn50Percent)

        engine.reset()
        val afterReset = engine.currentState()
        assertEquals(0, afterReset.totalSqiWindowCount)
        assertEquals(0, afterReset.cleanSqiWindowCount)
        assertNull(afterReset.cleanWindowCoverage)
        assertNull(afterReset.meanIbiMs)
        assertNull(afterReset.pnn50Percent)
        assertNull(afterReset.respiratoryRateBrpm)
    }

    @Test
    fun `respiratory rate extracts 15 brpm from RSA-modulated IBI stream`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val fResp = 0.25 // 15.0 breaths/min
        val totalSamples = 25 * 35 // 35 s
        val green = IntArray(totalSamples)
        val ir = IntArray(totalSamples)

        // Phase-modulated cardiac wave: instantaneous HR = 72 + 6*sin(2*pi*0.25*t) bpm (RSA only, flat DC)
        var phase = 0.0
        for (n in 0 until totalSamples) {
            val t = n / fs
            val fHr = (72.0 + 6.0 * sin(2.0 * PI * fResp * t)) / 60.0
            phase += 2.0 * PI * fHr / fs
            val pulse = 450.0 * sin(phase)
            green[n] = (38_000.0 + pulse).roundToInt()
            ir[n] = (36_500.0 + 0.35 * pulse).roundToInt()
        }

        var seq = 0
        var idx = 0
        while (idx < totalSamples) {
            val end = minOf(idx + 21, totalSamples)
            engine.ingest(
                seq = seq++ and 0xFF,
                green = green.slice(idx until end),
                ir = ir.slice(idx until end),
            )
            idx = end
        }
        val state = engine.flush()
        assertNotNull("Expected respiratory rate from 35s RSA stream", state.respiratoryRateBrpm)
        assertEquals(15.0, state.respiratoryRateBrpm!!, 1.5)
    }

    @Test
    fun `respiratory rate fuses 18 brpm from combined RSA and RIIV IR baseline modulation`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val fResp = 0.30 // 18.0 breaths/min
        val totalSamples = 25 * 32 // 32 s
        val green = IntArray(totalSamples)
        val ir = IntArray(totalSamples)

        var phase = 0.0
        for (n in 0 until totalSamples) {
            val t = n / fs
            val fHr = (84.0 + 5.0 * sin(2.0 * PI * fResp * t)) / 60.0
            phase += 2.0 * PI * fHr / fs
            val pulse = 400.0 * sin(phase)
            val riiv = 45.0 * sin(2.0 * PI * fResp * t)
            green[n] = (38_000.0 + pulse).roundToInt()
            ir[n] = (36_500.0 + 0.35 * pulse + riiv).roundToInt()
        }

        var seq = 0
        var idx = 0
        while (idx < totalSamples) {
            val end = minOf(idx + 21, totalSamples)
            engine.ingest(
                seq = seq++ and 0xFF,
                green = green.slice(idx until end),
                ir = ir.slice(idx until end),
            )
            idx = end
        }
        val state = engine.flush()
        assertNotNull("Expected fused respiratory rate", state.respiratoryRateBrpm)
        assertEquals(18.0, state.respiratoryRateBrpm!!, 1.2)
    }

    @Test
    fun `respiratory rate stays null on unmodulated constant-HR constant-DC PPG`() {
        val engine = PpgDspEngine()
        val fs = 25.0
        val totalSamples = 25 * 26 // 26 s
        val green = IntArray(totalSamples)
        val ir = IntArray(totalSamples)

        for (n in 0 until totalSamples) {
            val t = n / fs
            val pulse = 400.0 * sin(2.0 * PI * 1.25 * t) // strictly constant 75 bpm, flat DC
            green[n] = (38_000.0 + pulse).roundToInt()
            ir[n] = (36_500.0 + 0.35 * pulse).roundToInt()
        }

        var seq = 0
        var idx = 0
        while (idx < totalSamples) {
            val end = minOf(idx + 21, totalSamples)
            engine.ingest(
                seq = seq++ and 0xFF,
                green = green.slice(idx until end),
                ir = ir.slice(idx until end),
            )
            idx = end
        }
        val state = engine.flush()
        assertNull("Unmodulated constant PPG should not fabricate a respiratory rate", state.respiratoryRateBrpm)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        require(clean.length % 2 == 0)
        return clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    companion object {
        // 39 consecutive 06 0f frames (seq 0x00..0x26, 819 Green+IR pairs @ 25 Hz) captured live from Smart Ring 9676.
        private val CAPTURED_WORN_060F_FRAMES = listOf(
            "060fb000050052960000ba8f000019970000c48f000031970000c58f00003d970000c68f000054970000c88f00004d970000c78f00004f970000ce8f000079970000d78f0000b2970000de8f0000e3970000de8f000003980000d68f000030980000db8f000066980000ec8f000098980000f58f0000ba980000f38f0000ca980000e78f00005a980000d38f000092970000cc8f000050970000ce8f000065970000d68f000074970000ce8f00002e60",
            "060fb00005017d970000c68f00009a970000cb8f00009e970000d48f0000a0970000da8f0000bd970000db8f0000e1970000d58f000014980000d68f00004b980000e08f00007d980000ea8f0000a2980000ed8f0000c7980000ee8f0000f4980000f48f0000dc980000ed8f00001f980000d68f0000a8970000ce8f0000a8970000d18f0000c4970000d18f0000d2970000d48f0000f4970000d88f0000fd970000db8f0000f4970000d78f0000d978",
            "060fb000050205980000da8f00003a980000e28f00006f980000e48f0000a1980000e58f0000cd980000eb8f0000f3980000ed8f00001a990000ef8f000047990000f98f00003f990000f68f000091980000e18f0000ff970000d38f0000eb970000d08f0000f9970000d28f0000f6970000d68f000008980000da8f000010980000d98f00000a980000db8f00001e980000e38f000046980000e78f000072980000eb8f0000a3980000f28f0000fd64",
            "060fb0000503c9980000f28f0000e5980000f28f000001990000ef8f00001e990000f18f000040990000f18f00004f990000f48f0000ae980000e18f0000f2970000d18f0000bc970000d08f0000c1970000d18f0000b7970000d48f0000b9970000d48f0000c3970000d38f0000b4970000d38f0000b2970000d18f0000c9970000d08f0000ee970000d78f000016980000d98f000041980000dc8f000061980000e08f00007f980000e28f000029d9",
            "060fb000050497980000e48f0000b6980000e48f0000d5980000e98f000098980000dc8f0000ab970000c08f000025970000b78f000013970000b58f00000d970000b68f0000fe960000b28f00000d970000b78f000005970000b88f0000ed960000b38f0000f5960000b18f000017970000b58f00003c970000b88f000060970000bb8f000083970000bc8f00009b970000be8f0000b4970000bf8f0000d2970000c18f0000e8970000c38f00006f48",
            "060fb000050575970000b78f000095960000a38f000045960000a18f00004e960000a08f00004a9600009e8f0000499600009f8f000064960000a08f0000599600009f8f000056960000a18f00007b960000a98f0000a3960000ac8f0000d1960000b08f0000f9960000b18f00001e970000af8f00003e970000b28f000062970000b98f000087970000bc8f0000ad970000bf8f000051970000b08f00006b9600009d8f000011960000998f0000dfe6",
            "060fb0000506179600009c8f00001c960000998f000018960000998f000037960000988f0000369600009a8f000034960000998f0000509600009d8f000085960000a58f0000ba960000b08f0000f1960000b18f000019970000b38f00003e970000b48f000064970000b58f000089970000b98f0000b2970000bc8f0000d2970000c18f00004d970000ad8f0000899600009d8f00005b960000958f0000719600009c8f00007d9600009e8f0000a204",
            "060fb0000507889600009a8f0000a09600009b8f0000a0960000998f0000ab9600009a8f0000d6960000a38f000008970000aa8f00003c970000ad8f00006c970000ad8f000096970000b28f0000c0970000b48f0000e4970000bb8f00000b980000b88f00002f980000ba8f000016980000b48f000055970000a18f0000e2960000988f0000e0960000978f0000f3960000978f0000f7960000978f000015970000a08f00001e970000a18f0000badf",
            "060fb0000508179700009f8f00002a9700009d8f000052970000a58f00008a970000ab8f0000ba970000b38f0000e9970000b38f00000b980000b38f00002e980000b98f000050980000bf8f00006d980000c28f0000f1970000ad8f0000439700009b8f00001a970000998f00002a9700009b8f000031970000a28f000041970000ae8f00005d970000ae8f000053970000a78f000051970000a38f00006d970000a88f00009a970000ac8f0000e30c",
            "060fb0000509c7970000b28f0000f5970000b48f000017980000b98f000040980000ba8f000067980000be8f00008f980000c48f00006d980000bf8f0000aa970000aa8f00003c970000a58f000037970000a68f00003e970000a58f000034970000a08f00004a970000a08f00004c970000a08f000047970000a08f000059970000a38f000080970000a98f0000b1970000ab8f0000d3970000ad8f0000ed970000af8f000016980000b98f0000f214",
            "060fb000050a37980000b48f000054980000b78f00003e980000af8f00008d970000a38f0000109700009e8f0000099700009f8f00001b9700009f8f00001f970000a28f00003d970000a88f000046970000a88f000032970000a48f000037970000a18f00005c970000a68f00008a970000ae8f0000b7970000b08f0000dc970000af8f00000b980000b88f000037980000bd8f000049980000bc8f0000bf970000a78f0000f9960000968f0000724c",
            "060fb000050bc1960000968f0000cc9600009b8f0000d89600009d8f0000e9960000a08f000001970000a18f0000f7960000a28f0000ee960000a08f00000a970000a58f000036970000a68f000066970000a88f00008f970000ae8f0000b9970000b48f0000e1970000b88f0000e9970000b78f00003c970000a38f00008f960000968f000075960000958f0000909600009b8f00009a9600009a8f0000b59600009c8f0000c9960000a08f00007770",
            "060fb000050cbe9600009d8f0000c19600009f8f0000e7960000a38f000018970000aa8f00004a970000ac8f00007d970000b18f0000ad970000b78f0000ce970000b88f00006e970000ac8f0000a2960000988f00005c960000918f000075960000928f00008d960000928f0000a69600009c8f0000d49600009f8f0000cf9600009f8f0000d49600009d8f0000ef960000a18f000021970000a68f000054970000a88f000086970000ac8f000001ed",
            "060fb000050db8970000b18f0000e4970000b48f0000e1970000b28f0000249700009c8f00008f960000908f0000879600008f8f0000a3960000948f0000b3960000978f0000d59600009b8f0000e4960000978f0000de960000968f0000e9960000988f0000129700009c8f000042970000a48f000071970000a28f00009d970000ad8f0000cb970000b08f0000f0970000b18f000005980000b18f000078970000a38f0000b9960000918f00007547",
            "060fb000050e8f9600008d8f0000a79600008e8f0000b59600008e8f0000cb960000948f0000e5960000978f0000e5960000958f0000ec960000988f0000129700009b8f0000469700009f8f000079970000a38f0000ac970000aa8f0000d8970000ae8f000002980000ae8f000029980000b28f000053980000b48f000051980000b48f00009f9700009f8f000009970000938f0000f9960000928f000011970000968f00001c970000958f0000ee90",
            "060fb000050f339700009c8f0000429700009a8f00003f970000998f0000499700009b8f000076970000a08f0000a8970000a28f0000da970000a98f000009980000ae8f000036980000ae8f00005c980000b28f00007f980000b88f0000aa980000b98f0000cf980000bb8f000094980000b38f0000c99700009d8f00006e970000988f000076970000998f0000869700009f8f0000929700009f8f0000ab970000a08f0000a39700009d8f00005709",
            "060fb0000510a09700009e8f0000b79700009f8f0000e0970000a38f00000d980000a88f00003c980000ad8f000066980000b18f00008d980000b28f0000aa980000b68f0000cb980000b98f0000ed980000b78f000015990000be8f000024990000bb8f00008d980000ab8f0000de9700009a8f0000b89700009d8f0000d19700009d8f0000dc9700009d8f0000ec9700009f8f0000f3970000a18f0000e0970000a28f0000e3970000a28f0000cd86",
            "060fb000051102980000a38f00002c980000aa8f000054980000ad8f00007f980000b08f0000a3980000b48f0000c4980000b68f0000e3980000b98f000000990000bb8f000026990000bf8f000020990000bf8f00007c980000a88f0000dc970000a08f0000c49700009d8f0000d09700009f8f0000d4970000a08f0000e2970000a48f0000e1970000a68f0000cb970000a38f0000ca970000a28f0000e7970000a58f000010980000aa8f00006dd9",
            "060fb000051237980000b18f00005c980000b18f000080980000b68f00009f980000bb8f0000b7980000bc8f0000d6980000c28f0000f5980000c18f0000e7980000bd8f000028980000a88f0000919700009b8f0000779700009c8f000086970000a08f000088970000a48f000090970000a38f00008e970000a38f000077970000a08f000077970000a38f000094970000a58f0000bf970000a98f0000e7970000ad8f00000e980000b28f0000bbcd",
            "060fb00005132d980000b58f00004c980000b78f000067980000b58f000085980000bb8f0000a2980000bb8f000054980000b08f00007b9700009c8f00000f970000918f00000d970000938f000018970000968f000015970000948f000025970000998f00000f970000968f0000f2960000938f0000fc960000928f00001b970000998f00003f9700009c8f000063970000a08f000084970000a28f00009c970000a38f0000b1970000a38f000038c1",
            "060fb0000514cb970000a48f0000ea970000aa8f0000c8970000a18f0000ed9600008a8f0000509600007c8f0000419600007e8f000054960000828f0000589600007e8f000065960000848f00005e960000818f0000429600007f8f000047960000818f00006d960000848f00009a9600008a8f0000c59600008d8f0000ed960000908f00000b970000908f00002a970000958f000045970000978f0000679700009c8f000052970000988f0000cabd",
            "060fb0000515829600007c8f0000ed950000718f0000e6950000738f0000ff950000758f000007960000788f000021960000798f00002a960000788f000020960000778f0000319600007b8f00005a9600007b8f00008f960000838f0000c49600008b8f0000f3960000908f00001f970000918f000043970000928f00006b970000988f0000959700009b8f0000b59700009c8f00003f970000898f000087960000798f000064960000798f0000759c",
            "060fb00005167f9600007e8f000096960000808f0000ac960000828f0000cd960000858f0000cd960000858f0000d9960000838f0000019700008b8f0000379700008c8f00006f970000958f0000a29700009c8f0000d7970000a08f0000029800009d8f00002c980000a28f000056980000a78f000085980000ab8f00006f980000a48f0000cc970000918f00006f9700008a8f00007a9700008e8f0000979700008f8f0000a8970000928f000001b4",
            "060fb0000517c8970000968f0000d1970000968f0000cc970000968f0000e9970000978f0000129800009c8f0000459800009f8f000074980000a58f00009d980000a98f0000c3980000a98f0000e8980000ae8f00000f990000b18f000033990000b28f0000e9980000a48f00004c980000988f000017980000958f000027980000978f0000319800009d8f00003a9800009b8f00004f980000a28f00004f980000a08f00004e980000a08f00003b9e",
            "060fb000051867980000a38f00008d980000a58f0000b3980000a98f0000da980000ac8f0000f9980000ad8f000018990000b28f000037990000b58f000053990000b88f000040990000b48f0000a2980000a38f0000339800009a8f0000219800009c8f0000259800009f8f00001a9800009d8f000024980000a18f00002a980000a18f00001c9800009f8f000023980000a28f00003d980000a88f00005d980000a78f000082980000a98f00002c75",
            "060fb0000519a1980000b08f0000be980000b38f0000d3980000b28f0000ec980000b78f000006990000b98f00001b990000ba8f0000d5980000ab8f0000139800009d8f0000b1970000998f00009b9700009b8f000086970000968f00006f970000938f000073970000958f000068970000918f0000569700008d8f00005f970000928f000079970000958f00009f9700009b8f0000bf9700009f8f0000d99700009c8f0000ec9700009d8f00004301",
            "060fb000051a06980000a48f000022980000a48f000032980000a18f000046980000a38f0000f69700009b8f000021970000848f0000bf9600007b8f0000b39600007b8f0000a99600007d8f0000a09600007e8f0000aa9600007e8f00009f9600007e8f0000919600007c8f0000a8960000808f0000ca960000848f0000f2960000878f00001a9700008c8f00003c9700008d8f00005a970000928f000078970000928f000095970000988f000006a0",
            "060fb000051bb9970000998f0000899700008f8f0000c79600007d8f00005b960000768f0000599600007b8f0000639600007b8f0000649600007e8f000089960000888f0000a6960000a38f0000b4960000a18f0000d3960000aa8f000016970000c38f00006a970000d88f0000b4970000e78f0000fa970000f38f00002c980000e98f00004a980000d58f000047980000c58f000043980000b38f000039980000a88f000043980000a18f0000d349",
            "060fb000051c3d980000978f00008f970000748f0000c99600004f8f000082960000338f0000699600001b8f00003f960000008f00002b960000028f00003e9600001b8f00005f9600003d8f0000909600005c8f0000dc960000818f000047970000b18f0000cf970000e08f000051980000f18f0000b59800000990000014990000259000007b99000055900000cf99000076900000029a0000659000005f9a00009b900000d79a0000c79000008102",
            "060fb000051d459b0000d5900000869b0000eb900000249b0000f6900000929a0000e69000006d9a0000eb900000759a0000f8900000789a0000ff900000a09a000047910000d59a00007e910000ec9a0000cc910000139b000031920000559b0000a2920000a69b0000f1920000ed9b0000149300002f9c000026930000689c00002b9300009d9c000030930000c49c000014930000ee9c0000129300001a9d000020930000509d000035930000d1c4",
            "060fb000051e879d00003d930000a49d0000449300002e9d0000419300008c9c0000379300005e9c00002e930000549c000018930000479c0000089300003a9c0000ef920000399c0000dd9200001a9c0000b1920000fc9b000097920000f79b000073920000059c000050920000119c000048920000279c00003d920000319c000020920000329c0000f79100001a9c0000d6910000029c0000d4910000eb9b0000af910000dc9b000093910000aec3",
            "060fb000051fd79b000082910000ae9b000068910000d29a000030910000fe990000079100009d990000e490000064990000c19000001b9900008d900000d39800005190000082980000db8f00005a980000868f000091980000428f0000fb980000268f000078990000328f0000e3990000468f00003e9a00005b8f0000739a00006a8f00005e9b00000f900000549c0000ab900000219d00005c910000b49d0000da910000f19d0000069200007d96",
            "060fb0000520de9d0000cf910000649d000075910000ec9b0000339100005a9a00002091000080990000619100000199000079910000b398000065910000939800006e91000087980000769100005e9800007791000055980000919100006c98000099910000869800008491000082980000669100007c980000599100007d980000529100007b9800004c9100007898000042910000789800003891000079980000309100007b9800002a91000019c5",
            "060fb00005216f9800001a910000e3970000fc900000e8960000d290000069960000be90000052960000b39000003d960000a290000023960000929000001696000085900000ef9500006e900000bb9500005b900000a69500004d900000b195000049900000d39500004c900000fb9500004c9000001f9600004d9000003a9600004f900000539600004e9000006a9600004e9000008d9600004f900000929600004d900000ec95000034900000d3ce",
            "060fb000052234950000219000000b9500001f9000001b95000027900000199500002090000019950000199000002195000015900000089500000f9000000595000011900000269500001390000055950000179000008895000019900000bb95000022900000ed950000259000001196000028900000369600002d9000005b960000339000008a96000032900000a29600002f900000159600001b9000004e950000fe8f00000f950000ff8f0000fb03",
            "060fb00005231d95000000900000229500000090000027950000fd8f00003f950000fe8f00003e950000f98f00003f950000fe8f000063950000049000009d9500000c900000de950000139000001a9600001990000051960000229000008496000026900000b09600002b900000da9600002a900000089700002e9000003e97000035900000069700002b9000005c96000019900000279600001590000044960000169000005e96000013900000ac93",
            "060fb00005246f960000109000009a96000013900000ae96000013900000b796000011900000db9600001890000016970000219000005c97000027900000a09700002e900000e39700003690000025980000419000006398000046900000a09800004b900000c19800004b9000006098000039900000fb9700002e900000fd970000329000002a9800003d9000004c9800003d90000071980000419000009c98000045900000aa9800004990000017f7",
            "060fb0000525c798000049900000f59800004c9000002e9900005290000064990000589000009a9900005f900000d399000068900000089a0000699000003a9a00006d900000419a000068900000dd990000569000007a9900004e900000719900004e90000088990000529000009099000053900000ae99000054900000cc99000055900000d199000057900000dd99000057900000fd99000058900000219a00005a9000004d9a000061900000c113",
            "060fb0000526709a000064900000929a000065900000b69a000064900000d19a000068900000f09a00006b900000ca9a000065900000329a000050900000d199000046900000bc99000046900000b299000047900000a099000048900000a799000049900000a29900004590000084990000449000007b990000429000008a990000479000009b9900004a900000b59900004a900000c89900004c900000d39900004f900000dd9900004c9000001572",
        )
    }

    @Test
    fun `100Hz PPG yields accurate HR and sub-millisecond IBI stability`() {
        val engine = PpgDspEngine(sampleRateHz = 100.0)
        val fs = 100.0
        val hrHz = 72.0 / 60.0 // 1.2 Hz -> 72.0 bpm
        val totalSamples = (16 * fs).toInt()
        val green = ArrayList<Int>(totalSamples)
        val ir = ArrayList<Int>(totalSamples)
        for (n in 0 until totalSamples) {
            val t = n / fs
            val wave = sin(2.0 * PI * hrHz * t)
            green.add((38_500.0 + 400.0 * wave).roundToInt())
            ir.add((36_200.0 + 180.0 * wave).roundToInt())
        }
        var seq = 0
        var idx = 0
        while (idx < totalSamples) {
            val end = minOf(idx + 21, totalSamples)
            engine.ingest(seq++ and 0xFF, green.subList(idx, end), ir.subList(idx, end))
            idx = end
        }
        val state = engine.flush()
        assertEquals(100.0, engine.sampleRateHz, 0.01)
        assertTrue("Expected >= 10 beats at 100 Hz, got ${state.totalBeats}", state.totalBeats >= 10)
        assertNotNull(state.meanHrBpm)
        assertEquals(72.0, state.meanHrBpm!!, 1.0)
        assertNotNull(state.rmssdMs)
        assertTrue("Expected low jitter on constant 100 Hz sine, got RMSSD=${state.rmssdMs}", state.rmssdMs!! < 5.0)
    }
}
