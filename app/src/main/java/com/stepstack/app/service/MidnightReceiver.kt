package com.stepstack.app.service

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.stepstack.app.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Schedules one alarm just after local midnight.
 *
 * It is deliberately inexact (no SCHEDULE_EXACT_ALARM permission needed): if Doze delays it
 * a little, the few steps in between simply land on the finished day, which is harmless.
 */
object MidnightScheduler {
    private const val TAG = "MidnightScheduler"
    private const val REQUEST_CODE = 4242

    fun schedule(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = LocalDate.now().plusDays(1)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli() + 2_000L
        val pendingIntent = PendingIntent.getBroadcast(
            app,
            REQUEST_CODE,
            Intent(app, MidnightReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule midnight alarm", e)
        }
    }
}

/**
 * Fires at midnight, reads the step counter once and closes the finished day with its real
 * total. This works even if the foreground service was killed overnight, which is exactly
 * the case where the app used to show a wrong "steps today" the next morning.
 */
class MidnightReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        MidnightScheduler.schedule(app) // re-arm for the next midnight first

        val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPermission) return

        val pending = goAsync()
        closeFinishedDay(app) { pending.finish() }
    }

    private fun closeFinishedDay(context: Context, onDone: () -> Unit) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        if (sensor == null) {
            onDone()
            return
        }

        val handler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        var activeListener: SensorEventListener? = null

        fun finish() {
            if (finished.compareAndSet(false, true)) {
                activeListener?.let { sensorManager.unregisterListener(it) }
                handler.removeCallbacksAndMessages(null)
                onDone()
            }
        }

        val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event == null || finished.get()) return
                val raw = event.values[0].toInt()
                sensorManager.unregisterListener(this)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        closeDayWithReading(context, raw)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to close the finished day", e)
                    } finally {
                        handler.post { finish() }
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        activeListener = sensorListener
        val registered = sensorManager.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
        if (!registered) {
            finish()
            return
        }
        // Receivers get ~10 s; never hold the broadcast longer than a few seconds.
        handler.postDelayed({ finish() }, SENSOR_TIMEOUT_MS)
    }

    private suspend fun closeDayWithReading(context: Context, raw: Int) {
        val today = LocalDate.now().toEpochDay()
        val store = StepStateStore(context)
        val result = StepStateStore.withLock {
            val r = StepLogic.applyCounterEvent(store.load(), raw, today)
            store.save(r.state)
            r
        }
        val day = result.finalizedDay
        val total = result.finalizedTotal
        if (day != null && total != null) {
            Log.i(TAG, "Midnight: day $day closed with $total steps")
            StepPersistence.saveDay(AppDatabase.getDatabase(context), day, total)
        }
    }

    private companion object {
        const val TAG = "MidnightReceiver"
        const val SENSOR_TIMEOUT_MS = 5_000L
    }
}
