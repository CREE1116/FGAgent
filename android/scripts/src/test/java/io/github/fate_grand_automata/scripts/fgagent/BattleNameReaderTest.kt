package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.hud.BattleHudLayout
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import io.github.fate_grand_automata.scripts.hud.HudArea
import io.github.fate_grand_automata.scripts.hud.round
import io.github.lib_automata.Location
import io.github.lib_automata.Pixels
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BattleNameReaderTest {
    private val reader = BattleNameReader(NAMES)

    /** The game writes with another font, so real names fit less than these, but as much better than all others. */
    @TestFactory
    fun `every name on a dark and on a bright battlefield`() = listOf(10, 105).map { ground ->
        DynamicTest.dynamicTest("$ground") {
            val read = NAMES.numbers.keys.withIndex()
                .associate { (i, name) -> name to reader.read(drawn(name, ground, i % BattleNames.THIRDS), AREA) }
            // Of two names that look alike, both are possible, and it is rather nobody than somebody else
            val wrong = read.filter { (name, numbers) ->
                numbers.isNotEmpty() && !numbers.containsAll(NAMES.numbers.getValue(name))
            }
            val unclear = read.filter { (name, numbers) -> numbers != NAMES.numbers.getValue(name) }

            assertEquals(emptyMap(), wrong)
            assertTrue(unclear.size <= read.size / 100, "$unclear")
        }
    }

    @Test
    fun `forms of the same servant share a name`() {
        val read = reader.read(drawn("알트리아", 60), AREA)

        assertTrue(read.size > 1)
        assertContains(read, 2)
    }

    @Test
    fun `an ascension can have another name`() {
        assertEquals(setOf(312), reader.read(drawn("요정기사 랜슬롯", 60), AREA))
        assertEquals(setOf(312, 390), reader.read(drawn("멜뤼진", 60), AREA))
    }

    @Test
    fun `nobody has this name`() {
        for (name in listOf("아시야 도만 아시야", "헤라스", "쿠 훌린 도만")) {
            assertEquals(emptySet(), reader.read(drawn(name, 105), AREA), name)
        }
    }

    @Test
    fun `nothing is written there`() {
        assertEquals(emptySet(), reader.read(drawn("", 105), AREA))
        assertEquals(emptySet(), reader.read(drawn("", 0), AREA))
        // Not all of it is on the screen
        assertEquals(emptySet(), reader.read(drawn("헤라클레스", 0), HudArea(200.0, 0.0, 320.0, 64.0)))
    }

    /** Screenshots with every kind of ground: a dark room, a green forest, a bright beach, and while the screen fades in, on both shapes of screens */
    @TestFactory
    fun screens() = BattleSamples.local(File("src/test/resources/battle-names/expected.tsv")).readLines().map { line ->
        val (file, places) = line.split('\t')
        val names = line.split('\t').drop(2)

        DynamicTest.dynamicTest(file) {
            val screen = BattleSamples.screen(
                File("src/test/resources/battle-names/$file"),
                RunActivity.Battle,
            )
            val layout = layout(places)
            for ((slot, name) in names.withIndex()) {
                val fits = reader.fits(screen, layout.allyName(slot))
                val read = reader.read(screen, layout.allyName(slot))

                println(
                    "$file $slot $name: " +
                        fits.take(3).joinToString { "%s %.2f %.2f".format(it.name, it.score, it.worst) },
                )
                when {
                    name == "-" -> assertEquals(emptySet(), read)

                    // It fades in, so it is looked at again
                    read.isEmpty() -> assertContains(FADING, file)

                    else -> assertEquals(NAMES.numbers[name], read)
                }
            }
        }
    }

    /** In beach-start.png is the costume of Ashiya Douman, whose face there looks more like that of others */
    @TestFactory
    fun `figure and name together`() =
        BattleSamples.local(File("src/test/resources/battle-names/expected.tsv")).readLines()
            .map { line ->
                val (file, places) = line.split('\t')
                val names = line.split('\t').drop(2)

                DynamicTest.dynamicTest(file) {
                    val screen = BattleSamples.screen(File("src/test/resources/battle-names/$file"), RunActivity.Battle)
                    for ((slot, name) in names.withIndex()) {
                        if (name == "-") continue
                        val seen = FIGURES.find(screen, layout(places), slot)

                        println("$file $slot $name: ${seen.name}, looks like ${seen.closest}, ${seen.isByName}")
                        if (seen.name == null) {
                            assertContains(FADING, file)
                        } else {
                            assertContains(NAMES.numbers.getValue(name), seen.name.toInt())
                        }
                    }
                }
            }

    private companion object {
        val FIGURES by lazy {
            BattleFigures(
                FigureFinder(FaceBook(ASSETS.resolve("faces/faces.bin").readBytes()), FigureFinder.BATTLE),
                BattleNameReader(NAMES),
            )
        }
        val AREA = HudArea(0.0, 0.0, 320.0, 64.0)
        val FADING = setOf("debug_run2-turn_01_battle.png")
        val ASSETS = File("../app/src/main/assets")
        val NAMES by lazy {
            BattleNames(
                ASSETS.resolve("account/battle_names.json").readText(),
                QuestLetters(ASSETS.resolve("faces/name_letters.bin").readBytes()),
            )
        }

        fun layout(text: String): BattleHudLayout {
            val values = text.split(' ').map { it.toInt() }
            val points = values.subList(1, 9).chunked(2) { (x, y) -> Location(x, y) }

            return BattleHudLayout(values[0] == 1, points.take(3), points[3], values[9])
        }

        /** The name as the game would write it, on a ground of one brightness, 160 pixels wide */
        fun drawn(name: String, ground: Int, third: Int = 0): Pixels {
            val width = 160
            val height = 32
            val values = FloatArray(width * height) { ground.toFloat() }
            val letters = NAMES.letters
            val size = NameLine.SIZE
            val natural = name.sumOf { if (it == ' ') 0.36 else letters[it].advance } * size
            val share = min(141 / max(natural, 1.0), 1.0)
            var x = 8 - (name.firstOrNull()?.let { letters[it].left } ?: 0.0) * size * share
            for (char in name) {
                if (char == ' ') {
                    x += 0.36 * size * share
                    continue
                }
                val letter = letters[char]
                val picture = NAMES.picture(char, ground / 255f, third, share)
                val left = (x + (letter.left * size - 3) * share).round()
                val top = (height - picture.height) / 2
                for (y in 0 until picture.height) {
                    for (i in 0 until picture.width) {
                        val at = (top + y) * width + left + i
                        // What a letter doesn't cover is the ground, also where the edges of two letters meet
                        if (left + i in 0 until width) {
                            val new = picture[i, y]
                            if (kotlin.math.abs(new - ground) > kotlin.math.abs(values[at] - ground)) values[at] = new
                        }
                    }
                }
                x += letter.advance * size * share
            }

            return Pixels(width, height, ByteArray(values.size * 3) { values[it / 3].toInt().toByte() })
        }
    }
}
