package io.github.fate_grand_automata.scripts.fgagent.account

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/** On drawn screens. The real ones are not in git. */
class TerminalWalkTest {
    /** @param at the title of the screen, or [MenuMark.CloseMenu] for the menu that MENU opens */
    private class MenuPhone(width: Int, var at: MenuMark) : MenuScreen {
        override val stage = MenuStage(width)
        private val pictures = mutableMapOf<MenuMark, MenuPicture>()

        override fun look() = pictures.getOrPut(at) {
            Drawing(intArrayOf(60, 30, 10), stage).run {
                paste(MARKS.getValue(at.file), at.at!!)

                toPicture()
            }
        }

        override fun tap(x: Int, y: Int) {
            fun isOn(point: Point) = abs(stage.x(point) - x) < 60 && abs(point.y - y) < 40
            at = when {
                at in WITH_MENU && isOn(Point(1845, 975, Side.Right)) -> MenuMark.CloseMenu
                at == MenuMark.CloseMenu && isOn(Point(204, 890)) -> MenuMark.TitleTerminal
                at !in WITH_MENU && isOn(Point(137, 63, Side.Left)) -> MenuMark.TitleEnhance
                else -> error("A tap on nothing at $x, $y of $at")
            }
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) = error("Nothing to swipe")

        override fun wait(duration: Duration) = Unit
    }

    @Test
    fun `it leaves the menus without quests`() {
        for (width in listOf(1920, 2340)) {
            for (title in listOf(
                MenuMark.TitleEssences,
                MenuMark.TitleSkills,
                MenuMark.TitleLevels,
                MenuMark.TitleMyRoom,
            )) {
                val phone = MenuPhone(width, title)

                assertTrue(TerminalWalk(phone, MENUS).leave(), "$title at $width")
                assertEquals(MenuMark.TitleTerminal, phone.at)
            }
        }
    }

    @Test
    fun `during an event the Terminal has no title`() {
        for (width in listOf(1920, 2340)) {
            val screen = MenuPhone(width, MenuMark.OpenNews).look()

            assertNotNull(MENUS.find(screen, MenuMark.TitleTerminal))
            assertEquals(listOf(MenuMark.TitleTerminal), MenuMark.titles.filter { MENUS.find(screen, it) != null })
        }
    }

    @Test
    fun `it stays where the quests are`() {
        for (title in listOf(MenuMark.TitleTerminal, MenuMark.TitleGate, MenuMark.TitleDaily, MenuMark.ToTerminal)) {
            val phone = MenuPhone(1920, title)

            assertFalse(TerminalWalk(phone, MENUS).leave())
            assertEquals(title, phone.at)
        }
    }

    private companion object {
        val WITH_MENU = listOf(MenuMark.TitleEnhance, MenuMark.TitleMyRoom)
        val MARKS by lazy { AccountSamples.pictures("account") }
        val MENUS by lazy { MenuFinder(MARKS) }
    }
}
