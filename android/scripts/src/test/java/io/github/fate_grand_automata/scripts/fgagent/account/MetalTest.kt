package io.github.fate_grand_automata.scripts.fgagent.account

import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The frames that Grails and Grand Servants give to a card. The same as in `tests/test_spirit_list.py` of FGAgent */
class MetalTest {
    private fun metals(rarity: Int, maxLevel: Int?) = Metal.entries.filter {
        Metal.isRight(rarity, Tile(0, 0, 0, 0, it, maxLevel, maxLevel))
    }

    /** A real list had a servant of three stars at 100/100, and another one of two stars at 90/90. The scan stopped there. */
    @Test
    fun `Grails change the metal`() {
        assertEquals(listOf(Metal.Silver, Metal.Grand), metals(3, 70))
        assertEquals(listOf(Metal.Silver, Metal.Grand), metals(3, 75))
        assertEquals(listOf(Metal.Bronze, Metal.Grand), metals(2, 65))
        assertEquals(listOf(Metal.Silver, Metal.Grand), metals(2, 75))
        for (rarity in 1..5) {
            assertEquals(listOf(Metal.Gold, Metal.Grand), metals(rarity, 100))
            assertTrue(Metal.GoldRed in metals(rarity, 120))
        }
        // In the order of the Noble Phantasms the cards show their level instead
        assertEquals(listOf(Metal.Gold, Metal.Silver, Metal.GoldRed, Metal.Grand), metals(3, 5))
        assertFalse(Metal.Silver in metals(5, 5))
        assertFalse(Metal.Silver in metals(5, null))
        assertFalse(Metal.Gold in metals(0, 100))
        assertTrue(Metal.isRight(4, Tile(0, 0, 0, 0, null, 90, 90)))
    }

    /** The list once began with such cards, and they were left out. */
    @TestFactory
    fun `cards with any frame are found`() = listOf<(Int) -> Metal?>(
        { if (it == 2) Metal.Grand else Metal.Gold },
        { if (it in setOf(0, 5, 14)) null else Metal.Gold },
        // The whole first row
        {
            if (it >= 8) {
                Metal.Silver
            } else if (it % 2 == 0) {
                Metal.Grand
            } else {
                null
            }
        },
    ).mapIndexed { i, metal ->
        dynamicTest("$i") {
            val phone = CardListPhone(ListLayout.Origins, 3, metal = metal)
            val tiles = AccountSamples.readers.lists.findTiles(phone.look(), ListLayout.Origins)

            assertEquals(List(24, metal), tiles.map { it.metal })
            assertTrue(tiles.none { it.isInParty })
        }
    }
}
