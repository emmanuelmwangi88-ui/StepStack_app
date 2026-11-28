package com.stepstack.app.service

/**
 * Persisted baseline for the hardware TYPE_STEP_COUNTER.
 *
 * The sensor is a cumulative counter since the last reboot. "Steps today" is
 * `lastRaw - baseline`, where [baseline] is the raw value that equals zero steps for
 * [baselineDay]. This class and [StepLogic] are plain Kotlin on purpose so every
 * scenario (reboot, killed service, day change) can be unit-tested without Android.
 */
data class StepState(
    val hasBaseline: Boolean = false,
    val baseline: Int = 0,
    val baselineDay: Long = 0L,
    val lastRaw: Int = 0
) {
    /** Steps counted so far for [baselineDay]. */
    val stepsSoFar: Int get() = if (hasBaseline) (lastRaw - baseline).coerceAtLeast(0) else 0
}

/**
 * Outcome of feeding one counter reading (or a rollover check) into [StepLogic].
 *
 * @property todaySteps the count to show for today after this reading.
 * @property finalizedDay/finalizedTotal set when a previous day was closed by this reading;
 *   the caller must persist that total for that day.
 */
data class StepResult(
    val state: StepState,
    val todaySteps: Int,
    val finalizedDay: Long? = null,
    val finalizedTotal: Int? = null
)

object StepLogic {

    /**
     * A single jump larger than this between two readings is treated as a sensor glitch.
     * It is NOT counted, but the baseline is re-synced so tracking never freezes. This
     * replaces the old 2,000 clamp, which silently turned a real 6,000-step gap
     * (service killed overnight) into exactly 2,000 steps.
     */
    const val MAX_RAW_JUMP = 50_000

    fun applyCounterEvent(s: StepState, raw: Int, today: Long): StepResult {
        // First ever reading: start counting from now.
        if (!s.hasBaseline) {
            return StepResult(StepState(true, raw, today, raw), 0)
        }

        var baseline = s.baseline

        if (raw < s.lastRaw) {
            // Device rebooted: the counter restarted near 0. Keep the steps already
            // counted for the current baseline day, so that today = raw + stepsSoFar.
            baseline = -(s.lastRaw - s.baseline)
        } else if (raw - s.lastRaw > MAX_RAW_JUMP) {
            // Implausible jump: don't count it, but follow the counter.
            baseline = raw - (s.lastRaw - s.baseline).coerceAtLeast(0)
        }

        var baselineDay = s.baselineDay
        var finalizedDay: Long? = null
        var finalizedTotal: Int? = null

        if (baselineDay != today) {
            // New day. Everything counted since the last reading belongs to the OLD day
            // (we can't know when it was walked). The new day starts at this reading.
            finalizedDay = baselineDay
            finalizedTotal = (raw - baseline).coerceAtLeast(0)
            baseline = raw
            baselineDay = today
        }

        val newState = StepState(true, baseline, baselineDay, raw)
        return StepResult(newState, newState.stepsSoFar, finalizedDay, finalizedTotal)
    }

    /**
     * Called while the service is alive across midnight (no new sensor reading needed):
     * closes the old day using the last known counter value and starts [today] there.
     */
    fun rolloverIfNewDay(s: StepState, today: Long): StepResult {
        if (!s.hasBaseline) return StepResult(s, 0)
        if (s.baselineDay == today) return StepResult(s, s.stepsSoFar)
        return StepResult(
            state = StepState(true, s.lastRaw, today, s.lastRaw),
            todaySteps = 0,
            finalizedDay = s.baselineDay,
            finalizedTotal = s.stepsSoFar
        )
    }
}
