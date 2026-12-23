package com.pulseloop.settings

import android.content.Context
import android.content.SharedPreferences
import com.pulseloop.service.CycleTrackerEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Plain SharedPreferences-backed store for opt-in Cycle & BBT Ovulation tracking.
 * Emits reactive snapshots via [state] so TodayScreen and Settings stay synchronized.
 */
class CyclePrefsStore private constructor(context: Context) {

    data class CyclePrefsState(
        val enabled: Boolean = false,
        val defaultCycleLengthDays: Int = CycleTrackerEngine.DEFAULT_CYCLE_LENGTH_DAYS,
        val periodLengthDays: Int = CycleTrackerEngine.DEFAULT_PERIOD_LENGTH_DAYS,
        val periodStartEpochDays: List<Long> = emptyList(),
    )

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(readState())
    val state: StateFlow<CyclePrefsState> = _state.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.value = readState()
    }

    fun setDefaults(cycleLengthDays: Int, periodLengthDays: Int) {
        val clampedCycle = cycleLengthDays.coerceIn(
            CycleTrackerEngine.MIN_VALID_CYCLE_DAYS,
            CycleTrackerEngine.MAX_VALID_CYCLE_DAYS,
        )
        val clampedPeriod = periodLengthDays.coerceIn(2, 10)
        prefs.edit()
            .putInt(KEY_CYCLE_LEN, clampedCycle)
            .putInt(KEY_PERIOD_LEN, clampedPeriod)
            .apply()
        _state.value = readState()
    }

    fun logPeriodStart(epochDay: Long) {
        val updated = (_state.value.periodStartEpochDays + epochDay)
            .distinct()
            .sorted()
            .takeLast(MAX_STORED_STARTS)
        prefs.edit()
            .putString(KEY_PERIOD_STARTS, updated.joinToString(","))
            .putBoolean(KEY_ENABLED, true)
            .apply()
        _state.value = readState()
    }

    fun removePeriodStart(epochDay: Long) {
        val updated = _state.value.periodStartEpochDays.filterNot { it == epochDay }
        prefs.edit()
            .putString(KEY_PERIOD_STARTS, updated.joinToString(","))
            .apply()
        _state.value = readState()
    }

    private fun readState(): CyclePrefsState {
        val raw = prefs.getString(KEY_PERIOD_STARTS, "").orEmpty()
        val starts = raw.split(',')
            .mapNotNull { it.trim().toLongOrNull() }
            .distinct()
            .sorted()
        return CyclePrefsState(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            defaultCycleLengthDays = prefs.getInt(KEY_CYCLE_LEN, CycleTrackerEngine.DEFAULT_CYCLE_LENGTH_DAYS),
            periodLengthDays = prefs.getInt(KEY_PERIOD_LEN, CycleTrackerEngine.DEFAULT_PERIOD_LENGTH_DAYS),
            periodStartEpochDays = starts,
        )
    }

    companion object {
        private const val PREFS_NAME = "pulseloop_cycle_prefs"
        private const val KEY_ENABLED = "cycle_enabled"
        private const val KEY_CYCLE_LEN = "cycle_length_days"
        private const val KEY_PERIOD_LEN = "period_length_days"
        private const val KEY_PERIOD_STARTS = "period_start_epoch_days"
        private const val MAX_STORED_STARTS = 24

        @Volatile
        private var instance: CyclePrefsStore? = null

        fun get(context: Context): CyclePrefsStore =
            instance ?: synchronized(this) {
                instance ?: CyclePrefsStore(context).also { instance = it }
            }
    }
}
