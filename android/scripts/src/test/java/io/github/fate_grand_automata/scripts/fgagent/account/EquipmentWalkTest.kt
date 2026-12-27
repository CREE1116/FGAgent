package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.ai.ServantTables
import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.hud.GrayImage
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/** There is no account to try this with that has more than one Mystic Code, so the other ones are only drawn. */
class EquipmentWalkTest {
    private val pictures = AccountSamples.pictures("mystic_codes")
    private val book = MysticCodeBook(pictures)

    /**
     * The party screen of the menu, and that of the Master Equipment.
     *
     * @param codes names of their pictures. The first one is worn
     * @param isRound whether the first one follows after the last
     * @param ignored which swipes do nothing
     */
    private inner class Phone(
        private val codes: List<String>,
        worn: Int = 0,
        private val isRound: Boolean = false,
        width: Int = Drawing.WIDTH,
        private val ignored: (Int) -> Boolean = { false },
    ) : MapScreen {
        override val stage = MenuStage(width)
        var isOpen = false
            private set
        private var isParty = true
        private var at = worn
        private var swipes = 0
        val worn get() = codes[at]

        override fun look(): MenuPicture {
            val drawing = Drawing(intArrayOf(120, 90, 40), stage)
            val title = if (isOpen) {
                MenuMark.TitleEquipment
            } else if (isParty) {
                MenuMark.TitleParty
            } else {
                MenuMark.TitleFormation
            }
            drawing.paste(TITLES.getValue(title.file), title.at!!)
            if (isOpen) {
                drawing.on(Side.Middle) {
                    paste(pictures.getValue(worn), 894, 241, 225 / 56.0, isStencil = true)
                }
            }

            return drawing.toPicture()
        }

        fun button(picture: MenuPicture) = BUTTON.copy(x = stage.x(BUTTON)).takeIf {
            AccountSamples.readers.menus.find(picture, MenuMark.TitleParty) != null
        }

        override fun tap(x: Int, y: Int) {
            fun isOn(point: Point) = abs(x - stage.x(point)) < 40 && abs(y - point.y) < 40
            when {
                isOpen && isOn(CLOSE) -> isOpen = false
                !isOpen && isParty && isOn(BUTTON) -> isOpen = true
                !isOpen && isParty && isOn(CLOSE) -> isParty = false
                !isOpen && !isParty && isOn(PARTY) -> isParty = true
                else -> error("There is nothing at $x, $y")
            }
        }

        override fun drag(fromX: Int, fromY: Int, toX: Int, toY: Int) {
            check(isOpen && fromY == toY && fromY in 440..460)
            if (ignored(swipes++)) return
            val next = at + if (toX < fromX) 1 else -1
            at = if (isRound) next.mod(codes.size) else next.coerceIn(codes.indices)
        }

        override fun swipe(x: Int, fromY: Int, toY: Int) = error("Nothing scrolls here")
        override fun wait(duration: Duration) = Unit

        val walk = EquipmentWalk(this, AccountSamples.readers.menus, book, ::button)
    }

    private val some =
        listOf("arctic+male", "chaldea+male", "atlas_50+male", "combat_uniform+male", "mages_association+male")
    private val keys = some.map { it.substringBefore('+') }

    @TestFactory
    fun `all that there are`() = listOf(1920, 2340).flatMap { width ->
        listOf(false, true).flatMap { isRound ->
            some.indices.map { worn ->
                dynamicTest("$width, ${some[worn]}, ${if (isRound) "round" else "with ends"}") {
                    val phone = Phone(some, worn, isRound, width) { it % 3 == 1 }

                    assertEquals(keys.toSet(), phone.walk.owned().toSet())
                    assertEquals(some[worn], phone.worn)
                    assertEquals(false, phone.isOpen)
                }
            }
        }
    }

    @Test
    fun `an account with one`() {
        val phone = Phone(listOf("chaldea+female"))

        assertEquals(listOf("chaldea"), phone.walk.owned())
    }

    @TestFactory
    fun `another one is put on`() = some.indices.map { wanted ->
        dynamicTest(some[wanted]) {
            val phone = Phone(some, worn = 2)
            phone.walk.wear(keys[wanted])

            assertEquals(some[wanted], phone.worn)
            assertEquals(false, phone.isOpen)
        }
    }

    @Test
    fun `the one of before stays if there is no such one`() {
        val phone = Phone(some, worn = 3)

        assertEquals(keys.toSet(), phone.walk.wear("decisive_battle").toSet())
        assertEquals(some[3], phone.worn)
    }

    @Test
    fun `nothing is opened without the button`() {
        val phone = Phone(some)

        assertFailsWith<ScreenLostException> {
            EquipmentWalk(phone, AccountSamples.readers.menus, book) { null }.wear("chaldea")
        }
        assertEquals(false, phone.isOpen)
    }

    /** None of them may be taken for another one, and both look the same for the model whoever the Master is. */
    @Test
    fun `every picture is recognised`() {
        for ((name, picture) in pictures) {
            assertEquals(name.substringBefore('+'), book.which(GrayImage.of(picture)), name)
        }
    }

    @Test
    fun `the model knows all that can be chosen`() {
        val tables = ServantTables.parse(File("../app/src/main/assets/ai/fgo_android_tables.json").readText())

        assertEquals(tables.mysticCodes.keys, MysticCodeBook.PRIORITY.toSet())
        assertEquals("combat_uniform", MysticCodeBook.best(listOf("chaldea", "atlas_50", "combat_uniform")))
        assertEquals(null, MysticCodeBook.best(listOf("atlas_50")))
    }

    private companion object {
        val TITLES by lazy { AccountSamples.pictures("account") }
        val CLOSE = Point(137, 63, Side.Left)
        val BUTTON = Point(160, 985, Side.Left)
        val PARTY = Point(1430, 260, Side.Right)
    }
}
