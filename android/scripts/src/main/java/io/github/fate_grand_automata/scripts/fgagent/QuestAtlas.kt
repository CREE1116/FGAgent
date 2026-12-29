package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import io.github.fate_grand_automata.scripts.fgagent.account.MissionBook
import io.github.fate_grand_automata.scripts.fgagent.account.MissionGoal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A quest that can be cleared again and again, and which enemies it has */
sealed interface FarmQuest {
    val ap: Int

    /** How many there are of each class, and of each trait by its number at Atlas Academy */
    val classes: Map<String, Int>
    val traits: Map<Int, Int>

    /** How many of each material one clear brings on average, by its key in the catalog. Empty if nobody knows */
    val drops: Map<String, Double>

    /** For the log */
    val label: String

    /** A daily quest of the Chaldea Gate */
    data class Daily(
        val kind: DailyQuest.Kind,
        val className: String?,
        val level: Int,
        override val ap: Int,
        override val classes: Map<String, Int>,
        override val traits: Map<Int, Int>,
        override val drops: Map<String, Double> = emptyMap(),
    ) : FarmQuest {
        override val label get() = "$kind ${className.orEmpty()} Lv.$level"
    }

    /** A free quest on the map of a chapter */
    data class Free(val war: Int, val place: QuestAtlas.Place, val quest: QuestAtlas.Quest) : FarmQuest {
        override val ap get() = quest.ap
        override val classes get() = quest.classes
        override val traits get() = quest.traits
        override val drops get() = quest.drops
        override val label get() = "${quest.name} (${place.name}, $war)"
    }

    /** What clearing it once brings for a mission */
    fun brings(goal: MissionGoal): Int = when (goal) {
        is MissionGoal.EnemyTrait -> traits[goal.id] ?: 0

        is MissionGoal.EnemyClass -> goal.classes.sumOf { classes[it] ?: 0 }

        // If one of them is in the party. That shows afterwards
        is MissionGoal.Servant -> 1

        // Gems and pieces are what the training grounds are for
        MissionGoal.Drops -> if (this is Daily && kind == DailyQuest.Kind.Training) TRAINING_DROPS else 0

        MissionGoal.All -> 0
    }

    private companion object {
        /** A careful guess. The missions are read again anyway. */
        const val TRAINING_DROPS = 2
    }
}

/**
 * The free quests of the story, from `quests/free_quests.json`, which `python -m harness.missions update` makes.
 *
 * @throws IllegalArgumentException if it is something else
 */
class QuestAtlas(json: String) {
    @Serializable
    data class Quest(
        val id: Int,
        val name: String,
        val ap: Int,
        val level: Int,
        val classes: Map<String, Int>,
        val traits: Map<Int, Int>,
        val drops: Map<String, Double> = emptyMap(),
    )

    /** @param x on the map of the game, and [y], in its own pixels */
    @Serializable
    data class Place(val name: String, val map: Int, val x: Int, val y: Int, val quests: List<Quest>)

    @Serializable
    class War(val war: Int, val name: String, val places: List<Place>)

    /** In the order of the story */
    val wars: List<War> = Json { ignoreUnknownKeys = true }.decodeFromString(json)

    fun quests(wars: Set<Int>): List<FarmQuest> = this.wars.filter { it.war in wars }
        .flatMap { war ->
            war.places.flatMap { place -> place.quests.map { FarmQuest.Free(war.war, place, it) } }
        }
}

/** What the app knows about the master missions and the quests for them. All of it can be renewed without a new app. */
class MissionFiles(val book: MissionBook, val letters: QuestLetters, val atlas: QuestAtlas)
