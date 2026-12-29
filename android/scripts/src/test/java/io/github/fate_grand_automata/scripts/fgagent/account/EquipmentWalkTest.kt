package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.ai.ServantTables
import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.safety.ForbiddenTapException
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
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
     * @param hasStrip whether the frame in the strip can be seen
     * @param drags whether dragging the large one does anything. It didn't on the phone of a player
     * @param ignored which touches do nothing
     */
    private inner class Phone(
        private val codes: List<String>,
        worn: Int = 0,
        private val isRound: Boolean = false,
        width: Int = Drawing.WIDTH,
        private val hasStrip: Boolean = true,
        private val drags: Boolean = false,
        private val ignored: (Int) -> Boolean = { false },
    ) : MapScreen {
        override val stage = MenuStage(width)
        var isOpen = false
            private set
        private var isParty = true
        private var at = worn
        private var touches = 0

        /** The middle of the first one in the strip */
        private var first = 0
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
                    val left = first + PITCH * at - 55
                    if (hasStrip && left >= STRIP.first && left + 110 <= STRIP.last) frame(left)
                }
            }

            return drawing.toPicture()
        }

        private fun Drawing.frame(left: Int) {
            val lower = STRIP_ROWS.getValue(stage.isWide).first - 893
            fill(left..left + 109, 893 + lower..1004 + lower, 250, 230, 110)
            fill(left + 7..left + 102, 900 + lower..997 + lower, 120, 90, 40)
        }

        fun button(picture: MenuPicture) = BUTTON.copy(x = stage.x(BUTTON)).takeIf {
            AccountSamples.readers.menus.find(picture, MenuMark.TitleParty) != null
        }

        override fun tap(x: Int, y: Int) {
            fun isOn(point: Point) = abs(x - stage.x(point)) < 40 && abs(y - point.y) < 40
            when {
                isOpen && isOn(CLOSE) -> isOpen = false

                isOpen && y in STRIP_ROWS.getValue(stage.isWide) && x - stage.shift(Side.Middle) in STRIP -> {
                    val hit = ((x - stage.shift(Side.Middle) - first) / PITCH.toDouble()).roundToInt()
                    if (!ignored(touches++) && hit in codes.indices) at = hit
                }

                !isOpen && isParty && isOn(BUTTON) -> {
                    isOpen = true
                    // The one that is worn is in the middle
                    first = 1323 - PITCH * at
                }

                !isOpen && isParty && isOn(CLOSE) -> isParty = false

                !isOpen && !isParty && isOn(PARTY) -> isParty = true

                else -> error("There is nothing at $x, $y")
            }
        }

        override fun drag(fromX: Int, fromY: Int, toX: Int, toY: Int) {
            check(isOpen && fromY == toY)
            if (ignored(touches++)) return
            if (fromY in STRIP_ROWS.getValue(stage.isWide)) {
                first += toX - fromX
                return
            }
            check(fromY in 440..460)
            if (!drags) return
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
        listOf("strip", "drag", "drag, round").flatMap { way ->
            some.indices.map { worn ->
                dynamicTest("$width, ${some[worn]}, $way") {
                    val isStrip = way == "strip"
                    val phone = Phone(some, worn, "round" in way, width, isStrip, !isStrip) { it % 3 == 1 }

                    assertEquals(keys.toSet(), phone.walk.owned().toSet())
                    assertEquals(some[worn], phone.worn)
                    assertEquals(false, phone.isOpen)
                }
            }
        }
    }

    @TestFactory
    fun `more than the strip can show`() = listOf(0 to 2340, 4 to 1920, 13 to 2340).map { (worn, width) ->
        val names = pictures.keys.filter { it.endsWith("+male") }.sorted().take(14)
        dynamicTest(names[worn]) {
            val phone = Phone(names, worn, width = width)

            assertEquals(names.map { it.substringBefore('+') }.toSet(), phone.walk.owned().toSet())
            assertEquals(names[worn], phone.worn)
        }
    }

    /** Two of an account with many, where the strip was moved by one in the second. And one with a single one, at 16:9 */
    @TestFactory
    fun `the ones beside are tapped on the real screen`() = listOf(
        Triple(1, 1533, "decisive_battle"),
        Triple(2, 1413, "decisive_battle"),
        Triple(3, 1323, "chaldea"),
    ).map { (number, middle, worn) ->
        dynamicTest("$number") {
            val picture = AccountSamples.picture("equipment-0$number.png")
            val taps = mutableListOf<Pair<Int, Int>>()
            var isOpen = false
            val phone = object : MapScreen {
                override val stage = picture.stage
                override fun look() = if (isOpen) picture else Drawing(intArrayOf(0, 0, 0), stage).toPicture()
                override fun tap(x: Int, y: Int) {
                    if (y in STRIP_ROWS.getValue(stage.isWide) && isOpen) taps += x to y else isOpen = !isOpen
                }

                override fun drag(fromX: Int, fromY: Int, toX: Int, toY: Int) = Unit
                override fun swipe(x: Int, fromY: Int, toY: Int) = error("Nothing scrolls here")
                override fun wait(duration: Duration) = Unit
            }
            val walk = EquipmentWalk(phone, AccountSamples.readers.menus, book) { BUTTON.takeIf { !isOpen } }

            assertEquals(listOf(worn), walk.wear("arctic"))
            assertEquals(6, taps.size)
            taps.forEachIndexed { i, (x, _) ->
                val place = middle + if (i < 3) PITCH else -PITCH
                assertTrue(abs(x - place) <= 5, "$x instead of $place")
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
    fun `nothing is tapped after a refusal`() {
        val phone = Phone(some)
        val refusal = ForbiddenTapException("Refused")
        var isRefused = false
        val screen = object : MapScreen by phone {
            override fun tap(x: Int, y: Int) {
                check(!isRefused) { "Tapped after a refusal" }
                if (phone.isOpen) {
                    isRefused = true
                    throw refusal
                }
                phone.tap(x, y)
            }
        }

        assertSame(
            refusal,
            assertFailsWith<ForbiddenTapException> {
                EquipmentWalk(screen, AccountSamples.readers.menus, book, phone::button).wear(keys[2])
            },
        )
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
        val STRIP = 832..1815

        /** On a long screen or not */
        val STRIP_ROWS = mapOf(true to 893..1005, false to 921..1033)
        const val PITCH = 120
    }
}
