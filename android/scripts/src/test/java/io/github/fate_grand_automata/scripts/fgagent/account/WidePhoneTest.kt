package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.growth.GrowthCost
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Servants who were raised in the game on a screen of 2340x1080, where most of what is tapped stands elsewhere */
class WidePhoneTest {
    /**
     * @param name which pictures: `wide-<name>-list.png` and so on
     * @param hasDialog whether the question of the game was recorded. Without it, all buttons of the servant's screen count
     */
    private class Recording(private val name: String, private val hasDialog: Boolean) : MenuScreen {
        private val pictures = mutableMapOf<String, MenuPicture>()
        override val stage = MenuStage(2340)
        private var at = "menu"
        private var results = 0
        val cards = mutableListOf<Point>()
        val buttons = mutableListOf<Point>()

        override fun look() = when (at) {
            "menu" -> picture("menu")
            "result" -> picture("$name-result-$results")
            else -> picture("$name-$at")
        }

        private fun picture(name: String) = pictures.getOrPut(name) { AccountSamples.picture("wide-$name.png") }

        override fun tap(x: Int, y: Int) {
            when (at) {
                "menu" -> at = "empty"

                "empty" -> at = "list"

                "list" -> {
                    cards += Point(x, y)
                    at = "servant"
                }

                "servant" -> {
                    buttons += Point(x, y)
                    if (hasDialog) {
                        at = "dialog"
                    } else if (buttons.size == 4) {
                        at = "result"
                    }
                }

                "dialog" -> {
                    buttons += Point(x, y)
                    at = "result"
                }

                "result" -> if (++results > 2) at = "after"

                else -> error("Nothing more is tapped: $x, $y")
            }
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) = Unit
        override fun wait(duration: Duration) = Unit

        fun walk() = RaiseWalk(
            this,
            AccountSamples.readers,
            RaiseButtons(
                listOf("ok-kr", "ok").map {
                    BattleSamples.asset("Kr/$it.png")
                },
                BattleSamples.asset("Kr/close.png"),
            ),
        )
    }

    private fun Point.isOn(middleX: Int, middleY: Int, width: Int, height: Int) =
        abs(x - middleX) < width / 2 && abs(y - middleY) < height / 2

    @Test
    fun `a skill is raised`() {
        val phone = Recording("skill", hasDialog = true)

        assertTrue(phone.walk().raiseSkill(12, 50, 2, GrowthCost(200_000, mapOf("skill_blue_archer" to 5))))
        assertTrue(phone.cards.single().isOn(445, 418, 240, 260))
        val (enhance, ok) = phone.buttons
        assertTrue(enhance.isOn(2042, 961, 300, 100))
        assertTrue(ok.isOn(1474, 885, 340, 80))
        assertEquals(2, phone.buttons.size)
    }

    @Test
    fun `nothing is raised at another price`() {
        val phone = Recording("skill", hasDialog = true)

        assertFalse(phone.walk().raiseSkill(12, 50, 2, GrowthCost(400_000, mapOf("skill_blue_archer" to 10))))
        assertEquals(emptyList(), phone.buttons)
    }

    @Test
    fun `a servant gets the embers of the game`() {
        val phone = Recording("level", hasDialog = false)

        assertTrue(phone.walk().raise(47, 27))
        assertTrue(phone.cards.single().isOn(445, 715, 240, 260))
        val (recommended, _, enhance, ok) = phone.buttons
        assertTrue(recommended.isOn(1843, 222, 180, 50))
        assertTrue(enhance.isOn(2042, 961, 300, 100))
        assertTrue(ok.isOn(1474, 885, 340, 80))
    }
}
