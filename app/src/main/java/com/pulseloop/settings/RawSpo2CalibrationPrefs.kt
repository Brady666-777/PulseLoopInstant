package com.pulseloop.settings

import android.content.Context
import com.pulseloop.ring.RawSpo2DspEngine
import kotlin.math.abs

/**
 * Persists an optional user-supplied single-point SpO₂ calibration offset (in percentage points,
 * clamped to `-10.0..+10.0`, default `0.0` = uncalibrated) applied to the Raw PPG Red+IR Ratio-of-Ratios
 * empirical curve in [RawSpo2DspEngine].
 */
class RawSpo2CalibrationPrefs(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("pulseloop_prefs", Context.MODE_PRIVATE)

    var offsetPercent: Double
        get() = RawSpo2DspEngine.clampCalibrationOffset(
            prefs.getFloat(KEY_SPO2_OFFSET_PERCENT, 0f).toDouble()
        )
        set(value) {
            val clamped = RawSpo2DspEngine.clampCalibrationOffset(value).toFloat()
            prefs.edit().putFloat(KEY_SPO2_OFFSET_PERCENT, clamped).apply()
        }

    val isCalibrated: Boolean
        get() = abs(offsetPercent) >= 0.05

    fun reset() {
        prefs.edit().remove(KEY_SPO2_OFFSET_PERCENT).apply()
    }

    companion object {
        private const val KEY_SPO2_OFFSET_PERCENT = "raw_spo2_calibration_offset_pct"
    }
}
