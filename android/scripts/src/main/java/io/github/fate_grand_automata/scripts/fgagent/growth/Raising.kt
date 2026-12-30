package io.github.fate_grand_automata.scripts.fgagent.growth

import io.github.fate_grand_automata.scripts.contract.Ahead
import io.github.fate_grand_automata.scripts.contract.NextAnswer
import io.github.fate_grand_automata.scripts.contract.NextStep
import io.github.fate_grand_automata.scripts.contract.NoAnswerException
import io.github.fate_grand_automata.scripts.fgagent.FarmQuest
import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest

/** What [Raising] needs of the game */
interface RaisingGame : RaiseGame {
    /** All that can be farmed now. This looks at the Terminal, from any menu. */
    fun quests(): List<FarmQuest>

    /** Reads what was never read of the account, from the Terminal. */
    fun readAccount()

    /** The battles of the story to get strong enough for, in order */
    fun goals(): List<String>

    /**
     * Asks a model what to do next for this battle, see [Ahead]. What it says has passed the checks of the contract.
     *
     * @throws NoAnswerException if there is no valid answer
     */
    fun ask(battle: String, ahead: Ahead): NextAnswer

    /** Opens it up to the choice of a support. @return `false` if it isn't there now */
    fun open(quest: FarmQuest): Boolean
}

/**
 * Raises servants without a lost battle: a model says for one battle of the story after the other whom to raise, and what to farm
 * for that.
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

    /** Daily quests for these are only played below these levels: harder ones were lost, or are not there. */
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
            val answer = game.ask(goal, Ahead(quests.toList(), DAILIES.filter { levelOf(it) != null }.toSet()))
            (answer.notes + answer.note).filter { it.isNotEmpty() }.forEach(game::log)
            when (val step = answer.step) {
                NextStep.Fight, is NextStep.GiveUp -> goals.removeFirst()
                is NextStep.Farm -> farm = daily(step)
                is NextStep.Collect -> farm = collect(step)
                else -> raise(step)
            }
            if (farm != null) return true
        }
    }

    private fun raise(step: NextStep) {
        if (raiser.raise(step) != Raiser.Result.Failed) return
        game.log("Nobody is raised any more, as the game does not do it")
        goals.clear()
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

    /** The hardest one up to [highest] that was not lost */
    private fun levelOf(kind: DailyQuest.Kind, highest: Int = Int.MAX_VALUE) =
        DailyQuest.LEVELS.lastOrNull { it <= highest && it < (tooHard[kind] ?: Int.MAX_VALUE) }

    /** `null` if there is none. It is not asked for again then */
    private fun daily(step: NextStep.Farm): Farm? {
        val kind = step.kind
        val level = levelOf(kind, step.maxLevel)
        val quest = level?.let { game.openDaily(kind, it, emptyList()) }
        if (quest == null) {
            tooHard[kind] = 0
            return null
        }
        game.log("Daily quest: ${kind.name} Lv.${quest.level}")

        return Farm(kind, quest.level, quest = null, DAILY_TIMES) { game.openDaily(kind, level, emptyList()) != null }
    }

    private fun collect(step: NextStep.Collect): Farm? {
        val quest = step.quest
        if (!game.open(quest)) {
            quests -= quest
            return null
        }

        return Farm(DailyQuest.Kind.Training, level = null, quest, step.times) { game.open(quest) }
    }

    private companion object {
        /** To read the account takes about as long as a battle. */
        const val DAILY_TIMES = 3
        val DAILIES = listOf(DailyQuest.Kind.Embers, DailyQuest.Kind.Qp)
    }
}
