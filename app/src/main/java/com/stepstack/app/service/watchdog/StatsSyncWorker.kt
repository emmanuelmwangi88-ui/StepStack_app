package com.stepstack.app.service.watchdog

import android.content.Context
import android.util.Log
import androidx.work.*
import com.stepstack.app.data.AppDatabase
import com.stepstack.app.data.DailyActivity
import com.stepstack.app.data.FirebaseManager
import com.stepstack.app.data.LeaderboardRepository
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Pushes today's step total to Firestore every ~15 minutes, even when the app is closed.
 *
 * Before this existed, stats reached the leaderboard and challenges only while the app was open
 * (the view model's sync loop dies with the app), so friends saw numbers that were hours old.
 *
 * Skips demo mode and signed-out users, and never publishes a zero (a freshly restarted service
 * can briefly report 0 before its first sensor reading).
 */
class StatsSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val inDemo = app.getSharedPreferences("stepstack_prefs", Context.MODE_PRIVATE)
            .getBoolean("is_demo_mode", false)
        if (inDemo || !FirebaseManager.isUserLoggedIn()) return Result.success()

        return try {
            val today = LocalDate.now().toEpochDay()
            val history = AppDatabase.getDatabase(app).activityDao().getActivityFrom(today - 7).map {
                DailyActivity(it.epochDay, it.steps, it.workoutMinutes, it.goalForDay, it.distanceMeters, it.caloriesBurned)
            }
            val todayActivity = history.firstOrNull { it.epochDay == today }
            if (todayActivity == null || todayActivity.steps <= 0) return Result.success()

            FirebaseManager.syncActivity(todayActivity)
            val published = LeaderboardRepository.publishMyStats(history)
            if (published.isSuccess) Result.success() else Result.retry()
        } catch (e: Exception) {
            Log.e(TAG, "Background stats sync failed", e)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "StatsSyncWorker"
        private const val WORK_NAME = "StepStackStatsSync"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<StatsSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
