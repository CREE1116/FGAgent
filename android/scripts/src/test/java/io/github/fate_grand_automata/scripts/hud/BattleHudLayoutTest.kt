package io.github.fate_grand_automata.scripts.hud

import io.github.lib_automata.Location
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** FGA taps other parts of the buttons on long screens, so what is read next to them must not go by the taps alone. */
class BattleHudLayoutTest {
    private val usual = BattleHudLayout(
        isWide = false,
        firstSkills = listOf(148, 784, 1418).map { Location(it, 1158) },
        attack = Location(2300, 1200),
        stageCountX = 1754,
    )

    /** A phone with 2340x1080 */
    private val long = BattleHudLayout(
        isWide = true,
        firstSkills = listOf(256, 892, 1526).map { Location(it, 1117) },
        attack = Location(2660, 1210),
        stageCountX = 2251,
    )

    /** Measured on screenshots of such a phone */
    @Test
    fun `everything of a servant is moved by the same`() {
        val areas = listOf<BattleHudLayout.(Int) -> HudArea>(
            { allyHp(it) },
            { allyNp(it) },
            { skillIcon(it, 0) },
            { skillIcon(it, 2) },
        )
        for (slot in 0..2) {
            for (area in areas) {
                val (x, y) = usual.area(slot)
                val moved = long.area(slot)

                assertEquals(100.0, moved.x - x, 0.01)
                assertEquals(-43.5, moved.y - y, 0.01)
            }
        }
    }

    @Test
    fun `the Attack button is further from the edge, but as high`() {
        assertEquals(Location(2560 - 260, 1200), usual.attackButton)
        assertEquals(Location(3120 - 430, 1200), long.attackButton)
    }
}
