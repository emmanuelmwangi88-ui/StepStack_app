package com.stepstack.app.service

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import java.time.LocalDate

/**
 * Manager for the hardware step sensors.
 *
 * 1. TYPE_STEP_COUNTER is the source of truth. All arithmetic (baseline, reboot, new day,
 *    glitch guard) lives in the pure [StepLogic] so it is unit-tested.
 * 2. TYPE_STEP_DETECTOR is used only for instant per-step UI feedback between counter
 *    batches. Its contribution is capped and wiped by the next real counter event.
 * 3. A day that ends is reported through [onDayFinalized] with its real total. The caller
 *    persists it; nothing here ever writes a 0 over a finished day.
 */
class StepCounterManager(context: Context) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val store = StepStateStore(appContext)

    private val stepCounterSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    private val stepDetectorSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    val isStepCounterAvailable: Boolean = stepCounterSensor != null
    val isStepDetectorAvailable: Boolean = stepDetectorSensor != null

    // Callbacks for the service/UI
    var onStepUpdate: ((Int) -> Unit)? = null                 // Source of truth (today's total)
    var onStepDetected: (() -> Unit)? = null                  // Instant event (one physical step)
    var onDayFinalized: ((day: Long, total: Int) -> Unit)? = null

    /** Counter-confirmed value only (never includes the per-step UI cushion); safe to persist. */
    var onStepsConfirmed: ((Int) -> Unit)? = null

    /** Last value confirmed directly by the hardware step counter. */
    private var confirmedSteps: Int = 0

    /** Cushion for instant UI feedback between counter batches; reset on every counter event. */
    private var provisionalExtra: Int = 0
    private val maxProvisionalAhead = 5

    /** Day the last emitted [onStepUpdate] value belongs to. */
    private var emittedDay: Long = -1L

    /**
     * True once this process received a real counter reading. Until then the persisted
     * `lastRaw` may be hours old, so a rollover based on it would hand every step taken
     * while the service was dead to "today" (the original 2k-in-the-morning bug).
     */
    private var sawCounterEvent = false

    fun startTracking() {
        if (!isStepCounterAvailable) {
            Log.e(TAG, "Hardware Step Counter not available on this device.")
        }
        if (!isStepDetectorAvailable) {
            Log.w(TAG, "Step Detector not available — instant feedback disabled, counter-only mode.")
        }

        // Restore today's count so the UI/notification don't sit at 0 until the next step.
        // If the saved baseline belongs to an earlier day we do NOT touch it here: the first
        // sensor reading closes that day with its real total (see StepLogic.applyCounterEvent).
        val today = LocalDate.now().toEpochDay()
        val state = StepStateStore.withLock { store.load() }
        confirmedSteps = if (state.hasBaseline && state.baselineDay == today) state.stepsSoFar else 0
        provisionalExtra = 0
        emittedDay = today
        onStepUpdate?.invoke(confirmedSteps)
        onStepsConfirmed?.invoke(confirmedSteps)

        stepCounterSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        stepDetectorSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    fun stopTracking() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return

        when (event.sensor.type) {
            Sensor.TYPE_STEP_COUNTER -> handleCounterEvent(event.values[0].toInt())
            Sensor.TYPE_STEP_DETECTOR -> {
                if (event.values[0] == 1.0f) {
                    onStepDetected?.invoke()
                    if (provisionalExtra < maxProvisionalAhead) {
                        provisionalExtra++
                        onStepUpdate?.invoke(confirmedSteps + provisionalExtra)
                    }
                }
            }
        }
    }

    private fun handleCounterEvent(raw: Int) {
        sawCounterEvent = true
        val today = LocalDate.now().toEpochDay()
        val result = StepStateStore.withLock {
            val r = StepLogic.applyCounterEvent(store.load(), raw, today)
            store.save(r.state)
            r
        }
        publish(result, today)
    }

    /**
     * Service-alive day change: closes the old day with the last known counter value.
     * Safe to call often; does nothing unless the date changed (or the display is stale
     * because [MidnightReceiver] already closed the day).
     */
    fun checkRollover() {
        if (!sawCounterEvent) return // persisted lastRaw may be stale; let the first reading decide
        val today = LocalDate.now().toEpochDay()
        val result = StepStateStore.withLock {
            val r = StepLogic.rolloverIfNewDay(store.load(), today)
            store.save(r.state)
            r
        }
        if (result.finalizedDay != null || emittedDay != today) publish(result, today)
    }

    private fun publish(result: StepResult, today: Long) {
        val day = result.finalizedDay
        val total = result.finalizedTotal
        if (day != null && total != null) {
            Log.i(TAG, "Day $day finalized with $total steps")
            onDayFinalized?.invoke(day, total)
        }
        confirmedSteps = result.todaySteps
        provisionalExtra = 0
        emittedDay = today
        onStepUpdate?.invoke(confirmedSteps)
        onStepsConfirmed?.invoke(confirmedSteps)
    }

    /** Resets all persisted baselines and counts when logging out or switching accounts. */
    fun resetForNewUser() {
        StepStateStore.withLock { store.clear() }
        confirmedSteps = 0
        provisionalExtra = 0
        onStepUpdate?.invoke(0)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        const val TAG = "StepCounterManager"
    }
}
