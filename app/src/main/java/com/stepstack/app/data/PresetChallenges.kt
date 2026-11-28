package com.stepstack.app.data

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * The built-in community challenges.
 *
 * Old behaviour: three in-memory challenges whose start/end were "now" on every refresh and
 * whose documents never existed in Firestore, so joining one silently did nothing.
 *
 * Now every preset has a STABLE id and fixed dates for its period (the id embeds the period
 * start), so everybody who joins the same period joins the same Firestore document. The
 * document is created by the first person who joins (see [ChallengeRepository.join]).
 */
object PresetChallenges {

    private const val DAY_MS = 86_400_000L
    private val zone: ZoneId get() = ZoneId.systemDefault()

    private fun millis(day: LocalDate): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()

    private fun monday(today: LocalDate = LocalDate.now()): LocalDate = today.with(DayOfWeek.MONDAY)

    /** Monday that starts the current two-week block (parity of the week number since epoch). */
    private fun fortnightStart(today: LocalDate = LocalDate.now()): LocalDate {
        val monday = monday(today)
        return if ((monday.toEpochDay() / 7) % 2L == 0L) monday else monday.minusWeeks(1)
    }

    fun current(today: LocalDate = LocalDate.now()): List<Challenge> {
        val mon = monday(today)
        val fort = fortnightStart(today)
        val fri = mon.plusDays(4)

        return listOf(
            Challenge(
                id = "default_7day_sprint_${mon.toEpochDay()}",
                title = "7-Day Step Sprint",
                type = ChallengeType.DAILY_GOAL_STREAK,
                visibility = ChallengeVisibility.COMMUNITY,
                dailyGoalTarget = 10000,
                imageUrl = "https://images.unsplash.com/photo-1552674605-db6ffd4facb5?q=80&w=1000&auto=format&fit=crop",
                startDate = millis(mon),
                endDate = millis(mon.plusDays(7)) - 1,
                status = ChallengeStatus.ACTIVE
            ),
            Challenge(
                id = "default_weekend_warrior_${fri.toEpochDay()}",
                title = "Weekend Warrior 25K",
                type = ChallengeType.RACE_TOTAL_STEPS,
                visibility = ChallengeVisibility.COMMUNITY,
                dailyGoalTarget = 12500,
                imageUrl = "https://images.unsplash.com/photo-1517836357463-d25dfeac3438?q=80&w=1000&auto=format&fit=crop",
                startDate = millis(fri),
                endDate = millis(fri.plusDays(3)) - 1,
                status = ChallengeStatus.ACTIVE
            ),
            Challenge(
                id = "default_community_marathon_${fort.toEpochDay()}",
                title = "Community 50K Marathon",
                type = ChallengeType.TOTAL_STEPS_DURATION,
                visibility = ChallengeVisibility.COMMUNITY,
                dailyGoalTarget = 50000,
                imageUrl = "https://images.unsplash.com/photo-1534438327276-14e5300c3a48?q=80&w=1000&auto=format&fit=crop",
                startDate = millis(fort),
                endDate = millis(fort.plusDays(14)) - 1,
                status = ChallengeStatus.ACTIVE
            )
        )
    }

    fun isPresetId(id: String): Boolean = id.startsWith("default_")

    fun findById(id: String): Challenge? = current().firstOrNull { it.id == id }
}
