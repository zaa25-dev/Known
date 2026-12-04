package com.example.known

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DailyQuest(
    val id: String,
    val title: String,
    val description: String,
    val target: Int,
    val progress: Int,
    val xpReward: Int,
    val isCompleted: Boolean
)

// a side thing to get users to return to the app: quests to complete
object DailyQuestManager {

    private const val PREFS_NAME = "known_prefs"

    private data class QuestTemplate(
        val id: String,
        val title: String,
        val description: String,
        val target: Int,
        val xpReward: Int
    )

    // list of quests, can add more
    private val questPool = listOf(
        QuestTemplate(
            id = "NEW_TURF",
            title = "Uncharted Territory",
            description = "Discover 3 brand-new sectors today",
            target = 3,
            xpReward = 200
        ),
        QuestTemplate(
            id = "GOLD_RUSH",
            title = "Gold Rush",
            description = "Claim 1 High-Value Bonus Zone",
            target = 1,
            xpReward = 250
        ),
        QuestTemplate(
            id = "PATROL_ROUTE",
            title = "Sector Patrol",
            description = "Explore or revisit 5 sectors today",
            target = 5,
            xpReward = 150
        ),
        QuestTemplate(
            id = "TURF_WAR",
            title = "Turf War",
            description = "Raid or capture 1 rival-controlled sector",
            target = 1,
            xpReward = 250
        )
    )

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // Grab today's daily quest. If it's a new day, wipe yesterday's progress and rotate to a fresh one.
    fun getTodayQuest(context: Context): DailyQuest {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = todayKey()
        val savedDate = prefs.getString("quest_date", null)

        // Reset and rotate quest automatically on a new calendar day
        if (savedDate != today) {
            val dayIndex = (System.currentTimeMillis() / 86_400_000L).toInt()
            val chosen = questPool[dayIndex.mod(questPool.size)]

            prefs.edit()
                .putString("quest_date", today)
                .putString("quest_id", chosen.id)
                .putInt("quest_progress", 0)
                .putBoolean("quest_completed", false)
                .apply()
        }

        val questId = prefs.getString("quest_id", questPool[0].id) ?: questPool[0].id
        val template = questPool.find { it.id == questId } ?: questPool[0]
        val progress = prefs.getInt("quest_progress", 0).coerceAtMost(template.target)
        val completed = prefs.getBoolean("quest_completed", false)

        return DailyQuest(
            id = template.id,
            title = template.title,
            description = template.description,
            target = template.target,
            progress = progress,
            xpReward = template.xpReward,
            isCompleted = completed
        )
    }

    // Every time you step into a square, check if it counts towards the daily quest.
    // If it does, add the xp, if not, don't.
    fun recordProgress(
        context: Context,
        isNewDiscovery: Boolean,
        isSpecialBonus: Boolean,
        isRivalTurf: Boolean = false
    ): Int {
        val quest = getTodayQuest(context)
        if (quest.isCompleted) return 0

        val qualifies = when (quest.id) {
            "NEW_TURF" -> isNewDiscovery
            "GOLD_RUSH" -> isSpecialBonus
            "PATROL_ROUTE" -> true
            "TURF_WAR" -> isRivalTurf
            else -> false
        }

        if (!qualifies) return 0

        val newProgress = (quest.progress + 1).coerceAtMost(quest.target)
        val justFinished = newProgress >= quest.target

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("quest_progress", newProgress)
            .putBoolean("quest_completed", justFinished)
            .apply()

        return if (justFinished) quest.xpReward else 0
    }
}