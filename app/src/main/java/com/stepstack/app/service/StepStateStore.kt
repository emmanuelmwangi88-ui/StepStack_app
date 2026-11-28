package com.stepstack.app.service

import android.content.Context
import android.content.SharedPreferences

/**
 * SharedPreferences-backed storage for [StepState].
 *
 * Shared by [StepCounterManager] (foreground service) and [MidnightReceiver] so both
 * read-modify-write the same baseline under one lock and can never double-count.
 */
class StepStateStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): StepState {
        if (prefs.contains(KEY_HAS_BASELINE)) {
            return StepState(
                hasBaseline = prefs.getBoolean(KEY_HAS_BASELINE, false),
                baseline = prefs.getInt(KEY_BASELINE, 0),
                baselineDay = prefs.getLong(KEY_BASELINE_DAY, 0L),
                lastRaw = prefs.getInt(KEY_LAST_RAW, 0)
            )
        }
        // One-time migration from the pre-fix keys, so existing users keep today's count.
        val legacyBaseline = prefs.getInt(LEGACY_BASELINE, -1)
        val legacyRaw = prefs.getInt(LEGACY_LAST_RAW, -1)
        val legacyDay = prefs.getLong(LEGACY_BASELINE_DAY, -1L)
        return if (legacyBaseline != -1 && legacyRaw != -1 && legacyDay != -1L) {
            StepState(true, legacyBaseline, legacyDay, legacyRaw).also { save(it) }
        } else {
            StepState()
        }
    }

    fun save(state: StepState) {
        prefs.edit()
            .putBoolean(KEY_HAS_BASELINE, state.hasBaseline)
            .putInt(KEY_BASELINE, state.baseline)
            .putLong(KEY_BASELINE_DAY, state.baselineDay)
            .putInt(KEY_LAST_RAW, state.lastRaw)
            .apply()
    }

    /** Wipes the baseline (logout / account switch). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val PREFS_NAME = "stepstack_tracking_prefs"

        private const val KEY_HAS_BASELINE = "sc_has_baseline"
        private const val KEY_BASELINE = "sc_baseline"
        private const val KEY_BASELINE_DAY = "sc_baseline_day"
        private const val KEY_LAST_RAW = "sc_last_raw"

        private const val LEGACY_BASELINE = "baseline_steps"
        private const val LEGACY_LAST_RAW = "last_known_raw_value"
        private const val LEGACY_BASELINE_DAY = "baseline_epoch_day"

        private val LOCK = Any()

        /** Runs [block] holding the process-wide step-state lock. */
        fun <T> withLock(block: () -> T): T = synchronized(LOCK, block)
    }
}
