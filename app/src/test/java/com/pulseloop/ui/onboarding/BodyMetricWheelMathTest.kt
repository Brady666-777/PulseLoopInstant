package com.pulseloop.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

class BodyMetricWheelMathTest {
    @Test
    fun `indexForInt picks initial value, falls back, and clamps to nearest`() {
        val ages = (13..100).toList()
        assertEquals(17, BodyMetricWheelMath.indexForInt(ages, 30, 25))
        assertEquals(12, BodyMetricWheelMath.indexForInt(ages, null, 25))
        assertEquals(0, BodyMetricWheelMath.indexForInt(ages, 5, 25))
        assertEquals(ages.lastIndex, BodyMetricWheelMath.indexForInt(ages, 120, 25))
    }

    @Test
    fun `splitDecimal and combineDecimal preserve tenths and enforce range`() {
        val metricRange = 35.0..250.0
        assertEquals(70 to 5, BodyMetricWheelMath.splitDecimal(70.5, 70.0, metricRange))
        assertEquals(74 to 8, BodyMetricWheelMath.splitDecimal(74.8427, 70.0, metricRange))
        assertEquals(70 to 0, BodyMetricWheelMath.splitDecimal(null, 70.0, metricRange))
        assertEquals(250 to 0, BodyMetricWheelMath.splitDecimal(260.0, 70.0, metricRange))

        assertEquals(70.5, BodyMetricWheelMath.combineDecimal(70, 5, metricRange), 0.0001)
        assertEquals(250.0, BodyMetricWheelMath.combineDecimal(250, 7, metricRange), 0.0001)
        assertEquals(35.0, BodyMetricWheelMath.combineDecimal(30, 0, metricRange), 0.0001)
    }
}
