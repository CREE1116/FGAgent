package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.QuestAtlas
import io.github.fate_grand_automata.scripts.fgagent.QuestLetters
import io.github.fate_grand_automata.scripts.fgagent.RunActivity
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestMapTest {
    private val assets = File("../app/src/main/assets")
    private val atlas = QuestAtlas(File(assets, "quests/free_quests.json").readText())
    private val letters = QuestLetters(File(assets, "quests/letters.bin").readBytes())
    private val places = PlaceReader(letters)

    private fun war(number: Int) = atlas.wars.first { it.war == number }
    private fun picture(file: String) = AccountSamples.picture(file, RunActivity.NextQuest)

    @TestFactory
    fun `chapters on the Terminal`(): List<DynamicTest> = AccountSamples.each("chapters") { (file, expected) ->
        val reader = ChapterReader(AccountSamples.pictures("banners"))
        val seen = reader.read(picture(file))
        val chapters = expected.split(' ').associate { one ->
            one.split(':').map { it.toInt() }.let { (war, y) -> war to y }
        }

        assertEquals(chapters.keys, seen.keys)
        for ((war, y) in chapters) assertTrue(abs(seen.getValue(war) - y) <= 4, "$war at ${seen[war]}")
    }

    @Test
    fun `the labels tell where the map is`() {
        val picture = picture("map-01.png")
        val offset = assertNotNull(places.locate(picture, war(102).places))
        val seen = war(102).places.filter { places.shows(picture, it, offset) }.map { it.name }

        assertEquals(listOf("플로렌티아", "마실리아", "메디올라눔", "갈리아", "형태가 있는 섬"), seen)
        val (x, y) = offset.icon(war(102).places.first { it.name == "마실리아" })
        assertTrue(abs(x - 962) <= 6 && abs(y - 509) <= 6, "$x, $y")
        // Not with the names of another chapter
        assertNull(places.locate(picture, war(103).places))
    }

    @TestFactory
    fun `names that are nearly the same`() = listOf(
        Triple("map-03.png", -459, -719),
        Triple("map-04.png", -1033, -451),
        Triple("map-05.png", -285, -150),
    ).map { (file, x, y) ->
        DynamicTest.dynamicTest(file) {
            val offset = assertNotNull(places.locate(picture(file), war(100).places))
            assertTrue(abs(offset.x - x) <= 4 && abs(offset.y - y) <= 4, "$offset")
        }
    }

    /** Otherwise two labels do not tell where the map is */
    @Test
    fun `places with such names are not the same way from each other`() {
        fun String.isLike(other: String) = length == other.length && indices.count { this[it] != other[it] } <= 1

        for (war in atlas.wars) {
            for (map in war.places.groupBy { it.map }.values) {
                val ways = map.flatMap { a -> (map - a).map { b -> a to b } }
                for ((a, b) in ways) {
                    val same = (ways - (a to b)).filter { (c, d) ->
                        c.name.isLike(a.name) && d.name.isLike(b.name) &&
                            abs((d.x - c.x) - (b.x - a.x)) <= 7 && abs((d.y - c.y) - (b.y - a.y)) <= 7
                    }
                    assertEquals(emptyList(), same.map { (c, d) -> "${c.name}, ${d.name}" }, "${a.name}, ${b.name}")
                }
            }
        }
    }

    @Test
    fun `a quest in the list of a place`() {
        val picture = picture("map-02.png")
        val rows = FreeQuestReader(AccountSamples.pictures("free_quests")).rows(picture)
        val row = assertNotNull(places.row(picture, rows, "고대의 항구", emptyList()))

        assertEquals(1, rows.size)
        assertTrue(row.x in 1000..1110 && row.y in 260..310, "$row")
        assertNull(places.row(picture, rows, "여신의 동굴", emptyList()))
        assertNull(places.row(picture, rows, "대교", listOf("고대의 항구")))
    }

    @Test
    fun `all names can be drawn`() {
        for (war in atlas.wars) {
            for (place in war.places) {
                assertTrue(letters.hasAll(place.name), place.name)
                for (quest in place.quests) assertTrue(letters.hasAll(quest.name), quest.name)
            }
        }
    }
}
