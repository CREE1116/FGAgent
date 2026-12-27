package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import io.github.fate_grand_automata.scripts.fgagent.account.MissionGoal
import io.github.fate_grand_automata.scripts.fgagent.account.WeeklyMission
import kotlin.math.min

/**
 * Which quest comes next for the missions that are still open: the one that brings them on the most for its AP and its time.
 * One quest is often good for several of them.
 *
 * The missions are read again after every few battles. So whatever is wrong with what the app knows about a quest shows there,
 * and then it is not chosen again for that. When two of them did not help, the app has got the mission itself wrong, and it is left.
 *
 * @param daily those of the Chaldea Gate, and [free] those on the maps that are open
 * @param level the hardest daily quest to try
 */
class MissionPlan(daily: List<FarmQuest.Daily>, free: List<FarmQuest>, level: Int) {
    /** @param times how often to clear it until the missions have to be looked at again */
    data class Step(val quest: FarmQuest, val times: Int)

    private val quests: MutableList<FarmQuest> =
        (daily.groupBy { it.kind to it.className }.values.flatMap { easyEnough(it, level) } + free).toMutableList()

    /** All levels, as an easier one may be needed later */
    private val daily = daily

    /** What did not go on though it should have */
    private val useless = mutableSetOf<Pair<FarmQuest?, MissionGoal>>()

    private var missions = emptyList<WeeklyMission>()
    private var last: Step? = null

    /** How often it was won since then */
    private var wins = 0

    /** Those that can't be done with any quest here. Also those that can't be read, which have no goal */
    val left get() = missions.filter { it.goal != MissionGoal.All }

    private fun easyEnough(sameClass: List<FarmQuest.Daily>, level: Int) =
        listOfNotNull(sameClass.filter { it.level <= level }.maxByOrNull { it.level })

    fun onWon() {
        wins++
    }

    /** @param now the missions that are open, as they were just read */
    fun update(now: List<WeeklyMission>) {
        last?.takeIf { wins > 0 }?.let { step ->
            for (before in missions) {
                val goal = before.goal ?: continue
                if (gain(step.quest, before) == 0) continue
                val after = now.firstOrNull { it.goal == goal && it.wanted == before.wanted } ?: continue
                if (after.done > before.done) continue
                val isSecond = useless.any { (quest, other) -> other == goal && quest != step.quest }
                // Nobody is put into the party for a mission, so another quest does not help then
                val isHopeless = isSecond || goal is MissionGoal.Servant
                useless += step.quest.takeUnless { isHopeless } to goal
            }
        }
        last = null
        missions = now
    }

    /** `null` if there is nothing left to do, or no quest for it. After this, the quest has to be cleared, or [leaveOut]. */
    fun next(): Step? {
        val best = quests.maxByOrNull(::value)?.takeIf { value(it) > 0 } ?: return null
        val times = missions.filter { gain(best, it) > 0 }.minOf { (it.left + gain(best, it) - 1) / gain(best, it) }

        wins = 0

        return Step(best, min(times, MAX_TIMES)).also { last = it }
    }

    /** Which share of all missions it brings, for its price */
    private fun value(quest: FarmQuest) = missions.sumOf { min(gain(quest, it), it.left) / it.wanted.toDouble() } /
        (quest.ap + AP_FOR_A_BATTLE)

    private fun gain(quest: FarmQuest, mission: WeeklyMission): Int {
        val goal = mission.goal ?: return 0
        if (mission.wanted == 0 || mission.left == 0) return 0

        return if ((quest to goal) in useless || (null to goal) in useless) 0 else quest.brings(goal)
    }

    /** It isn't there, or it can't be opened. */
    fun leaveOut(quest: FarmQuest) {
        last = null
        quests -= quest
    }

    /** It was lost: a daily one is tried once more on a lower level. */
    fun onLost(quest: FarmQuest) {
        leaveOut(quest)
        if (quest !is FarmQuest.Daily) return
        quests += easyEnough(daily.filter { it.kind == quest.kind && it.className == quest.className }, quest.level - 1)
    }

    private companion object {
        /** What the time for a battle is worth. Without it, the smallest quests would always win. */
        const val AP_FOR_A_BATTLE = 10
        const val MAX_TIMES = 5
    }
}
