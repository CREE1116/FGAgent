package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Goes over the maps of the chapters and through the quests of their places.
 *
 * @param isOpen whether the support screen is there, or the list that comes instead if there is too little AP
 */
abstract class MapWalk(private val map: MapScreen, menus: MenuFinder, private val isOpen: () -> Boolean) :
    MenuWalk(map, menus) {
    protected enum class Here { Quests, Map, Other }

    /** The lists of the Chaldea Gate have the same button as those of a place, but another title. */
    protected fun here(): Here = steady { picture ->
        when {
            LISTS.any { picture.shows(it) } -> Here.Other
            picture.shows(MenuMark.CloseList) -> Here.Quests
            picture.shows(MenuMark.ToTerminal) -> Here.Map
            else -> null
        }
    } ?: Here.Other

    protected fun back(to: Here) {
        repeat(MAX_BACK) {
            tap(CLOSE)
            screen.wait(1.seconds)
            if (here() == to) return
        }

        throw ScreenLostException("The way back to the $to did not open")
    }

    /** Taps a quest in the list of a place. */
    protected fun start(x: Int, y: Int) {
        screen.tap(x, y)
        repeat(OPEN_LOOKS) {
            screen.wait(LOOK_WAIT)
            if (isOpen()) return
        }

        throw ScreenLostException("The quest was tapped, but the support screen did not open")
    }

    protected fun scrollQuests() {
        screen.swipe(screen.stage.x(Point(1400, 0, Side.Right)), 850, 330)
        screen.wait(AFTER_MOVE)
    }

    /** Whether nothing of the game or of this app lies over the map here */
    protected fun isFree(x: Int, y: Int) = x in 20..screen.stage.width - 20 && y in 140..1050 &&
        !(x < 730 + screen.stage.shift(Side.Left) && y > 640) &&
        // The missions
        !(x < 900 + screen.stage.shift(Side.Left) && y > 800) &&
        !(x > 1480 + screen.stage.shift(Side.Right) && y > 850)

    /** @return whether it moved, as it doesn't at its end */
    protected fun move(dx: Int, dy: Int): Boolean {
        val before = screen.look()
        val x = screen.stage.width / 2 - dx / 2
        val y = MIDDLE_Y - dy / 2
        map.drag(x, y, x + dx, y + dy)
        screen.wait(AFTER_MOVE)

        return difference(before, screen.look()) >= MIN_MOVED
    }

    private fun difference(before: MenuPicture, after: MenuPicture): Double {
        val left = screen.stage.width / 2 - 480
        val (a, b) = listOf(before, after).map { it.crop(left, 200, 960, 440).values }

        return a.indices.sumOf { abs(a[it] - b[it]).toDouble() } / a.size
    }

    protected companion object {
        private val LISTS = listOf(
            MenuMark.TitleTerminal,
            MenuMark.TitleGate,
            MenuMark.TitleDaily,
            MenuMark.TitleInterludes,
            MenuMark.TitleRankUps,
        )
        const val MAX_BACK = 4
        const val OPEN_LOOKS = 25
        const val MIDDLE_Y = 420
        val AFTER_MOVE = 900.milliseconds

        /** 0..255. A map that stays has 6, from the lights that move over it, and one that moves has 40. */
        const val MIN_MOVED = 14.0
    }
}
