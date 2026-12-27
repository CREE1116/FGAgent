package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum
import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum.Bronze
import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum.Copper
import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum.Gold
import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum.SQ
import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum.Silver
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

class FreeQuestTest {
    private val reader = FreeQuestReader(PICTURES)

    /** The orange numbers and the free quests, by where they are */
    @TestFactory
    fun `maps and quest lists`() = AccountSamples.each("free_quests") { (file, badges, quests) ->
        val picture = AccountSamples.picture(file)

        assertEquals(badges, reader.badges(picture).joinToString(" | ") { "${it.x} ${it.y}" })
        assertEquals(quests, reader.quests(picture).joinToString(" | ") { "${it.x} ${it.y}" })
    }

    // -- the way to them --------------------------------------------------------------------------

    /**
     * @param rewards how many times each of its free quests has to be won until its reward is given
     * @param others quests of another kind that are open
     */
    private class Place(val x: Int, val y: Int, val rewards: MutableList<Int>, val others: Int = 0) {
        val isMarked get() = others > 0 || rewards.any { it > 0 }
    }

    private class Chapter(vararg val places: Place) {
        val isMarked get() = places.any { it.isMarked }
    }

    /**
     * The Terminal, the maps of the [chapters], the newest first, and the lists of their places. Everything looks a little like
     * the game, and lies where it does there.
     */
    private class Game(private vararg val chapters: Chapter, private var chapter: Int? = null) : MapScreen {
        override val stage = MenuStage(Drawing.WIDTH)
        private var x = 500
        private var y = 200
        private var place: Int? = null
        private var scrolled = 0

        /** The chapter, the place and the row of the quest whose support list is open */
        var quest: Triple<Int, Int, Int>? = null
            private set

        fun win() {
            val (chapter, place, row) = quest!!
            chapters[chapter].places[place].rewards[row]--
            quest = null
        }

        fun lose() {
            quest = null
        }

        override fun look() = Drawing(intArrayOf(60, 50, 40)).apply {
            val chapter = chapter
            val place = place
            when {
                quest != null -> Unit

                chapter == null -> terminal()

                place == null -> map(chapter)

                else -> {
                    paste(MENUS.getValue("close_list"), 37, 28)
                    val it = chapters[chapter].places[place]
                    it.rewards.forEachIndexed { row, left ->
                        val top = 200 + 282 * row
                        paste(PICTURES.getValue("logo"), 975, top, 1.5)
                        pattern(chapter * 100 + place * 10 + row, 975 + 185, top - 27, 420, 51)
                        if (left > 0) paste(PICTURES.getValue("first_reward"), 975 + 687, top + 18, 1.5)
                    }
                }
            }
        }.toPicture()

        private fun Drawing.terminal() {
            paste(MENUS.getValue("title_terminal"), 1650, 8)
            val gate = MENUS.getValue("entry_gate")
            if (gateY() > 130) paste(gate, 1450, gateY())
            chapters.forEachIndexed { i, it ->
                val y = bannerY(i)
                if (y !in 150..1000) return@forEachIndexed
                pattern(1000 + i, 1100, y - 60, 640, 120)
                if (it.isMarked) badge(1808, y - 80)
            }
        }

        private fun gateY() = 300 - scrolled
        private fun bannerY(i: Int) = 560 + 254 * i - scrolled
        private val lastScroll get() = maxOf(0, bannerY(chapters.lastIndex) + scrolled - 800)

        private fun Drawing.map(chapter: Int) {
            for (row in 0..13) {
                for (column in 0..24) {
                    val (left, top) = column * 80 - x % 80 to row * 80 - y % 80
                    val tile = Random((left + x) / 80 * 1000 + (top + y) / 80 + 7 * chapter)
                    val color = 60 + tile.nextInt(60)
                    fill(
                        maxOf(left, 0)..minOf(left + 79, Drawing.WIDTH - 1),
                        top..top + 79,
                        color,
                        color + 10,
                        color + 25,
                    )
                }
            }
            chapters[chapter].places.forEachIndexed { i, it ->
                val (left, top) = it.x - x to it.y - y
                if (left !in 100..1800 || top !in 60..1000) return@forEachIndexed
                pattern(chapter * 50 + i, left - 70, top - 60, 140, 100)
                if (it.isMarked) badge(left + 78, top - 58)
            }
            paste(MENUS.getValue("to_terminal"), 37, 28)
            // Presents that wait
            badge(660, 900)
        }

        private fun Drawing.badge(x: Int, y: Int) {
            for ((radius, color) in listOf(34 to intArrayOf(250, 250, 250), 29 to intArrayOf(20, 100, 235))) {
                for (row in -radius..radius) {
                    val half = sqrt((radius * radius - row * row).toDouble()).toInt()
                    fill(maxOf(x - half, 0)..minOf(x + half, Drawing.WIDTH - 1), y + row..y + row, *color)
                }
            }
            fill(x - 3..x + 3, y - 12..y + 12, 250)
        }

        private fun Drawing.pattern(seed: Int, left: Int, top: Int, width: Int, height: Int) {
            val random = Random(seed)
            for (y in 0 until height step 17) {
                for (x in 0 until width step 20) {
                    val color = random.nextInt(30, 230)
                    val xs = maxOf(left + x, 0)..minOf(left + minOf(x + 19, width - 1), Drawing.WIDTH - 1)
                    fill(xs, top + y..top + minOf(y + 16, height - 1), color)
                }
            }
        }

        override fun tap(x: Int, y: Int) {
            val chapter = chapter
            val place = place
            val isBack = abs(x - 137) < 30 && abs(y - 63) < 30
            when {
                quest != null -> error("The quest is open already")

                chapter == null -> if (x > 1870) {
                    scrolled = lastScroll
                } else {
                    val banner = chapters.indices.single { abs(bannerY(it) - y) < 40 }
                    this.chapter = banner
                    this.x = 500
                    this.y = 200
                }

                place == null -> if (isBack) {
                    this.chapter = null
                    scrolled = 0
                } else {
                    this.place = chapters[chapter].places.indexOfFirst {
                        abs(it.x - this.x - x) < 50 && abs(it.y - this.y - y) < 40
                    }.also { check(it >= 0) { "There is nothing at $x, $y" } }
                }

                isBack -> this.place = null

                else -> quest = Triple(chapter, place, (y - 200) / 282)
            }
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) {
            if (chapter == null) scrolled = (scrolled + fromY - toY).coerceIn(0, lastScroll)
        }

        override fun drag(fromX: Int, fromY: Int, toX: Int, toY: Int) {
            check(chapter != null && place == null)
            x = (x + fromX - toX).coerceIn(0, 1500)
            y = (y + fromY - toY).coerceIn(0, 700)
        }

        override fun wait(duration: Duration) = Unit
    }

    private fun walk(game: Game) = FreeQuestWalk(game, AccountSamples.readers.menus, reader, { }) { game.quest != null }

    /** Every quest until its reward is there, on one map after the other, the oldest first */
    @Test
    fun `all quests with a reward are opened`() {
        val game = Game(
            Chapter(Place(3000, 1300, mutableListOf(1))),
            Chapter(Place(700, 500, mutableListOf(0))),
            Chapter(
                Place(400, 300, mutableListOf(0, 2)),
                Place(1300, 700, mutableListOf(0), others = 1),
                Place(3100, 900, mutableListOf(1)),
            ),
        )
        val walk = walk(game)
        val opened = mutableListOf<Triple<Int, Int, Int>>()
        while (walk.open()) {
            opened += game.quest!!
            game.win()
        }

        assertEquals(listOf(Triple(2, 0, 1), Triple(2, 0, 1), Triple(2, 2, 0), Triple(0, 0, 0)), opened)
    }

    /** The button for the news on the Terminal looks like the one of a list, except for the word on it. */
    @Test
    fun `the Terminal is no list of quests`() {
        fun marks(file: String) = listOf(MenuMark.TitleTerminal, MenuMark.CloseList, MenuMark.ToTerminal)
            .filter { AccountSamples.readers.menus.find(AccountSamples.picture(file), it) != null }

        assertEquals(listOf(MenuMark.TitleTerminal), marks("free_quests-06.png"))
        assertEquals(listOf(MenuMark.CloseList), marks("free_quests-02.png"))
        assertEquals(listOf(MenuMark.ToTerminal), marks("free_quests-00.png"))
    }

    @Test
    fun `a chapter whose map is open comes first`() {
        val game = Game(
            Chapter(Place(1000, 600, mutableListOf(1))),
            Chapter(Place(1000, 600, mutableListOf(1))),
            chapter = 0,
        )
        assertTrue(walk(game).open())
        assertEquals(Triple(0, 0, 0), game.quest)
    }

    @Test
    fun `a quest that was lost is left out, and others at its place are not`() {
        val game = Game(Chapter(Place(1000, 600, mutableListOf(1, 1))))
        val walk = walk(game)
        assertTrue(walk.open())
        game.lose()
        walk.leaveOut()
        assertTrue(walk.open())
        assertEquals(Triple(0, 0, 1), game.quest)
        game.win()
        assertFalse(walk.open())
    }

    // -- apples -----------------------------------------------------------------------------------

    private fun apples(screen: MenuScreen, isShown: () -> Boolean = { true }) = AppleWalk(
        screen,
        AccountSamples.pictures("apples"),
        listOf("ok-kr", "ok").map {
            BattleSamples.asset("Kr/$it.png")
        },
        isShown,
    )

    /**
     * The window as the game showed it.
     *
     * @param opens what comes up when a row is tapped, or `null` if that is nothing
     */
    private inner class ApWindow(private val opens: MenuPicture?) : MenuScreen {
        private val pictures = (0..2).map { AccountSamples.picture("apples-0$it.png") }
        override val stage = pictures[0].stage
        private var isAtEnd = false
        private var isAsking = false
        var isShown = true
            private set
        val rows = mutableListOf<Int>()

        override fun look() = if (isAsking) opens!! else pictures[if (isAtEnd) 1 else 0]

        override fun tap(x: Int, y: Int) {
            val fromMiddle = x - stage.width / 2
            when {
                isAsking -> {
                    check(fromMiddle in 200..350 && y in 800..880)
                    isShown = false
                }

                fromMiddle in 550..580 -> isAtEnd = y > 500

                else -> {
                    rows += y
                    isAsking = opens != null
                }
            }
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) = error("Nothing is swiped here")
        override fun wait(duration: Duration) = Unit
    }

    /** The question comes with the same buttons as others of the game. */
    private val question by lazy {
        Drawing(intArrayOf(90, 60, 40)).apply {
            val ok = BattleSamples.asset("Kr/ok-kr.png")
            paste(ok, 1237 - ok.width * 3 / 4, 840 - ok.height * 3 / 4, 1.5)
        }.toPicture()
    }

    @Test
    fun `rows that can be used`() {
        val (top, end, notice) = (0..2).map { AccountSamples.picture("apples-0$it.png") }
        val walk = apples(ApWindow(null))
        fun rows(picture: MenuPicture) =
            AppleWalk.KINDS.mapNotNull { kind -> walk.row(picture, kind)?.let { kind to it } }

        assertEquals(listOf(Silver to 707, Gold to 485), rows(top))
        // There is none of the others
        assertEquals(listOf(Silver to 302), rows(end))
        assertEquals(emptyList(), rows(notice))
    }

    @Test
    fun `an apple is only eaten after the game has asked`() {
        val window = ApWindow(question)
        assertEquals(Silver, apples(window) { window.isShown }.eat(listOf(Copper, Bronze, Silver, Gold)))
        assertEquals(1, window.rows.size)
        assertFalse(window.isShown)

        // As if the AP were full
        val full = ApWindow(AccountSamples.picture("apples-02.png"))
        assertThrows<ScreenLostException> { apples(full).eat(listOf(Gold)) }
        assertTrue(full.isShown)
    }

    @Test
    fun `without the right apples nothing is tapped`() {
        val window = ApWindow(question)
        assertNull(apples(window).eat(listOf(Copper, Bronze)))
        assertNull(apples(window).eat(emptyList()))
        assertEquals(emptyList(), window.rows)
    }

    @Test
    fun `Saint Quartz is no apple`() {
        assertFalse(SQ in AppleWalk.KINDS)
    }

    @Test
    fun `Saint Quartz is never used`() {
        val apples = apples(ApWindow(question))
        assertThrows<IllegalArgumentException> { apples.eat(listOf<RefillResourceEnum>(SQ)) }
    }

    private companion object {
        val PICTURES by lazy { AccountSamples.pictures("free_quests") }
        val MENUS by lazy { AccountSamples.pictures("account") }
    }
}
