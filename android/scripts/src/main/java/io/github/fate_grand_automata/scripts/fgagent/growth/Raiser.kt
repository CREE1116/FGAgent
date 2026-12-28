package io.github.fate_grand_automata.scripts.fgagent.growth

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest

/** What it takes to raise servants in the game. Every step ends where the next one can start. */
interface RaiseGame {
    /**
     * What Trismegistus says about this battle.
     *
     * @param mayUseMaterials without that it looks for another way than ascensions and skills
     * @throws IllegalArgumentException if it can't say anything
     */
    fun advise(battle: String, losses: Int, mayUseMaterials: Boolean): GrowthAdvice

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

    fun log(text: String)
}

/** Raises whom Trismegistus has named, and notices if that leads nowhere. */
internal class Raiser(private val game: RaiseGame) {
    enum class Result {
        Raised,

        /** Nothing was used. The account was read again, so another advice may help. */
        Outdated,

        /** The same as the last time, and reading the account did not help */
        Failed,
    }

    /** For the report */
    val raised = mutableListOf<Int>()

    /** Who should have been raised the last time, but was not */
    private var stuck: Int? = null

    fun raise(advice: GrowthAdvice): Result {
        val servant = advice.servant!!
        val level = advice.level!!
        if (!advice.takesMaterials) return raise(servant, level)
        val isDone =
            if (advice.isAscension) game.ascend(servant, level) else game.raiseSkill(servant, level, advice.skill!!)
        if (isDone) return done(servant)
        val result = failed(servant, game::readItems)
        // The servant may have changed as well
        if (result != Result.Failed) game.readChanges()

        return result
    }

    private fun raise(servant: Int, level: Int): Result {
        val before = game.level(servant)
        val isDone = game.raise(servant, level)
        val after = game.level(servant)
        if (!isDone && after != before) {
            game.log("No.$servant was at level $after already, not $before")
            return Result.Outdated
        }
        if (after <= before) {
            game.log("No.$servant was to be raised, but is still at level $before")
            // There may be fewer embers than was thought
            return failed(servant, game::readEmbers)
        }
        game.log("Raised No.$servant: level $before -> $after")

        return done(servant)
    }

    private fun done(servant: Int): Result {
        stuck = null
        raised += servant

        return Result.Raised
    }

    /** What is known of the account may be out of date. The second time in a row it is something else. */
    private fun failed(servant: Int, read: () -> Unit): Result {
        if (stuck == servant) return Result.Failed
        stuck = servant
        read()

        return Result.Outdated
    }
}

internal val GrowthAdvice.takesMaterials
    get() = isAscension || action == GrowthAction.SkillUp || action == GrowthAction.FarmMaterials

/** For the log */
internal val GrowthAdvice.name
    get() = listOfNotNull(
        action.key,
        servant?.let { "No.$it Lv.$level" },
        skill?.let { "skill $it" },
        "ascension".takeIf { isAscension },
    ).joinToString(" ")
