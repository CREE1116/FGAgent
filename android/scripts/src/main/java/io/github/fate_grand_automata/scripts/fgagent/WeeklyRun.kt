package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.WeeklyMission
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject

/**
 * Fills the weekly master missions: it reads what they ask for, opens quests that have it, and reads them again after some battles.
 * See [MissionPlan].
 */
@ScriptScope
class WeeklyRun @Inject constructor(private val round: MissionRound) {
    private var step: MissionPlan.Step? = null

    /** How often the quest still has to be cleared before the missions are read again */
    private var times = 0

    /** Whether the last quest that was opened is one for the missions */
    val isUnderway get() = step != null

    /** Whether the same quest is wanted again right after it was won */
    val isSameNext get() = isUnderway && times > 0

    /** What could not be done here. Empty as well if this account has no weekly missions yet */
    var left = emptyList<WeeklyMission>()
        private set

    /** From any menu. @return `false` if there is nothing left, or nothing that can be done here. See [left] */
    fun openNext(): Boolean {
        // After an apple was eaten the game is back where the quest was chosen
        step?.takeIf { times == it.times }?.let {
            if (round.open(it.quest)) return true
            round.plan.leaveOut(it.quest)
        }
        step = null
        val missions = round.read().orEmpty()
        if (missions.isEmpty()) return false
        val plan = round.plan
        plan.update(missions)
        while (true) {
            val next = plan.next() ?: break
            if (round.open(next.quest)) {
                step = next
                times = next.times

                return true
            }
            plan.leaveOut(next.quest)
        }
        left = plan.left

        return false
    }

    fun onWon() {
        times--
        round.plan.onWon()
    }

    fun onLost() {
        step?.let { round.onLost(it.quest) }
        step = null
    }
}
