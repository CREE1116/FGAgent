package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.Images
import io.github.lib_automata.Region
import io.mockk.every
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FrontLineTest {
    /** Stands for the picture that was taken of each servant */
    private val portrait = Images.Weak
    private val battle = setOf(Images.ServantExist, Images.BattleScreen, portrait)
    private var looks = 0
    private val screens = FakeScreens().apply {
        part = portrait
        shown = { battle }
    }

    init {
        val region = Region(0, 0, 10, 10)
        with(screens.locations.battle) {
            every { servantPresentRegion(any()) } returns region
            every { servantChangeCheckRegion(any()) } returns region
            every { servantChangeSupportCheckRegion(any()) } returns region
            every { servantDetailsFaceCardRegion } returns region
            every { screenCheckRegion } returns region
            every { servantOpenDetailsClick(any()) } returns region.center
            every { servantDetailsInfoClick } returns region.center
            every { extraInfoWindowCloseClick } returns region.center
        }
    }

    private val line = FrontLine(screens).apply { start(List(6) { "$it" }) }

    /** A slow phone still fades something in. Nobody comes back to an empty slot, so the whole battle would be played without them. */
    @Test
    fun `a servant who is covered for a moment is still there`() {
        screens.shown = { if (looks++ < 3) emptySet() else battle }
        line.update()

        assertEquals(listOf<Int?>(0, 1, 2), line.members)
        assertTrue(looks > 3)
    }

    /** The light of an attack covers somebody. Whoever is taken for fallen would be somebody else for the rest of the battle. */
    @Test
    fun `a servant who looks different for a moment is still the same`() {
        line.update()
        screens.shown = { if (looks++ < 4) battle - portrait else battle }
        line.update()

        assertEquals(listOf<Int?>(0, 1, 2), line.members)
        assertTrue(looks > 4)
    }

    @Test
    fun `somebody who stays different is the next one of the party`() {
        line.update()
        screens.shown = { battle - portrait }
        line.update()

        assertEquals(listOf<Int?>(3, 4, 5), line.members)
    }

    @Test
    fun `a slot that stays empty is empty`() {
        screens.shown = { setOf(Images.BattleScreen) }
        line.update()

        assertEquals(List(3) { null }, line.members)
    }
}
