package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest

/**
 * Which daily quest comes next. A kind that was lost goes on with the next easier one, until there is none.
 *
 * @param wanted how often to clear each kind
 * @param level the highest one to try
 */
class DailyPlan(wanted: Map<DailyQuest.Kind, Int>, level: Int) {
    data class Step(val kind: DailyQuest.Kind, val level: Int)

    private val left = wanted.filterValues { it > 0 }.toSortedMap()

    /** Whether there was something to do at the beginning */
    val isNeeded = left.isNotEmpty()
    private val levels = left.mapValues { level }.toMutableMap()

    /** Those that were not cleared as often as they should be: none was there, or all of them were lost */
    val givenUp: Set<DailyQuest.Kind> get() = missed
    private val missed = mutableSetOf<DailyQuest.Kind>()

    /** `null` if everything is done */
    val next get() = left.keys.firstOrNull()?.let { Step(it, levels.getValue(it)) }

    fun onWon() {
        val kind = left.firstKey()
        left[kind] = left.getValue(kind) - 1
        if (left[kind] == 0) left -= kind
    }

    /** @param level of the one that was fought. `null` if that isn't known */
    fun onLost(level: Int?) {
        val step = next ?: return
        val easier = DailyQuest.LEVELS.lastOrNull { it < (level ?: step.level) }
        if (easier == null) leaveOut() else levels[step.kind] = easier
    }

    /** There is nothing of this kind today, or nothing that is easy enough. */
    fun leaveOut() {
        missed += left.firstKey()
        left -= left.firstKey()
    }
}
