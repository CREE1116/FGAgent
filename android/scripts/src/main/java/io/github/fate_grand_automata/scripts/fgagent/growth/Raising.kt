package io.github.fate_grand_automata.scripts.fgagent.growth

import io.github.fate_grand_automata.scripts.fgagent.AP_FOR_A_BATTLE
import io.github.fate_grand_automata.scripts.fgagent.FarmQuest
import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import kotlin.math.ceil
import kotlin.math.min

/** What [Raising] needs of the game */
interface RaisingGame : RaiseGame {
    /** All that can be farmed now. This looks at the Terminal, from any menu. */
    fun quests(): List<FarmQuest>

    /** Reads what was never read of the account, from the Terminal. */
    fun readAccount()

    /** The battles of the story to get strong enough for, in order */
    fun goals(): List<String>

    /** Whether the account can clear it */
    fun isEasy(quest: FarmQuest): Boolean

    /** Opens it up to the choice of a support. @return `false` if it isn't there now */
    fun open(quest: FarmQuest): Boolean
}

/**
 * Raises servants without a lost battle: Trismegistus says for one battle of the story after the other whom to raise. What is
 * missing for that is farmed where it drops the most for its AP.
 *
 * The battles are played by the script. So [openNext] ends with a quest that is open, and has to be called again when that is
 * over.
 */
class Raising(private val game: RaisingGame) {
    /**
     * What is being farmed
     *
     * @param quest for materials. `null` for embers and QP
     * @param times how often to clear it until the account has to be looked at again
     */
    private class Farm(
        val kind: DailyQuest.Kind,
        val level: Int?,
        val quest: FarmQuest?,
        var times: Int,
        val open: () -> Boolean,
    ) {
        var wins = 0
    }

    private val raiser = Raiser(game)
    private var isBegun = false
    private val goals = ArrayDeque<String>()
    private val quests = mutableListOf<FarmQuest>()

    /** What [RaisingGame.isEasy] said, since somebody was raised */
    private val easy = mutableMapOf<FarmQuest, Boolean>()

    /** Daily quests for embers and QP are only played below these levels: harder ones were lost, or are not there. */
    private val tooHard = mutableMapOf<DailyQuest.Kind, Int>()
    private var farm: Farm? = null

    /** Whether the quest that was opened last is one of these */
    val isUnderway get() = farm != null

    /** Whether the same quest is wanted again right after it was won */
    val isSameNext get() = (farm?.times ?: 0) > 0

    /** Whether nobody can be raised any more */
    val isOver get() = isBegun && goals.isEmpty() && farm == null

    /** For the report */
    val raised get() = raiser.raised.size
    var farmed = 0
        private set

    /** From any menu. @return `false` if there is nothing left that can be done here */
    fun openNext(): Boolean {
        if (!isBegun) begin()
        farm?.let {
            // After an apple was eaten the game is back where the quest was chosen
            if (it.times > 0) {
                if (it.open()) return true
                leaveOut(it)
            }
            farm = null
            if (it.wins > 0) if (it.kind == DailyQuest.Kind.Embers) game.readEmbers() else game.readItems()
        }
        while (true) {
            val goal = goals.firstOrNull() ?: return false
            val advice = game.advise(goal, GrowthState.MAX_LOSSES, mayUseMaterials = true)
            if (advice.helps && advice.servant != null) {
                game.log("For $goal: ${advice.name}")
                when (raiser.raise(advice)) {
                    Raiser.Result.Raised -> easy.clear()

                    Raiser.Result.Outdated -> Unit

                    Raiser.Result.Failed -> {
                        game.log("Nobody is raised any more, as the game does not do it")
                        goals.clear()
                    }
                }
                continue
            }
            farm = farm(advice)
            if (farm != null) return true
            goals.removeFirst()
        }
    }

    private fun begin() {
        quests += game.quests()
        game.readAccount()
        goals += game.goals()
        isBegun = true
    }

    fun onWon() {
        val farm = farm ?: return
        farm.times--
        farm.wins++
        farmed++
    }

    /** The game is in the menus again. */
    fun onLost() {
        val farm = farm ?: return
        farm.times = 0
        leaveOut(farm)
    }

    private fun leaveOut(farm: Farm) {
        if (farm.quest != null) quests -= farm.quest else tooHard[farm.kind] = farm.level ?: 0
    }

    // -- farming ----------------------------------------------------------------------------------

    private fun farm(advice: GrowthAdvice): Farm? {
        val kind = when (advice.action) {
            GrowthAction.FarmEmbers -> DailyQuest.Kind.Embers
            GrowthAction.FarmQp -> DailyQuest.Kind.Qp
            else -> null
        }
        if (advice.helps && kind != null) daily(kind, advice.farmLevel)?.let { return it }

        return advice.missing.firstNotNullOfOrNull {
            if (it.items.isEmpty()) daily(DailyQuest.Kind.Qp, advice.farmLevel) else materials(it.items)
        }
    }

    private fun daily(kind: DailyQuest.Kind, highest: Int): Farm? {
        val level =
            DailyQuest.LEVELS.lastOrNull { it <= highest && it < (tooHard[kind] ?: Int.MAX_VALUE) } ?: return null
        val quest = game.openDaily(kind, level, emptyList())
        if (quest == null) {
            tooHard[kind] = 0
            return null
        }
        game.log("Daily quest: ${kind.name} Lv.${quest.level}")

        return Farm(kind, quest.level, quest = null, DAILY_TIMES) { game.openDaily(kind, level, emptyList()) != null }
    }

    /** @param items all that is missing for one ascension or skill. Only if every one of them can be got here */
    private fun materials(items: Map<String, Int>): Farm? {
        while (true) {
            val useful = quests.filter { quest -> items.keys.any { quest.gives(it) } }
                .sortedByDescending { value(it, items) }
            if (!items.keys.all { key -> useful.any { it.gives(key) && isEasy(it) } }) return null
            val quest = useful.first(::isEasy)
            if (game.open(quest)) {
                val times = items.filterKeys {
                    quest.gives(it)
                }.minOf { (key, need) -> need / quest.drops.getValue(key) }
                game.log("Missing: ${items.entries.joinToString { "${it.key} ${it.value}" }}. Farming ${quest.label}")

                return Farm(DailyQuest.Kind.Training, level = null, quest, ceil(times).toInt().coerceIn(1, MAX_TIMES)) {
                    game.open(quest)
                }
            }
            quests -= quest
        }
    }

    private fun isEasy(quest: FarmQuest) = easy.getOrPut(quest) { game.isEasy(quest) }

    private fun FarmQuest.gives(item: String) = (drops[item] ?: 0.0) >= MIN_DROP

    /** Which share of what is missing it brings, for its price */
    private fun value(quest: FarmQuest, items: Map<String, Int>) =
        items.entries.sumOf { (key, need) -> min(quest.drops[key] ?: 0.0, need.toDouble()) / need } /
            (quest.ap + AP_FOR_A_BATTLE)

    private companion object {
        /** To read the account takes about as long as a battle. */
        const val DAILY_TIMES = 3
        const val MAX_TIMES = 10

        /** What comes less often than once in twenty clears is not farmed. */
        const val MIN_DROP = .05
    }
}
