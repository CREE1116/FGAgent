package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

/** The Enhance menu is longer for some accounts: new ones have a special ascension in it, which pushes the rest down. */
class MenuEntryTest {
    /**
     * @param rows how many entries there are
     * @param place of the one for append skills. `null` = there is none
     */
    private class MenuPhone(private val rows: Int, private val place: Int?, width: Int) : MenuScreen {
        override val stage = MenuStage(width)
        private val longest = PITCH * rows - VIEW.count()
        var offset = 0
        var swipes = 0
        var tapped: Point? = null

        override fun look() = Drawing(intArrayOf(120, 90, 40), stage).apply {
            place?.let { paste(PICTURES.getValue(MenuMark.EntryAppends.file), Point(1150, top(it), Side.Right)) }
            on(Side.Right) {
                // What the button for the big menu covers
                fill(1250..1900, 920 until Drawing.HEIGHT, 90)
                fill(0..1900, 0 until VIEW.first, 90)
                fill(1874..1892, VIEW, 40)
                val way = VIEW.count() - HANDLE
                val top = VIEW.first + (way * offset / longest.toDouble()).roundToInt()
                fill(1876..1890, top..top + HANDLE, 235)
            }
            val title = MenuMark.TitleEnhance
            paste(PICTURES.getValue(title.file), title.at!!)
        }.toPicture()

        private fun top(place: Int) = VIEW.first + 30 + PITCH * place - offset

        override fun tap(x: Int, y: Int) {
            tapped = Point(x, y)
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) {
            swipes++
            offset = (offset + fromY - toY).coerceIn(0, longest)
        }

        override fun wait(duration: Duration) = Unit

        fun isOnEntry(point: Point) = point.y - top(place!!) in 0..100
    }

    private class Walk(phone: MenuPhone) : MenuWalk(phone, AccountSamples.readers.menus) {
        fun open() = openEntry(MenuMark.EntryAppends)
    }

    @TestFactory
    fun `an entry is found wherever it is in the menu`() = listOf(1920, 2340).flatMap { width ->
        (0..11).map { place ->
            dynamicTest("$width $place") {
                val phone = MenuPhone(rows = 12, place, width)
                Walk(phone).open()

                assertTrue(phone.isOnEntry(phone.tapped!!), "${phone.tapped}")
            }
        }
    }

    @TestFactory
    fun `it ends if there is none`() = listOf(1920, 2340).map { width ->
        dynamicTest("$width") {
            val phone = MenuPhone(rows = 12, place = null, width)

            assertFailsWith<ScreenLostException> { Walk(phone).open() }
            assertEquals(0, phone.offset)
            assertTrue(phone.swipes < 15, "${phone.swipes} swipes")
        }
    }

    private companion object {
        val PICTURES = AccountSamples.pictures("account")
        val VIEW = 150..900
        const val PITCH = 222
        const val HANDLE = 217
    }
}
