package com.pulseloop.ring

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.exp
import kotlin.math.roundToInt

class PpgVascularDspEngineTest {

    /**
     * Synthesizes a realistic 100 Hz reflective finger PPG wave as a periodic sum of two Gaussians:
     * a systolic forward peak at `t_sys` and a reflected diastolic wave at `t_sys + deltaT`.
     */
    private fun feedSyntheticPulse(
        engine: PpgVascularDspEngine,
        durationSec: Int,
        beatPeriodSec: Double,
        deltaTSec: Double,
        diastolicHeight: Double,
    ): PpgVascularDspEngine.VascularDspState {
        val fs = 100.0
        val total = (durationSec * fs).toInt()
        val green = IntArray(total)
        val ir = IntArray(total)

        for (n in 0 until total) {
            val t = n / fs
            val phase = (t % beatPeriodSec)
            val tSys = 0.16
            val tDia = tSys + deltaTSec
            val s1 = exp(-((phase - tSys) * (phase - tSys)) / (2.0 * 0.055 * 0.055))
            val s2 = diastolicHeight * exp(-((phase - tDia) * (phase - tDia)) / (2.0 * 0.075 * 0.075))
            val pulse = 600.0 * (s1 + s2)
            green[n] = (38_000.0 + pulse).roundToInt()
            ir[n] = (36_500.0 + 0.35 * pulse).roundToInt()
        }

        var seq = 0
        var idx = 0
        while (idx < total) {
            val end = minOf(idx + 21, total)
            engine.ingest(
                seq = seq++ and 0xFF,
                green = green.slice(idx until end),
                ir = ir.slice(idx until end),
            )
            idx = end
        }
        return engine.flush()
    }

    @Test
    fun `elastic 100Hz PPG yields accurate deltaT, SI, RI, and elastic tier`() {
        val engine = PpgVascularDspEngine(userHeightMeters = 1.75, userAgeYears = 35)
        // Beat period 850 ms (~70.6 bpm), reflected wave delayed by 260 ms -> SI ≈ 1.75 / 0.26 = 6.73 m/s
        val state = feedSyntheticPulse(
            engine = engine,
            durationSec = 18,
            beatPeriodSec = 0.85,
            deltaTSec = 0.260,
            diastolicHeight = 0.48,
        )

        assertTrue("Expected >= 6 clean beats, got ${state.cleanBeatCount}", state.cleanBeatCount >= 6)
        assertNotNull(state.deltaTMs)
        assertNotNull(state.stiffnessIndexMps)
        assertNotNull(state.reflectionIndexPercent)
        assertNotNull(state.apgBOverA)
        assertEquals(100, state.ensembleTemplate.size)

        assertEquals(260.0, state.deltaTMs!!, 35.0)
        assertTrue("Expected elastic SI < 8.0 m/s, got ${state.stiffnessIndexMps}", state.stiffnessIndexMps!! < 8.0)
        // Causal 0.5–8 Hz bandpass removes DC and slightly depresses the post-systolic diastolic floor relative to raw Gaussian height
        assertTrue("Expected elastic RI in 25..60%, got ${state.reflectionIndexPercent}", state.reflectionIndexPercent!! in 25.0..60.0)
        assertFalse(state.usesReferenceHeight)
        assertEquals(PpgVascularDspEngine.ElasticityTier.ELASTIC, state.elasticityTier)
        assertTrue("Expected negative vascular age delta, got ${state.vascularAgeDeltaYears}", state.vascularAgeDeltaYears!! < 0)
    }

    @Test
    fun `stiffer 100Hz PPG with early reflected wave yields higher SI, higher RI, and stiffer tier`() {
        val elasticEngine = PpgVascularDspEngine(userHeightMeters = 1.75, userAgeYears = 30)
        val elastic = feedSyntheticPulse(
            engine = elasticEngine,
            durationSec = 18,
            beatPeriodSec = 0.85,
            deltaTSec = 0.260,
            diastolicHeight = 0.48,
        )

        val engine = PpgVascularDspEngine(userHeightMeters = 1.75, userAgeYears = 30)
        // Early reflected wave at 165 ms -> SI ≈ 1.75 / 0.165 = 10.6 m/s (higher than age-30 expected ~7.95 m/s)
        val state = feedSyntheticPulse(
            engine = engine,
            durationSec = 18,
            beatPeriodSec = 0.80,
            deltaTSec = 0.165,
            diastolicHeight = 0.65,
        )

        assertTrue(state.cleanBeatCount >= 6)
        assertNotNull(state.stiffnessIndexMps)
        assertNotNull(state.reflectionIndexPercent)
        assertTrue("Expected stiffer SI > 9.0 m/s, got ${state.stiffnessIndexMps}", state.stiffnessIndexMps!! > 9.0)
        assertTrue(
            "Expected stiffer RI (${state.reflectionIndexPercent}) > elastic RI (${elastic.reflectionIndexPercent})",
            state.reflectionIndexPercent!! > elastic.reflectionIndexPercent!!,
        )
        assertEquals(PpgVascularDspEngine.ElasticityTier.STIFF_TREND, state.elasticityTier)
        assertTrue("Expected positive vascular age delta", state.vascularAgeDeltaYears!! > 0)
    }

    @Test
    fun `motion artifact with anti-correlated IR produces zero clean beats`() {
        val engine = PpgVascularDspEngine(userHeightMeters = 1.70, userAgeYears = 30)
        val total = 1000
        val green = IntArray(total) { n -> (38_000 + 500 * if ((n / 20) % 2 == 0) 1 else -1) }
        val ir = IntArray(total) { n -> (36_500 - 500 * if ((n / 20) % 2 == 0) 1 else -1) }
        var seq = 0
        var idx = 0
        while (idx < total) {
            val end = minOf(idx + 21, total)
            engine.ingest(seq++ and 0xFF, green.slice(idx until end), ir.slice(idx until end))
            idx = end
        }
        val state = engine.flush()
        assertEquals(0, state.cleanBeatCount)
        assertNull(state.stiffnessIndexMps)
    }

    @Test
    fun `25Hz fallback PPG still yields clean beats, deltaT, and SI`() {
        val engine = PpgVascularDspEngine(initialSampleRateHz = 25.0, userHeightMeters = 1.75, userAgeYears = 35)
        val fs = 25.0
        val total = (20 * fs).toInt()
        val green = IntArray(total)
        val ir = IntArray(total)
        for (n in 0 until total) {
            val t = n / fs
            val phase = (t % 0.85)
            val s1 = exp(-((phase - 0.16) * (phase - 0.16)) / (2.0 * 0.055 * 0.055))
            val s2 = 0.50 * exp(-((phase - 0.42) * (phase - 0.42)) / (2.0 * 0.075 * 0.075))
            val pulse = 600.0 * (s1 + s2)
            green[n] = (38_000.0 + pulse).roundToInt()
            ir[n] = (36_500.0 + 0.35 * pulse).roundToInt()
        }
        var seq = 0
        var idx = 0
        while (idx < total) {
            val end = minOf(idx + 21, total)
            engine.ingest(seq++ and 0xFF, green.slice(idx until end), ir.slice(idx until end))
            idx = end
        }
        val state = engine.flush()
        assertEquals(25.0, state.effectiveSampleRateHz, 0.01)
        assertTrue("Expected >= 6 clean beats at 25 Hz, got ${state.cleanBeatCount}", state.cleanBeatCount >= 6)
        assertNotNull(state.deltaTMs)
        assertNotNull(state.stiffnessIndexMps)
        assertEquals(260.0, state.deltaTMs!!, 50.0)
        assertTrue("Expected elastic SI < 8.5 m/s, got ${state.stiffnessIndexMps}", state.stiffnessIndexMps!! < 8.5)
    }
}
