package io.github.fate_grand_automata.scripts.fgagent.growth

import io.github.fate_grand_automata.scripts.contract.NextAnswer
import io.github.fate_grand_automata.scripts.contract.NextQuestion
import io.github.fate_grand_automata.scripts.contract.NextStep
import io.github.fate_grand_automata.scripts.contract.NoAnswerException
import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import io.github.fate_grand_automata.scripts.fgagent.account.SummonKind

/**
 * What the player allows after a lost battle.
 *
 * @param maxDefeats how many lost tries of one battle to go on from. 0 = none
 * @param mayRaise whether embers and QP may be used for levels. Without that nothing is farmed for it either
 * @param mayUseMaterials the same for ascensions and skills
 * @param summons what else may be used, in this order, if nobody can be raised
 */
data class ComebackRules(
    val maxDefeats: Int,
    val mayRaise: Boolean,
    val mayUseMaterials: Boolean = false,
    val summons: List<SummonKind> = emptyList(),
)

/** What [Comeback] needs of the game. Every step ends where the next one can start. */
interface ComebackGame : SummonGame {
    /** Leaves the lost battle. Its AP is gone, and nothing else is taken. */
    fun withdraw()

    /**
     * Asks a model what to do next, see [NextQuestion]. What it says has passed the checks of the contract.
     *
     * @throws NoAnswerException if there is no valid answer
     */
    fun ask(
        battle: String,
        wonIn: Int?,
        losses: Int,
        mayRaise: Boolean,
        mayUseMaterials: Boolean,
        summon: SummonKind?,
        banners: List<List<Int>>?,
    ): NextAnswer

    /** Of the best card of this servant, as far as is known */
    fun level(servant: Int): Int

    /**
     * Uses embers and QP, and reads what has changed of the account.
     *
     * @return `false` if there is no such card in the game, so that nothing was used
     */
    fun raise(servant: Int, level: Int): Boolean

    /** One level of a skill, from 1. @return `false` if the game doesn't offer it at the known price. Nothing was used then */
    fun raiseSkill(servant: Int, level: Int, skill: Int): Boolean

    /** @return like that of [raiseSkill] */
    fun ascend(servant: Int, level: Int): Boolean

    /** Reads servants that are new or were raised. */
    fun readChanges()

    /** Counts the embers. They are cards in the list of servants. */
    fun readEmbers()

    /** Reads QP and all items. */
    fun readItems()

    /**
     * Opens the hardest daily quest up to this level, up to the choice of a support.
     *
     * @param classes of training grounds, the best first
     * @return `null` if there is none today
     */
    fun openDaily(kind: DailyQuest.Kind, level: Int, classes: List<String>): DailyQuest?

    /** To where the story goes on */
    fun toStory()
}

/**
 * Goes on with the story after a lost battle: withdraws, asks a model what to do, and raises or farms until it says to
 * fight. The party model then chooses the friend and the party anew, so a servant who was raised can take part.
 *
 * It never revives the party. This is `harness/story_run.py` in FGAgent.
 *
 * The daily quests are played by the script, like every battle. So [prepare] can end with one of them open, and has to be
 * called again when that battle is over.
 */
class Comeback(private val rules: ComebackRules, private val game: ComebackGame) {
    /** Why it does not try again */
    enum class End {
        /** The screen of the defeat stays for the player. */
        Stays,

        /** Nothing that can be done now makes the battle easy enough. */
        TooHard,

        /** Raising somebody would help, but the player has not allowed it. */
        NotAllowed,

        /** It was tried, but nothing has changed. */
        RaiseFailed,
        NoDailyQuest,
    }

    private val summoning = Summoning(rules.summons, game)

    /** Whether raising has not worked before a defeat. The rest of the run goes on without it, as it is won anyway. */
    private var isStopped = false

    /** Lost tries of each battle */
    private val tries = mutableMapOf<String, Int>()

    /** The same, since somebody was raised */
    private val losses = mutableMapOf<String, Int>()

    /** What all of this is for. `null` while the story goes on */
    private var battle: String? = null

    /** What is being played instead of the story */
    private var farm: DailyQuest? = null

    /** Servants raised and quests farmed since the defeat */
    private var steps = 0

    /** Daily quests are only played below this level, because this one was lost. */
    private var tooHard = Int.MAX_VALUE

    /** Who should have been raised the last time, but was not */
    private var stuck: Int? = null

    val isUnderway get() = battle != null

    /** For the report */
    var defeats = 0
        private set
    var farmed = 0
        private set
    val raised = mutableListOf<Int>()

    /** How many times ten with Friend Points, and [quartzSummons] = how many times eleven with Saint Quartz */
    val summons get() = summoning.tens
    val quartzSummons get() = summoning.elevens

    /**
     * After a defeat, while its screen is still there.
     *
     * @param lost the battle of the story, `null` if it isn't known or can't be won by raising somebody
     */
    fun onDefeat(lost: String?): End? {
        farm?.let {
            game.log("The daily quest of level ${it.level} was lost")
            tooHard = it.level!!
            farm = null
            game.withdraw()
            return null
        }

        defeats++
        if (lost == null) return End.Stays
        val tried = tries[lost] ?: 0
        if (tried >= rules.maxDefeats) {
            game.log("Lost $lost, and that is enough: $tried of ${rules.maxDefeats} tries were used")
            return End.Stays
        }
        tries[lost] = tried + 1
        losses[lost] = (losses[lost] ?: 0) + 1
        game.log("Lost $lost, try ${tried + 1} of ${rules.maxDefeats}")
        // Not before it is clear that this leads on: afterwards the player can't revive the party any more
        val answer = plan(lost)
        (answer.step as? NextStep.GiveUp)?.let {
            logStep(answer)
            return stop(it)
        }
        game.withdraw()
        battle = lost
        steps = 0

        return null
    }

    /**
     * Gets ready for the next try, from a screen of the menus. Afterwards either the story goes on, or a daily quest is open.
     */
    fun prepare(): End? {
        val battle = battle ?: return null
        farm?.let(::onFarmed)
        while (steps < MAX_STEPS) {
            steps++
            val answer = plan(battle)
            logStep(answer)
            when (val step = answer.step) {
                NextStep.Fight -> return fight()
                is NextStep.GiveUp -> return stop(step)
                is NextStep.Summon -> summon(battle)
                is NextStep.Farm -> return open(step)
                else -> raise(battle, step)?.let { return it }
            }
        }
        game.log("$MAX_STEPS steps have not been enough for this battle")

        return End.TooHard
    }

    /**
     * After a battle that was won, from a screen of the menus: raises those who need it for battles like that one. A strong friend can
     * win for weak servants, so without this nobody would be raised before the first defeat, and battles would take longer and longer.
     *
     * Only what is there already is used: nothing is farmed or summoned.
     *
     * @param turns how many it took
     */
    fun grow(won: String, turns: Int) {
        if (isUnderway || isStopped || !rules.mayRaise) return
        for (raises in 0..MAX_RAISES) {
            if (raises == MAX_RAISES) {
                showLastRaise(won, turns)
                break
            }
            val answer = ask(won, rules.mayRaise, rules.mayUseMaterials, wonIn = turns)
            logStep(answer)
            if (answer.step == NextStep.Fight) break
            if (raise(won, answer.step) != null) {
                stopGrowing()
                break
            }
        }
        game.toStory()
    }

    /**
     * Nothing is allowed any more. It is only asked so the model sees what became of the last one, and the story goes on
     * without an answer too.
     */
    private fun showLastRaise(won: String, turns: Int) {
        try {
            logStep(ask(won, mayRaise = false, mayUseMaterials = false, wonIn = turns))
        } catch (e: NoAnswerException) {
            game.log("Nobody else is raised now: ${e.message}")
        }
    }

    /** Nobody is raised any more before a defeat. */
    fun stopGrowing() {
        isStopped = true
        game.log("Raising did not work, so this run goes on without it until a battle is lost")
    }

    private fun plan(battle: String) =
        ask(battle, rules.mayRaise, rules.mayUseMaterials, summon = summoning.next(battle))

    private fun ask(
        battle: String,
        mayRaise: Boolean,
        mayUseMaterials: Boolean,
        wonIn: Int? = null,
        summon: SummonKind? = null,
        banners: List<List<Int>>? = null,
    ) = game.ask(battle, wonIn, losses[battle] ?: 0, mayRaise, mayUseMaterials, summon, banners)
        .also { it.notes.forEach(game::log) }

    private fun logStep(answer: NextAnswer) {
        if (answer.note.isNotEmpty()) game.log(answer.note)
    }

    private fun stop(step: NextStep.GiveUp) = if (step.isForbidden) End.NotAllowed else End.TooHard

    private fun fight(): End? {
        battle = null
        game.toStory()

        return null
    }

    /** Who comes can be raised, or be in the party of the next try. */
    private fun summon(battle: String) {
        val kind = checkNotNull(summoning.next(battle)) { "Nothing may be summoned" }
        val isDone = summoning.summon(kind, battle) { banners ->
            // Any other step means that none of them is worth it
            val answer = ask(battle, rules.mayRaise, rules.mayUseMaterials, summon = kind, banners = banners)

            (answer.step as? NextStep.Summon)?.also { logStep(answer) }?.banner
        }
        if (!isDone) return
        game.readChanges()
        game.readEmbers()
        losses[battle] = 0
    }

    private fun raise(battle: String, step: NextStep): End? {
        val (servant, isDone) = when (step) {
            is NextStep.RaiseLevel -> return raiseLevel(battle, step.servant)

            is NextStep.Ascend -> step.servant to game.ascend(step.servant, game.level(step.servant))

            is NextStep.RaiseSkill ->
                step.servant to game.raiseSkill(step.servant, game.level(step.servant), step.skill)

            else -> error("$step raises nobody")
        }
        if (isDone) return onRaised(battle, servant)
        failed(servant, game::readItems)?.let { return it }
        // The servant may have changed as well
        game.readChanges()

        return null
    }

    private fun raiseLevel(battle: String, servant: Int): End? {
        val before = game.level(servant)
        val isDone = game.raise(servant, before)
        val after = game.level(servant)
        if (!isDone && after != before) {
            game.log("No.$servant was at level $after already, not $before")
            return null
        }
        if (after <= before) {
            game.log("No.$servant was to be raised, but is still at level $before")
            // There may be fewer embers than was thought
            return failed(servant, game::readEmbers)
        }
        game.log("Raised No.$servant: level $before -> $after")

        return onRaised(battle, servant)
    }

    private fun onRaised(battle: String, servant: Int): End? {
        stuck = null
        raised += servant
        losses[battle] = 0

        return null
    }

    /** What is known of the account may be out of date. The second time in a row it is something else. */
    private fun failed(servant: Int, read: () -> Unit): End? {
        if (stuck == servant) return End.RaiseFailed
        stuck = servant
        read()

        return null
    }

    private fun open(step: NextStep.Farm): End? {
        val level = DailyQuest.LEVELS.lastOrNull { it <= step.maxLevel && it < tooHard } ?: return End.TooHard
        farm = game.openDaily(step.kind, level, step.classes) ?: return End.NoDailyQuest
        game.log("Daily quest: ${step.kind.name} Lv.${farm?.level}")

        return null
    }

    /** Nobody sees the end of every battle, so all count that were not lost. */
    private fun onFarmed(quest: DailyQuest) {
        farm = null
        farmed++
        if (quest.kind == DailyQuest.Kind.Embers) game.readEmbers() else game.readItems()
    }

    private companion object {
        const val MAX_STEPS = 12

        /** Between two battles that are won. Each takes about a minute, and there is another chance after the next one. */
        const val MAX_RAISES = 3
    }
}
