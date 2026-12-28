package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.hud.BattleSamples
import io.github.lib_automata.Pixels
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The details of a servant, drawn from the samples of the app because a real screen shows somebody's account */
class DetailReaderTest {
    private val digits = AccountSamples.pictures("detail_digits")
    private val label = BattleSamples.asset("Kr/account/detail_skill.png")
    private val reader = DetailReader(MenuFinder(AccountSamples.pictures("account")), label, digits)

    private class Canvas {
        val data = ByteArray(1920 * 1080 * 3) { 45 }

        fun put(picture: Pixels, left: Double, top: Double) {
            for (y in 0 until picture.height) {
                for (x in 0 until picture.width) {
                    val i = ((top.roundToInt() + y) * 1920 + left.roundToInt() + x) * 3
                    data.fill(picture[x, y, 0].toByte(), i, i + 3)
                }
            }
        }

        /** @param color blue, green and red */
        fun fill(xs: IntRange, ys: IntRange, vararg color: Int) {
            for (y in ys) for (x in xs) for (c in 0..2) data[(y * 1920 + x) * 3 + c] = color[c].toByte()
        }

        val picture get() = MenuPicture(Pixels(1920, 1080, data))
    }

    private fun Canvas.number(text: String, x: Double) {
        var middle = x
        for (char in text) {
            if (char == ',') {
                middle += 6.6
                continue
            }
            val glyph = digits.getValue(if (char == '/') "slash" else "$char")
            put(glyph, middle - (glyph.width - 1) / 2.0, 530.4 - (glyph.height - 1) / 2.0)
            middle += 21.15
        }
    }

    private fun head(
        hp: String,
        atk: String,
        np: IntArray? = null,
        skills: List<IntArray> = emptyList(),
    ): DetailReader.Head? {
        val canvas = Canvas()
        canvas.put(BattleSamples.asset("Kr/account/detail_np.png"), 1140.0, 558.0)
        // "스킬" is yellow too
        canvas.fill(1435..1488, 563..597, 0, 200, 250)
        canvas.number(hp, 1218.75)
        canvas.number(atk, 1512.0)
        np?.let { canvas.fill(1222..1262, 560..600, *it) }
        skills.forEachIndexed { i, coin ->
            val x = 1545 + (52.5 * i).roundToInt()
            canvas.fill(x - 20..x + 20, 560..600, *coin)
        }

        return reader.head(canvas.picture)
    }

    @Test
    fun `Fous of every length are read up to the slash`() {
        for ((text, count) in mapOf(
            "0/1,000" to 0,
            "50/1,000" to 50,
            "467/1,000" to 467,
            "1,000/2,000" to 1000,
            "1,389/2,000" to 1389,
            "2,000/2,000" to 2000,
        )) {
            assertEquals(DetailReader.Head(count, 0, 0, 0), head(text, "0/1,000"), text)
            assertEquals(DetailReader.Head(0, count, 0, 0), head("0/1,000", text), text)
        }
        assertNull(head("7,000/2,000", "0/1,000"))
        assertNull(head("", "0/1,000"))
    }

    @Test
    fun `only golden coins are quests that were cleared`() {
        val gold = intArrayOf(54, 195, 230)
        val gray = intArrayOf(105, 105, 106)

        assertEquals(DetailReader.Head(0, 0, 1, 2), head("0/1,000", "0/1,000", gold, listOf(gold, gold, gray)))
        assertEquals(DetailReader.Head(0, 0, 0, 0), head("0/1,000", "0/1,000", gray, listOf(gray)))
        assertNull(reader.head(Canvas().picture))
    }

    @Test
    fun `an upgraded skill has triangles behind its name and not only in its text`() {
        val canvas = Canvas()
        val orange = intArrayOf(20, 150, 255)
        for ((number, y) in listOf(1 to 300, 2 to 506, 3 to 866)) {
            canvas.put(label, 790.0, y.toDouble())
            canvas.put(digits.getValue("skill_$number"), 874.0, y.toDouble())
            canvas.fill(1300..1330, y + 38..y + 65, *orange)
        }
        canvas.fill(1500..1524, 506..538, *orange)
        for (x in listOf(1500, 1545)) canvas.fill(x..x + 24, 866..898, *orange)

        assertEquals(mapOf(1 to 0, 2 to 1, 3 to 2), reader.skills(canvas.picture))
        assertEquals(emptyMap(), reader.skills(Canvas().picture))
    }

    /** In colour, where black is transparent. The codes hang over the upper right corners of the cards. */
    private fun Canvas.code(icon: Pixels, x: Int, y: Int) {
        for (dy in 0 until icon.height) {
            for (dx in 0 until icon.width) {
                val color = (0..2).map { icon[dx, dy, it] }
                val left = x - icon.width / 2 + dx
                if (color.any { it > 0 }) fill(left..left, y - 28 + dy..y - 28 + dy, *color.toIntArray())
            }
        }
    }

    @Test
    fun `the codes on the cards are known by their icons`() {
        val codes = CodeReader(MenuFinder(AccountSamples.pictures("account")), AccountSamples.codes)
        val canvas = Canvas()
        canvas.put(BattleSamples.asset("Kr/account/detail_cards.png"), 776.0, 526.0)
        for (i in 0..4) canvas.fill(815 + 207 * i..953 + 207 * i, 605..790, 40, 40, 170)
        // The game never puts them at quite the same place
        for ((i, number) in listOf(0 to 122, 1 to 24, 3 to 40, 4 to 15)) {
            canvas.code(AccountSamples.codes.getValue("$number"), 950 + 207 * i + i % 3, 611 - i % 2)
        }
        val title = assertNotNull(codes.find(canvas.picture))

        assertEquals(listOf(122, 24, 0, 40, 15), codes.read(canvas.picture, title))
        assertNull(codes.find(Canvas().picture))
    }
}
