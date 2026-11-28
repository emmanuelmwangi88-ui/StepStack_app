package com.stepstack.app.data

import android.content.Context
import androidx.room.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(tableName = "workouts")
data class WorkoutEntity(
    @PrimaryKey val id: String,
    val name: String,
    val category: WorkoutCategory,
    val difficulty: Difficulty,
    val durationMin: Int,
    val calories: Int,
    val equipment: Equipment,
    val description: String,
    val exercisesJson: String, // List<Exercise>
    val isFavorite: Boolean = false,
    val thumbnailUrl: String = ""
)

@Entity(tableName = "workout_sessions")
data class WorkoutSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val workoutId: String,
    val workoutName: String,
    val dateEpochDay: Long,
    val durationActualMin: Int,
    val completedPercent: Int,
    val exercisesCompleted: Int,
    val caloriesBurned: Int,
    val startTimeMillis: Long = System.currentTimeMillis(),
    val thumbnailUrl: String = ""
)

@Entity(tableName = "daily_activity")
data class DailyActivityEntity(
    @PrimaryKey val epochDay: Long,
    val steps: Int,
    val workoutMinutes: Int,
    val goalForDay: Int = 8000,
    val distanceMeters: Int = 0,
    val caloriesBurned: Int = 0
)

@Entity(tableName = "step_events")
data class StepEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val epochDay: Long
)

@Entity(tableName = "achievements")
data class AchievementEntity(
    @PrimaryKey val id: String,
    val title: String,
    val description: String,
    val icon: String,
    val unlocked: Boolean
)

@Dao
interface WorkoutDao {
    @Query("SELECT * FROM workouts")
    suspend fun getAllWorkouts(): List<WorkoutEntity>
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertWorkouts(workouts: List<WorkoutEntity>)
    
    @Query("UPDATE workouts SET isFavorite = :isFav WHERE id = :id")
    suspend fun updateFavorite(id: String, isFav: Boolean)

    @Query("DELETE FROM workouts WHERE id = :id")
    suspend fun deleteWorkout(id: String)
}

@Dao
interface AchievementDao {
    @Query("SELECT * FROM achievements")
    suspend fun getAllAchievements(): List<AchievementEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAchievements(achievements: List<AchievementEntity>)

    @Query("UPDATE achievements SET unlocked = :unlocked WHERE id = :id")
    suspend fun updateUnlocked(id: String, unlocked: Boolean)

    @Query("DELETE FROM achievements")
    suspend fun clearAchievements()
}

@Dao
interface ActivityDao {
    @Query("SELECT * FROM daily_activity WHERE epochDay = :day")
    suspend fun getActivityForDay(day: Long): DailyActivityEntity?

    @Query("SELECT * FROM daily_activity WHERE epochDay = :day")
    fun observeActivityForDay(day: Long): kotlinx.coroutines.flow.Flow<DailyActivityEntity?>
    
    @Query("SELECT * FROM daily_activity WHERE epochDay >= :startDay")
    suspend fun getActivityFrom(startDay: Long): List<DailyActivityEntity>
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertActivity(activity: DailyActivityEntity)

    @Query("DELETE FROM daily_activity")
    suspend fun clearDailyActivity()

    @Query("SELECT * FROM workout_sessions ORDER BY dateEpochDay DESC")
    suspend fun getAllSessions(): List<WorkoutSessionEntity>
    
    @Insert
    suspend fun insertSession(session: WorkoutSessionEntity)

    @Query("DELETE FROM workout_sessions WHERE workoutId = :id AND dateEpochDay = :day")
    suspend fun deleteSession(id: String, day: Long)

    @Query("DELETE FROM workout_sessions")
    suspend fun clearWorkoutSessions()

    @Insert
    suspend fun insertStepEvent(event: StepEventEntity)

    @Insert
    suspend fun insertStepEvents(events: List<StepEventEntity>)

    /** Per-step rows are only needed for today's hourly chart; older rows are dead weight. */
    @Query("DELETE FROM step_events WHERE epochDay < :day")
    suspend fun pruneStepEventsBefore(day: Long)

    @Query("SELECT COUNT(*) FROM step_events WHERE epochDay = :day")
    suspend fun getStepCountForDay(day: Long): Int

    @Query("SELECT timestamp FROM step_events WHERE epochDay = :day")
    suspend fun getStepEventsForDay(day: Long): List<Long>

    @Query("DELETE FROM step_events")
    suspend fun clearStepEvents()
}

class Converters {
    @TypeConverter
    fun fromWorkoutCategory(value: WorkoutCategory) = value.name
    @TypeConverter
    fun toWorkoutCategory(value: String): WorkoutCategory = 
        try { WorkoutCategory.valueOf(value) } catch (e: Exception) { WorkoutCategory.STRENGTH }
    
    @TypeConverter
    fun fromDifficulty(value: Difficulty) = value.name
    @TypeConverter
    fun toDifficulty(value: String): Difficulty = 
        try { Difficulty.valueOf(value) } catch (e: Exception) { Difficulty.BEGINNER }
    
    @TypeConverter
    fun fromEquipment(value: Equipment) = value.name
    @TypeConverter
    fun toEquipment(value: String): Equipment = 
        try { Equipment.valueOf(value) } catch (e: Exception) { Equipment.NONE }
}

@Database(
    entities = [WorkoutEntity::class, WorkoutSessionEntity::class, DailyActivityEntity::class, StepEventEntity::class, AchievementEntity::class],
    version = 4,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun workoutDao(): WorkoutDao
    abstract fun activityDao(): ActivityDao
    abstract fun achievementDao(): AchievementDao

    companion object {
        private var INSTANCE: AppDatabase? = null
        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "stepstack_database"
                )
                // Versions 1-3 shipped before migrations were tracked, so they may still be
                // rebuilt from scratch. From version 4 on, every schema bump MUST add a real
                // Migration (schemas are exported to app/schemas) or the app will crash on
                // upgrade instead of silently wiping users' step history.
                .fallbackToDestructiveMigrationFrom(1, 2, 3)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
