package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.fgagent.account.EssenceWalk.End
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/** On drawn screens, with the colours of the real ones. The real screens are not in git. */
class EssenceWalkTest {
    /**
     * The screen to raise a Craft Essence, as far as it is looked at
     *
     * @param levels how often it can be raised. The game puts it back then, or not
     * @param materials for how many times there are others
     * @param stars that the game may use
     * @param isFilled whether some are chosen already
     */
    private class EssencePhone(
        width: Int = MenuStage.WIDTH,
        private var levels: Int = 9,
        private var materials: Int = 9,
        private val stars: List<Int> = listOf(1, 2),
        private val putsBack: Boolean = false,
        private var isFilled: Boolean = false,
        var at: String = "chosen",
    ) : MenuScreen {
        override val stage = MenuStage(width)

        // The middle of the words on both buttons, from the left end of the screen
        private val recommend = when (width) {
            1920 -> Point(1634, 253)

            2340 -> Point(1844, 223)

            // Nobody has seen these
            else -> Point(1861, 208)
        }
        private val enhance = when (width) {
            1920 -> Point(1711, 1002)
            2340 -> Point(2044, 957)
            else -> Point(2127, 931)
        }
        private val clear = recommend.copy(x = recommend.x + 190)
        private var animation = 0
        private val pictures = mutableMapOf<Any, MenuPicture>()
        var wasCleared = false
            private set

        override fun look(): MenuPicture {
            if (at == "animation") animation--

            return pictures.getOrPut(listOf(at, isFilled, levels > 0)) { draw() }
        }

        private fun draw() = Drawing(intArrayOf(60, 30, 10), stage).run {
            drawButtons()
            on(Side.Middle) { drawScreen() }

            toPicture()
        }

        private fun Drawing.drawButtons() {
            if (at !in listOf("chosen", "empty")) return
            fun word(word: MenuWord, at: Point) = MARKS.getValue(word.file).let {
                paste(
                    it,
                    at.x - it.width / 2,
                    at.y - it.height / 2,
                )
            }
            val light = if (levels > 0 && at == "chosen") 1.0 else .5
            word(MenuWord.Recommended, recommend)
            val (x, y) = recommend
            fill(x - 78..x - 50, y - 3..y + 12, *BUTTON.map { (it * light).toInt() }.toIntArray())
            fill(enhance.x - 150..enhance.x + 150, enhance.y - 40..enhance.y + 40, if (isFilled) 213 else 107)
            word(MenuWord.Enhance, enhance)
        }

        private fun Drawing.drawScreen() {
            when (at) {
                "chosen", "empty", "list" -> {
                    paste(MARKS.getValue(MenuMark.TitleEssences.file), MenuMark.TitleEssences.at!!)
                    if (at == "empty") {
                        val plus = MARKS.getValue(MenuWord.NoServant.file)
                        val (x, y) = EssenceWalk.NOTHING_CHOSEN
                        paste(plus, x - plus.width / 2, y - plus.height / 2)
                    }
                }

                "dialog" -> {
                    paste(MARKS.getValue(MenuMark.EssenceDialog.file), MenuMark.EssenceDialog.at!!)
                    EssenceWalk.STARS.forEachIndexed { i, (x, y) ->
                        fill(x - 100..x + 100, y - 40..y + 40, if (i + 1 in stars) 214 else 62)
                    }
                }

                "notice" -> paste(MARKS.getValue(MenuMark.CloseNotice.file), MenuMark.CloseNotice.at!!)

                "question" -> paste(OK, 1264 - OK.width * 3 / 4, 881 - OK.height * 3 / 4, 1.5)
            }
        }

        override fun tap(x: Int, y: Int) {
            fun isAt(point: Point) = abs(point.x - x) < 60 && abs(point.y - y) < 25
            fun isOn(point: Point) = isAt(point.copy(x = stage.x(point)))
            when {
                at == "chosen" && isAt(clear) -> {
                    isFilled = false
                    wasCleared = true
                }

                at == "chosen" && isAt(recommend) -> if (levels > 0) at = "dialog"

                at == "chosen" && isAt(enhance) -> if (isFilled) at = "question"

                at == "dialog" && isOn(EssenceWalk.CLOSE_DIALOG) -> at = "chosen"

                at == "dialog" && isOn(EssenceWalk.EXECUTE) -> {
                    isFilled = materials > 0
                    at = if (isFilled) "chosen" else "notice"
                }

                at == "notice" && isOn(Point(960, 843)) -> at = "dialog"

                at == "question" && isOn(RaiseButtons.OK) -> {
                    levels--
                    materials--
                    isFilled = false
                    animation = 6
                    at = "animation"
                }

                at == "animation" -> if (animation <= 0) at = if (levels == 0 && putsBack) "empty" else "chosen"

                else -> error("A tap on nothing at $x, $y of $at")
            }
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) = error("Nothing to swipe")

        override fun wait(duration: Duration) = Unit
    }

    private fun EssencePhone.raise() = EssenceWalk(this, MENUS, BUTTONS).run { raise() to times }

    @Test
    fun `it is raised until the highest level`() {
        for (width in WIDTHS) {
            for (putsBack in listOf(false, true)) {
                assertEquals(End.HighestLevel to 3, EssencePhone(width, levels = 3, putsBack = putsBack).raise())
            }
        }
    }

    @Test
    fun `it ends when there is nothing left to raise it with`() {
        for (width in WIDTHS) {
            val phone = EssencePhone(width, materials = 2)

            assertEquals(End.NothingLeft to 2, phone.raise())
            assertEquals("chosen", phone.at)
        }
    }

    @Test
    fun `the good ones are never used`() {
        // Without any the game takes all
        for (stars in listOf(listOf(1, 2, 3, 4), listOf(5), emptyList())) {
            val phone = EssencePhone(stars = stars)

            assertEquals(End.TooRare to 0, phone.raise())
            assertEquals("chosen", phone.at)
        }
        assertEquals(End.HighestLevel to 1, EssencePhone(levels = 1, stars = listOf(1, 2, 3)).raise())
    }

    @Test
    fun `what somebody else has chosen is not used`() {
        for (width in WIDTHS) {
            val phone = EssencePhone(width, levels = 1, isFilled = true)

            assertEquals(End.HighestLevel to 1, phone.raise())
            assertEquals(true, phone.wasCleared)
        }
    }

    @Test
    fun `nothing is tapped without a Craft Essence`() {
        assertEquals(End.NothingChosen to 0, EssencePhone(at = "empty").raise())
        assertFailsWith<ScreenLostException> { EssencePhone(at = "list").raise() }
    }

    private companion object {
        val WIDTHS = listOf(1920, 2340, 2400)
        val BUTTON = intArrayOf(227, 170, 11)
        val MARKS by lazy { AccountSamples.pictures("account") }
        val MENUS by lazy { MenuFinder(MARKS) }
        val OK by lazy { BattleSamples.asset("Kr/ok-kr.png") }
        val BUTTONS by lazy { RaiseButtons(listOf(OK), BattleSamples.asset("Kr/close.png")) }
    }
}
