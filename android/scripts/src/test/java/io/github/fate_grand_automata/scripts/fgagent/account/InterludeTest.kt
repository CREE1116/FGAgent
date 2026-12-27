package io.github.fate_grand_automata.scripts.fgagent.account

import org.junit.jupiter.api.TestFactory
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

class InterludeTest {
    /** Which screen it is, and the rows that can be chosen. All others in these lists are locked. */
    @TestFactory
    fun `lists of the game`() = AccountSamples.each("interludes") { (file, rows, marks) ->
        val picture = AccountSamples.picture(file)
        val seen = ServantQuestReader.read(picture).map { it.y }
        val expected = rows.split(' ').filter { it.isNotEmpty() }.map { it.toInt() }

        assertEquals(expected.size, seen.size, "$seen")
        assertTrue(expected.zip(seen).all { (a, b) -> abs(a - b) <= 6 }, "$seen")
        val known = listOf(
            MenuMark.TitleGate,
            MenuMark.TitleDaily,
            MenuMark.TitleTerminal,
            MenuMark.TitleEnhance,
            MenuMark.TitleInterludes,
            MenuMark.TitleRankUps,
            MenuMark.EntryInterludes,
            MenuMark.EntryRankUps,
            MenuMark.ToInterludes,
        )
        assertEquals(
            marks.split(' ') - MenuMark.CloseList.file,
            known.filter { AccountSamples.readers.menus.find(picture, it) != null }.map { it.file },
        )
    }

    /** The same quest is told from others by its name, wherever its row is. */
    @Test
    fun names() {
        fun quests(file: String) = ServantQuestReader.read(AccountSamples.picture(file)).map { it.name }
        val (medusa, first) = quests("interludes-04.png")
        val (second, heracles) = quests("interludes-05.png")

        assertTrue(first.isLike(second))
        assertFalse(medusa.isLike(first) || heracles.isLike(second) || medusa.isLike(heracles))
        // In the list, and at its place on the map
        assertTrue(quests("interludes-02.png").single().isLike(quests("interludes-06.png").single()))
        // On both shapes of screen
        assertTrue(quests("interludes-01.png").single().isLike(quests("interludes-00.png").single()))
    }

    // -- the way to them --------------------------------------------------------------------------

    /**
     * @param battles how many are left until it goes away
     * @param isOnMap whether its row leads to the map of a chapter
     * @param isDead whether nothing happens when it is tapped
     */
    private class Quest(
        val name: Int,
        var battles: Int = 1,
        val isOpen: Boolean = true,
        val isOnMap: Boolean = false,
        val isDead: Boolean = false,
    )

    private enum class Where { Terminal, Gate, Interludes, RankUps, Place, Map }

    /** The Terminal, the Chaldea Gate with its two lists, and a place on a map. Everything lies where it does in the game. */
    private class Game(
        val interludes: MutableList<Quest>,
        val rankUps: MutableList<Quest> = mutableListOf(),
        private val gateRows: Int = 4,
    ) : MenuScreen {
        override val stage = MenuStage(Drawing.WIDTH)
        private var where = Where.Terminal
            set(value) {
                if (value == Where.Terminal && field != value) timesLeft++
                field = value
            }
        private var scrolled = 0

        /** How often the Terminal was opened again, though everything is in the Chaldea Gate */
        var timesLeft = 0
            private set

        /** After a battle, the menu needs some time until it is there. */
        private var fading = 0
        private var place: Quest? = null

        /** Whose support screen is open */
        var quest: Quest? = null
            private set

        fun win() {
            val won = quest!!
            if (--won.battles == 0) listOf(interludes, rankUps).forEach { it.remove(won) }
            lose()
        }

        fun lose() {
            quest = null
            fading = 4
        }

        private val rows
            get() = when (where) {
                Where.Interludes -> interludes
                Where.RankUps -> rankUps
                Where.Place -> listOfNotNull(Quest(900, isOpen = false), place?.takeIf { it.battles > 0 })
                else -> emptyList()
            }

        private fun top(row: Int) = 172 + 282 * row - scrolled

        override fun look() = Drawing(intArrayOf(200, 190, 180)).apply {
            if (quest == null && --fading < 0) screen()
        }.toPicture()

        private fun Drawing.screen() {
            when (where) {
                Where.Terminal -> {
                    paste(MENUS.getValue("title_terminal"), 1650, 8)
                    paste(MENUS.getValue("entry_gate"), 1250, 500)
                }

                Where.Gate -> {
                    paste(MENUS.getValue("title_gate"), 1405, 5)
                    listOf("entry_interludes", "entry_rank_ups").forEachIndexed { i, it ->
                        val y = top(gateRows + i)
                        if (y in 130..950) paste(MENUS.getValue(it), 1200, y)
                    }
                }

                Where.Map -> paste(MENUS.getValue("to_terminal"), 37, 28)

                else -> {
                    paste(MENUS.getValue("close_list"), 37, 28)
                    if (where == Where.Place) paste(MENUS.getValue("to_interludes"), 75, 180)
                    if (where == Where.Interludes) paste(MENUS.getValue("title_interludes"), 1470, 5)
                    if (where == Where.RankUps) paste(MENUS.getValue("title_rank_ups"), 1475, 5)
                    rows.forEachIndexed { i, it -> row(it, top(i)) }
                }
            }
        }

        private fun Drawing.row(quest: Quest, top: Int) {
            if (top !in 100..960) return
            val light = if (quest.isOpen) 1.0 else 0.55
            fun part(ys: IntRange, vararg color: Int) =
                fill(937..1846, ys, *color.map { (it * light).toInt() }.toIntArray())
            part(top..top + 100, 45, 90, 175)
            part(top + 101..top + 205, 180, 195, 205)
            val random = Random(quest.name)
            for (x in 1167 until 1430 step 14) {
                for (y in top + 30 until top + 60 step 10) {
                    if (random.nextBoolean()) fill(x..x + 9, y..y + 7, (240 * light).toInt())
                }
            }
        }

        override fun tap(x: Int, y: Int) {
            check(quest == null) { "The quest is open already" }
            when {
                abs(x - 137) < 30 && abs(y - 63) < 30 -> go(
                    when (where) {
                        Where.Place -> Where.Map
                        Where.Map, Where.Gate -> Where.Terminal
                        else -> Where.Gate
                    },
                )

                where == Where.Place && abs(x - 137) < 30 && abs(y - 200) < 30 -> go(Where.Interludes)

                x > 1870 -> scrolled = 0

                where == Where.Terminal -> go(Where.Gate)

                where == Where.Gate -> go(if (y - top(gateRows) < 200) Where.Interludes else Where.RankUps)

                else -> {
                    val it = rows[(y - top(0)) / 282]
                    check(it.isOpen) { "This one is locked" }
                    when {
                        it.isDead -> Unit

                        it.isOnMap && where != Where.Place -> {
                            place = it
                            go(Where.Place)
                        }

                        else -> quest = it
                    }
                }
            }
        }

        private fun go(to: Where) {
            where = to
            scrolled = 0
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) {
            val end = if (where == Where.Gate) 282 * gateRows else maxOf(0, 282 * rows.size - 700)
            scrolled = (scrolled + fromY - toY).coerceIn(0, end)
        }

        override fun wait(duration: Duration) = Unit
    }

    private fun walk(game: Game) = InterludeWalk(game, AccountSamples.readers.menus, { }) { game.quest != null }

    private fun InterludeWalk.names(game: Game, end: (Quest) -> Unit = { game.win() }) = buildList {
        while (open()) {
            val quest = game.quest!!
            add(quest.name)
            end(quest)
        }
    }

    @Test
    fun `every open quest until it is gone`() {
        val locked = List(6) { Quest(100 + it, isOpen = false) }
        val game = Game(
            (locked.take(2) + Quest(1, battles = 3) + locked.drop(2) + Quest(2, isOnMap = true, battles = 2) + Quest(3))
                .toMutableList(),
            mutableListOf(Quest(4)),
        )

        val walk = walk(game)

        assertEquals(listOf(1, 1, 1, 2, 2, 3, 4), walk.names(game))
        assertEquals(0, walk.leftOut)
        assertEquals(0, game.timesLeft)
    }

    @Test
    fun `quests that were lost or do not open are left out`() {
        val game = Game(mutableListOf(Quest(1), Quest(2, isDead = true), Quest(3), Quest(4, battles = 100)))
        val walk = walk(game)
        val seen = walk.names(game) {
            if (it.name == 1) {
                game.lose()
                walk.leaveOut()
            } else {
                game.win()
            }
        }

        // It would never end
        assertEquals(listOf(1, 3) + List(8) { 4 }, seen)
        assertEquals(3, walk.leftOut)
    }

    /** The list stays where the last quest was. What comes up above it is not missed. */
    @Test
    fun `a quest that another one opens`() {
        val locked = List(6) { Quest(100 + it, isOpen = false) }
        val game = Game((locked + Quest(1) + Quest(2)).toMutableList())
        val seen = walk(game).names(game) {
            if (it.name == 2) game.interludes.add(0, Quest(3))
            game.win()
        }

        assertEquals(listOf(1, 2, 3), seen)
    }

    /** At the beginning of the story there is nothing but the daily quests. */
    @Test
    fun `nothing is open`() {
        val game = Game(MutableList(40) { Quest(100 + it, isOpen = false) }, gateRows = 9)

        assertFalse(walk(game).open())
    }

    private companion object {
        val MENUS by lazy { AccountSamples.pictures("account") }
    }
}
