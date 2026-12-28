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
interface ComebackGame : SummonGame {
    /** Leaves the lost battle. Its AP is gone, and nothing else is taken. */
    fun withdraw()

    /**
     * What Trismegistus says about this battle.
     *
     * @param mayUseMaterials without that it looks for another way than ascensions and skills
     * @param isUseful who may be raised, by collection number
     * @throws IllegalArgumentException if it can't say anything
     */
    fun advise(battle: String, losses: Int, mayUseMaterials: Boolean, isUseful: (Int) -> Boolean): GrowthAdvice

    /**
     * Whether this servant would be in the front line of this battle, beside a friend.
     *
     * @param isRaised as strong as it can get, instead of as it is now
     */
    fun wouldFight(battle: String, servant: Int, isRaised: Boolean): Boolean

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

    /** Who was raised after a battle that was won, but is still too weak for the front line. Nobody else comes before that is done. */
    private var unfinished: Int? = null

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

    /**
     * After a battle that was won, from a screen of the menus: raises those who need it for battles like that one. A strong friend can
     * win for weak servants, so without this nobody would be raised before the first defeat, and battles would take longer and longer.
     *
     * Trismegistus sees the own servants without a friend. So nobody is raised who would not fight beside one either. Only what is there
     * already is used: nothing is farmed or summoned.
     *
     * @param isSlow whether it took many turns. Then a servant is also raised if that only makes it quicker
     */
    fun grow(won: String, isSlow: Boolean) {
        if (isUnderway || isStopped || !rules.mayRaise) return
        for (step in 1..MAX_RAISES) {
            val advice = askForFront(won)
            val next = advice.toFinish()
                ?: advice.takeIf { it.servant != null && it.helps && it.isAllowed }
                ?: advice.takeIf { isSlow }?.quicker(won)
            if (next == null) {
                game.log(
                    "Nobody is raised now: Trismegistus says ${advice.name}, " +
                        "and without a friend the chance to win is ${advice.state.percent}%",
                )
                break
            }
            game.log(
                "Before the next battle: ${next.name}. Without a friend the chance to win is ${advice.state.percent}%",
            )
            if (raise(won, next) != null) {
                stopGrowing()
                break
            }
            unfinished = next.servant?.takeUnless { game.wouldFight(won, it, isRaised = false) }
        }
        game.toStory()
    }

    /** Nobody is raised any more before a defeat. */
    fun stopGrowing() {
        isStopped = true
        game.log("Raising did not work, so this run goes on without it until a battle is lost")
    }

    /** The one of the party whose levels shorten a battle the most, for one that is won anyway */
    private fun GrowthAdvice.quicker(battle: String) = state.candidates
        .filter { it.isInParty && it.canLevel && it.level < it.naturalLevel && it.levelStrength >= MIN_QUICKER }
        .sortedByDescending { it.levelStrength }
        .firstOrNull { game.wouldFight(battle, it.servant, isRaised = true) }
        ?.let { levels(it) }

    private fun GrowthAdvice.toFinish() =
        state.candidates.find { it.servant == unfinished && it.canLevel }?.let { levels(it) }

    private fun GrowthAdvice.levels(candidate: GrowthCandidate) = copy(
        action = GrowthAction.LevelUp,
        servant = candidate.servant,
        level = candidate.level,
        isAscension = false,
        gain = candidate.levelWin,
        helps = true,
        skill = null,
        classes = emptyList(),
    )

    private sealed class Plan {
        class Fight(val advice: GrowthAdvice) : Plan()
        class Prepare(val advice: GrowthAdvice) : Plan()
        class Summon(val kind: SummonKind) : Plan()
        class Stop(val end: End) : Plan()
    }

    private fun plan(battle: String): Plan {
        // The reserve fights as well in a battle that is hard, so if nobody is left for the front line, anybody will do
        var isSomebodyLeftOut = false
        val first = askForFront(battle) { isSomebodyLeftOut = true }
        val advice = if (isSomebodyLeftOut && (first.servant == null || !first.helps || !first.isAllowed)) {
            ask(battle, rules.mayUseMaterials)
        } else {
            first
        }

        return when {
            advice.action == GrowthAction.Fight -> Plan.Fight(advice)
            advice.helps && advice.isAllowed -> Plan.Prepare(advice)
            advice.state.win >= RETRY_WIN -> Plan.Fight(advice)
            else -> summoning.next(battle)?.let(Plan::Summon) ?: Plan.Stop(end(advice, battle))
        }
    }

    private fun ask(battle: String, mayUseMaterials: Boolean) =
        game.advise(battle, losses[battle] ?: 0, mayUseMaterials) { true }

    /** Only for those who would fight in the front line. @param leftOut is called for each of the others */
    private fun askForFront(battle: String, leftOut: () -> Unit = {}) =
        game.advise(battle, losses[battle] ?: 0, rules.mayUseMaterials) {
            game.wouldFight(battle, it, isRaised = true).also { goes -> if (!goes) leftOut() }
        }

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

    private val GrowthAdvice.takesMaterials
        get() = isAscension || action == GrowthAction.SkillUp || action == GrowthAction.FarmMaterials
    private val GrowthAdvice.isAllowed get() = if (takesMaterials) rules.mayUseMaterials else rules.mayRaise
    private val GrowthAdvice.name
        get() = listOfNotNull(
            action.key,
            servant?.let { "No.$it Lv.$level" },
            skill?.let { "skill $it" },
            "ascension".takeIf { isAscension },
        ).joinToString(" ")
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
        val servant = advice.servant!!
        val level = advice.level!!
        if (!advice.takesMaterials) return raise(battle, servant, level)
        val isDone =
            if (advice.isAscension) game.ascend(servant, level) else game.raiseSkill(servant, level, advice.skill!!)
        if (isDone) return onRaised(battle, servant)
        failed(servant, game::readItems)?.let { return it }
        // The servant may have changed as well
        game.readChanges()

        return null
    }

    private fun raise(battle: String, servant: Int, level: Int): End? {
        val before = game.level(servant)
        val isDone = game.raise(servant, level)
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

        /** Between two battles that are won. Each takes about a minute, and there is another chance after the next one. */
        const val MAX_RAISES = 3

        /** Of the strength. In a battle of three waves, that is 8 turns instead of 12. */
        const val MIN_QUICKER = .02
    }
}
