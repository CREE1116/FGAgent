package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.QuestLetters
import io.github.fate_grand_automata.scripts.fgagent.RunActivity
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WeeklyMissionTest {
    private val assets = File("../app/src/main/assets")
    private val book = MissionBook(File(assets, "quests/missions.json").readText())
    private val letters = QuestLetters(File(assets, "quests/mission_letters.bin").readBytes())
    private val reader = WeeklyReader(
        letters,
        book,
        AccountSamples.pictures("missions"),
        AccountSamples.pictures("mission_digits"),
    )

    /** What the file says about each card: `goal done/wanted` */
    @TestFactory
    fun `missions of a real account`(): List<DynamicTest> = AccountSamples.each("weekly") { (file, expected) ->
        val cards = reader.read(AccountSamples.picture(file, RunActivity.NextQuest))
            .map { "${text(it.goal)} ${it.done}/${it.wanted}" }

        assertEquals(expected.split(" | "), cards)
    }

    private fun text(goal: MissionGoal?) = when (goal) {
        is MissionGoal.EnemyTrait -> "enemy:${goal.id}"
        is MissionGoal.EnemyClass -> "class:${goal.classes.joinToString("+")}"
        is MissionGoal.Servant -> "servant:${goal.id}"
        MissionGoal.Drops -> "drops"
        MissionGoal.All -> "all"
        null -> "?"
    }

    @Test
    fun `every sentence and every word can be drawn`() {
        val placeholder = Regex("""\{\w+\}""")

        for (sentence in book.sentences) {
            assertTrue(
                letters.hasAll(sentence.text.replace(placeholder, "")),
                sentence.text,
            )
        }
        for (word in book.traits.keys + book.classes.keys) assertTrue(letters.hasAll(word), word)
        assertTrue(letters.hasAll("0123456789"))
    }
}
