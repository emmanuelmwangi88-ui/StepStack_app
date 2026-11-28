package com.stepstack.app.service

import com.stepstack.app.data.AppDatabase
import com.stepstack.app.data.DailyActivityEntity
import java.time.LocalDate

/** Writes step totals to Room. Shared by the foreground service and the midnight receiver. */
object StepPersistence {

    /** Keep per-step event rows for this many days, then prune. */
    const val STEP_EVENT_RETENTION_DAYS = 14L

    /**
     * Saves [steps] for [day].
     *
     * A day's total is never lowered: the hardware counter only goes up within a day, so a
     * smaller value always means stale or reset state (e.g. a service restart) and must not
     * overwrite real data. This is what used to wipe yesterday's total to 0.
     */
    suspend fun saveDay(db: AppDatabase, day: Long, steps: Int) {
        val dao = db.activityDao()
        val existing = dao.getActivityForDay(day)
        val finalSteps = maxOf(existing?.steps ?: 0, steps)

        // Basic estimation: 0.04 kcal per step, 0.75 m per step
        val calories = (finalSteps * 0.04).toInt() + (existing?.workoutMinutes ?: 0) * 7
        val distance = (finalSteps * 0.75).toInt()

        val updated = (existing ?: DailyActivityEntity(day, finalSteps, 0)).copy(
            steps = finalSteps,
            caloriesBurned = calories,
            distanceMeters = distance
        )
        dao.insertActivity(updated)
    }

    suspend fun pruneOldStepEvents(db: AppDatabase) {
        db.activityDao().pruneStepEventsBefore(LocalDate.now().toEpochDay() - STEP_EVENT_RETENTION_DAYS)
    }
}
