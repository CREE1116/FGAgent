package io.github.fate_grand_automata.scripts.fgagent

import io.github.lib_automata.Location
import io.github.lib_automata.Pixels
import java.io.File
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Names of quests on rows that are drawn with the letters of the app, as nobody has a picture of all of them. */
class QuestNameTest {
    private val letters = QuestLetters(File("../app/src/main/assets/quests/letters.bin").readBytes())
    private val battles = File("../app/src/main/assets/story").listFiles()!!.sorted()
        .flatMap { StoryBattle.parse(it.readText()) }
    private val quests = QuestRowReader(letters, battles)

    /** Only the name, in white on blue. It starts at 577, 221 for a tap at [AT]. */
    private fun row(name: String): Pixels {
        val picture = letters.compose(name)
        val data = ByteArray(1280 * 720 * 3) { if (it % 3 == 0) 90 else 30 }
        for (y in 0 until picture.height) {
            for (x in 0 until picture.width) {
                val at = ((224 + y) * 1280 + 590 + x) * 3
                for (i in at until at + 3) data[i] = max(picture[x, y].toInt(), data[i].toInt()).toByte()
            }
        }

        return Pixels(1280, 720, data)
    }

    @Test
    fun `a blank in place of a word is part of the name`() {
        assertTrue(battles.any { it.name == WITH_BLANK })
        assertEquals(WITH_BLANK, quests.read(row(WITH_BLANK), AT)?.name)
    }

    @Test
    fun `all other names end at the same gap`() {
        val names = battles.map { it.name }.distinct()

        assertEquals(listOf(WITH_BLANK), names.filter { QuestRowReader.gap(it) != QuestRowReader.GAP })
        for (name in listOf("마슈의 특훈", "언노트  동트기 전")) {
            assertTrue(name in names)
            assertEquals(name, quests.read(row(name), AT)?.name)
        }
    }

    private companion object {
        const val WITH_BLANK = "설령, 그것이       라고 해도"
        val AT = Location(1000, 600)
    }
}
