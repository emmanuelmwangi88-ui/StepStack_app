package com.stepstack.app.service

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.stepstack.app.MainActivity
import com.stepstack.app.data.AppDatabase
import com.stepstack.app.data.StepEventEntity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate

/**
 * Foreground Service that manages hardware step tracking.
 * Maintains a persistent notification and ensures sensors are active in background.
 */
class StepTrackerService : Service() {

    companion object {
        private val _stepDetectorEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        const val ACTION_RESET_TRACKING = "com.stepstack.app.RESET_TRACKING"

        /** True while the service instance is alive (used by the watchdog / diagnostics). */
        @Volatile var isRunning: Boolean = false
            private set

        val stepDetectorEvents = _stepDetectorEvents.asSharedFlow()

        private val _todaySteps = MutableStateFlow(0)
        val todaySteps = _todaySteps.asStateFlow()

        private val _activeWorkoutName = MutableStateFlow<String?>(null)
        val activeWorkoutName = _activeWorkoutName.asStateFlow()

        private val _workoutTimerSeconds = MutableStateFlow<Int?>(null)
        val workoutTimerSeconds = _workoutTimerSeconds.asStateFlow()

        fun updateWorkout(name: String?, seconds: Int?) {
            _activeWorkoutName.value = name
            _workoutTimerSeconds.value = seconds
        }

        fun resetTracking(context: Context) {
            _todaySteps.value = 0
            try {
                val intent = Intent(context, StepTrackerService::class.java).apply {
                    action = ACTION_RESET_TRACKING
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.e("StepTrackerService", "Error resetting tracking", e)
            }
        }
    }

    private lateinit var counterManager: StepCounterManager
    private lateinit var db: AppDatabase
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /**
     * Database writes run here, NOT in [serviceScope]: onDestroy cancels serviceScope, which
     * used to cancel the "final save before death" before it could run.
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val NOTIFICATION_ID = 101
    private val CHANNEL_ID = "step_tracker_channel"

    private var currentSteps: Int = 0
    @Volatile private var lastSavedSteps: Int = 0
    private var lastSaveTime = 0L
    private var lastNotificationText: String? = null

    // Debounce/Throttle: write to DB every 5 steps or every 30 seconds
    private val STEP_BATCH_THRESHOLD = 5
    private val TIME_BATCH_THRESHOLD_MS = 30000L
    private val DAY_ROLLOVER_CHECK_MS = 30000L

    // Per-step detector events are buffered and written in batches instead of one row per step.
    private val pendingStepEvents = ArrayList<StepEventEntity>()
    private val STEP_EVENT_FLUSH_SIZE = 25

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        db = AppDatabase.getDatabase(this)
        counterManager = StepCounterManager(this)

        // No wake lock: the hardware step counter keeps counting while the CPU sleeps, and the
        // foreground service keeps the process alive. A permanent PARTIAL_WAKE_LOCK only
        // drained the battery (and made OEM battery managers kill the app sooner).

        createNotificationChannel()
        startForegroundServiceWithNotification()

        // Live count for UI + notification (may include a small per-step "provisional" cushion).
        counterManager.onStepUpdate = { steps ->
            currentSteps = steps
            _todaySteps.value = steps
            updateNotification()
        }

        // Counter-confirmed count only: this is what gets persisted, so the cushion can never
        // leak into the database.
        counterManager.onStepsConfirmed = { steps ->
            val now = System.currentTimeMillis()
            if (steps - lastSavedSteps >= STEP_BATCH_THRESHOLD || (now - lastSaveTime > TIME_BATCH_THRESHOLD_MS)) {
                saveStepsToDb(steps)
            }
        }

        // A day ended: persist its real total. Never write the live (possibly 0) count over it.
        counterManager.onDayFinalized = { day, total ->
            saveStepsToDb(total, day)
            lastSavedSteps = 0
            ioScope.launch { StepPersistence.pruneOldStepEvents(db) }
        }

        counterManager.onStepDetected = {
            _stepDetectorEvents.tryEmit(Unit)
            bufferStepEvent()
        }

        // Listen for workout updates to update notification
        serviceScope.launch {
            launch { _activeWorkoutName.collect { updateNotification() } }
            launch { _workoutTimerSeconds.collect { updateNotification() } }
        }

        // NOTE: no rollover check before startTracking(). If the service was dead overnight the
        // persisted counter value is stale; the FIRST sensor reading closes yesterday correctly
        // (see StepLogic.applyCounterEvent). Rolling over here used to wipe yesterday to 0 and
        // hand every step taken while the service was dead to "today".
        counterManager.startTracking()

        // Close the day exactly at midnight even if this service gets killed before then.
        MidnightScheduler.schedule(this)
        ioScope.launch { StepPersistence.pruneOldStepEvents(db) }

        // Periodic check (covers the service staying alive across midnight) + event flush
        serviceScope.launch {
            while (isActive) {
                delay(DAY_ROLLOVER_CHECK_MS)
                counterManager.checkRollover()
                flushStepEvents()
            }
        }
    }

    private fun startForegroundServiceWithNotification() {
        val initialNotification = createNotification(currentSteps)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
            } else {
                startForeground(NOTIFICATION_ID, initialNotification)
            }
        } catch (e: Exception) {
            Log.e("StepTrackerService", "Error starting foreground service with type HEALTH, trying fallback", e)
            try {
                startForeground(NOTIFICATION_ID, initialNotification)
            } catch (e2: Exception) {
                Log.e("StepTrackerService", "Failed fallback startForeground", e2)
            }
        }
    }

    private fun saveStepsToDb(steps: Int, day: Long = LocalDate.now().toEpochDay()) {
        lastSaveTime = System.currentTimeMillis()

        ioScope.launch {
            StepPersistence.saveDay(db, day, steps)
            if (day == LocalDate.now().toEpochDay()) {
                lastSavedSteps = steps
            }
        }
    }

    private fun bufferStepEvent() {
        pendingStepEvents.add(
            StepEventEntity(timestamp = System.currentTimeMillis(), epochDay = LocalDate.now().toEpochDay())
        )
        if (pendingStepEvents.size >= STEP_EVENT_FLUSH_SIZE) flushStepEvents()
    }

    private fun flushStepEvents() {
        if (pendingStepEvents.isEmpty()) return
        val batch = ArrayList(pendingStepEvents)
        pendingStepEvents.clear()
        ioScope.launch { db.activityDao().insertStepEvents(batch) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESET_TRACKING) {
            currentSteps = 0
            lastSavedSteps = 0
            pendingStepEvents.clear()
            _todaySteps.value = 0
            if (::counterManager.isInitialized) {
                counterManager.resetForNewUser()
            }
            updateNotification()
        }
        return START_STICKY
    }

    private fun updateNotification() {
        // Notifying on every single step is wasteful (and can be rate-limited by the system),
        // so only post when the visible text actually changed.
        val text = notificationText(currentSteps)
        if (text == lastNotificationText) return
        lastNotificationText = text
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, createNotification(currentSteps))
    }

    private fun notificationText(steps: Int): String {
        val workoutName = _activeWorkoutName.value
        val timer = _workoutTimerSeconds.value
        return if (workoutName != null) {
            val timeStr = if (timer != null) " - %02d:%02d".format(timer / 60, timer % 60) else ""
            "Workout: $workoutName$timeStr | %,d steps".format(steps)
        } else {
            "Tracking steps: %,d steps today".format(steps)
        }
    }

    private fun createNotification(steps: Int): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val workoutName = _activeWorkoutName.value
        val contentText = notificationText(steps)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (workoutName != null) "Active Workout" else "Step Counter Active")
            .setContentText(contentText)
            .setSmallIcon(if (workoutName != null) android.R.drawable.ic_media_play else android.R.drawable.ic_menu_directions)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Fitness Activity Tracker",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps step tracking running in the background."
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        // Final save before death. Uses ioScope so serviceScope.cancel() below can't cancel it.
        if (::counterManager.isInitialized) counterManager.stopTracking()
        if (::db.isInitialized) {
            saveStepsToDb(currentSteps)
            flushStepEvents()
        }
        serviceScope.cancel()

        try {
            val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                action = "com.stepstack.app.RESTART_TRACKER_SERVICE"
            }
            sendBroadcast(restartIntent)
        } catch (e: Exception) {
            Log.e("StepTrackerService", "Error sending restart broadcast", e)
        }
        super.onDestroy()
    }
}
