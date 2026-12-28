package io.github.fate_grand_automata.scripts.fgagent.growth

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
interface ComebackGame :
    SummonGame,
    RaiseGame {
    /** Leaves the lost battle. Its AP is gone, and nothing else is taken. */
    fun withdraw()

    /** To where the story goes on */
    fun toStory()

    override fun log(text: String)
}

/**
 * Goes on with the story after a lost battle: withdraws, asks Trismegistus what to do, and raises or farms until it says to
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

    private val raiser = Raiser(game)
    private val summoning = Summoning(rules.summons, game)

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

    val isUnderway get() = battle != null

    /** For the report */
    var defeats = 0
        private set
    var farmed = 0
        private set
    val raised: List<Int> get() = raiser.raised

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
        (plan(lost) as? Plan.Stop)?.let { return it.end }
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
            when (val plan = plan(battle)) {
                is Plan.Stop -> return plan.end

                is Plan.Fight -> return fight(plan.advice)

                is Plan.Summon -> summon(plan.kind, battle)

                is Plan.Prepare -> {
                    game.log("Before the next try: ${plan.advice.name}")
                    if (plan.advice.servant == null) return open(plan.advice)
                    raise(battle, plan.advice)?.let { return it }
                }
            }
        }
        game.log("$MAX_STEPS steps have not been enough for this battle")

        return End.TooHard
    }

    private sealed class Plan {
        class Fight(val advice: GrowthAdvice) : Plan()
        class Prepare(val advice: GrowthAdvice) : Plan()
        class Summon(val kind: SummonKind) : Plan()
        class Stop(val end: End) : Plan()
    }

    private fun plan(battle: String): Plan {
        val advice = ask(battle, rules.mayUseMaterials)

        return when {
            advice.action == GrowthAction.Fight -> Plan.Fight(advice)
            advice.helps && advice.isAllowed -> Plan.Prepare(advice)
            advice.state.win >= RETRY_WIN -> Plan.Fight(advice)
            else -> summoning.next(battle)?.let(Plan::Summon) ?: Plan.Stop(end(advice, battle))
        }
    }

    private fun ask(battle: String, mayUseMaterials: Boolean) =
        game.advise(battle, losses[battle] ?: 0, mayUseMaterials)

    /** Why it is no use to go on from here */
    private fun end(advice: GrowthAdvice, battle: String): End {
        // It was not asked about them
        val other = if (advice.helps || rules.mayUseMaterials) advice else ask(battle, true)
        if (other.helps && other.action != GrowthAction.Fight && !other.isAllowed) {
            game.log("${other.name} would help, but the settings do not allow it")
            return End.NotAllowed
        }
        game.log("Nothing that can be done now helps much: expected chance to win ${other.state.percent}%")

        return End.TooHard
    }

    private val GrowthAdvice.isAllowed get() = if (takesMaterials) rules.mayUseMaterials else rules.mayRaise
    private val GrowthState.percent get() = (win * 100).toInt()

    private fun fight(advice: GrowthAdvice): End? {
        game.log("Trying again: expected chance to win ${advice.state.percent}%")
        battle = null
        game.toStory()

        return null
    }

    /** Who comes can be raised, or be in the party of the next try. */
    private fun summon(kind: SummonKind, battle: String) {
        if (!summoning.summon(kind, battle)) return
        game.readChanges()
        game.readEmbers()
        losses[battle] = 0
    }

    private fun raise(battle: String, advice: GrowthAdvice): End? {
        when (raiser.raise(advice)) {
            Raiser.Result.Raised -> losses[battle] = 0
            Raiser.Result.Outdated -> Unit
            Raiser.Result.Failed -> return End.RaiseFailed
        }

        return null
    }

    private fun open(advice: GrowthAdvice): End? {
        val kind = when (advice.action) {
            GrowthAction.FarmQp -> DailyQuest.Kind.Qp
            GrowthAction.FarmMaterials -> DailyQuest.Kind.Training
            else -> DailyQuest.Kind.Embers
        }
        val level = DailyQuest.LEVELS.lastOrNull { it <= advice.farmLevel && it < tooHard } ?: return End.TooHard
        farm = game.openDaily(kind, level, advice.classes) ?: return End.NoDailyQuest
        game.log("Daily quest: ${kind.name} Lv.${farm?.level}")

        return null
    }

    /** Nobody sees the end of every battle, so all count that were not lost. */
    private fun onFarmed(quest: DailyQuest) {
        farm = null
        farmed++
        if (quest.kind == DailyQuest.Kind.Embers) game.readEmbers() else game.readItems()
    }

    private companion object {
        /** Sheba is too hopeful there, but the only other way is to give up. `harness/story_run.py` has the numbers. */
        const val RETRY_WIN = 0.5
        const val MAX_STEPS = 12
    }
}
