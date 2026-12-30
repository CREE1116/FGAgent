package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.RunLine.Shape
import io.github.fate_grand_automata.scripts.fgagent.account.AccountParityTest
import io.github.fate_grand_automata.scripts.fgagent.account.ComebackWalkTest
import io.github.fate_grand_automata.scripts.fgagent.account.EnhancePlacesTest
import io.github.fate_grand_automata.scripts.fgagent.account.FreeQuestTest
import io.github.fate_grand_automata.scripts.fgagent.account.InterludeTest
import io.github.fate_grand_automata.scripts.fgagent.account.MenuMark
import io.github.fate_grand_automata.scripts.fgagent.account.MenuStage
import io.github.fate_grand_automata.scripts.fgagent.account.MissionWalkTest
import io.github.fate_grand_automata.scripts.fgagent.account.QuestMapTest
import io.github.fate_grand_automata.scripts.fgagent.account.SideQuestReaderTest
import io.github.fate_grand_automata.scripts.fgagent.account.SummonWalkTest
import io.github.fate_grand_automata.scripts.fgagent.account.WeeklyMissionTest
import io.github.fate_grand_automata.scripts.fgagent.account.WindowTest
import io.github.fate_grand_automata.scripts.fgagent.party.PartyParityTest
import io.github.fate_grand_automata.scripts.hud.BattleHudTest
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A screenshot shows our own line over the game too. So everything has to be read the same with it. */
class RunLineTest {
    @BeforeEach
    fun cover() {
        BattleSamples.cover = { it.shape }
    }

    @AfterEach
    fun uncover() {
        BattleSamples.cover = null
    }

    @Nested
    inner class Hud : BattleHudTest()

    @Nested
    inner class Battles : ScreenParityTest()

    @Nested
    inner class Menus : MenuParityTest()

    @Nested
    inner class Account : AccountParityTest()

    @Nested
    inner class Parties : PartyParityTest()

    /** The rest of these tests draws its own screens. */
    @TestFactory
    fun `getting ready to try again`(): List<DynamicTest> {
        BattleSamples.cover = { RunActivity.Comeback.shape }

        return ComebackWalkTest().run {
            `daily quests as FGAgent reads them`() + `lists of servants to raise as FGAgent reads them`() +
                `real screens of skills and ascensions as FGAgent reads them`()
        } + SummonWalkTest().`real screens as FGAgent reads them`()
    }

    @Test
    fun `the numbers in the dialog of a summon`() {
        BattleSamples.cover = { RunActivity.Comeback.shape }

        SummonWalkTest().`the numbers of a real dialog`()
    }

    /** They can come up at any time. */
    @TestFactory
    fun `windows that have to be closed`(): List<DynamicTest> {
        BattleSamples.cover = { Shape.Open }

        return WindowTest().run { `real windows of screens of several shapes`() + `no menu looks like a window`() }
    }

    /** The line keeps its shape until the next screen is recognised. */
    @TestFactory
    fun `the way on is found right after a battle`(): List<DynamicTest> {
        BattleSamples.cover = { Shape.Folded }

        return MenuParityTest().wayToTheNextQuest()
    }

    /** The line keeps away from these on its own, but the light is at all edges of all screens. */
    @TestFactory
    fun `lists and maps with the light at the edges`(): List<DynamicTest> {
        BattleSamples.cover = { Shape.Slim }

        return QuestMapTest().`chapters on the Terminal`() + FreeQuestTest().`maps and quest lists`() +
            PartyWindowTest().`marks of the windows`() + MissionWalkTest().`real screens`() +
            InterludeTest().`lists of the game`() + WeeklyMissionTest().`missions of a real account`() +
            SideQuestReaderTest().run { `interludes on the screen`() + `daily quests on the screen`() }
    }

    @Test
    fun `places to raise a servant with the light at the edges`() {
        BattleSamples.cover = { Shape.Slim }

        FreeQuestTest().`numbers on the banners`()
        EnhancePlacesTest().run {
            `the places are found in both shapes of the screen`()
            `the QP is read in both shapes of the screen`()
            `they are not found on other screens`()
        }
    }

    private fun line(width: Int) = RunLine(width / 2f)

    @Test
    fun `the button stays at the same place on a long phone`() {
        for (width in listOf(2340, 2400, 2520)) {
            assertEquals(line(width).center(Shape.Open), line(width).center(Shape.Folded), "$width")
            assertTrue(line(width).hasRoomForWins)
        }
    }

    /** There are no pictures of all of them. */
    @Test
    fun `no title is covered on any screen`() {
        for (width in listOf(1920, 2160, 2340, 2400, 2520)) {
            for (shape in listOf(Shape.Open, Shape.Flat, Shape.Slim)) {
                val right = line(width).right(shape, hasWins = true) * 2
                for (title in MenuMark.titles) {
                    val first = MenuStage(width).x(checkNotNull(title.at)) + title.letters.first().first
                    // Nothing else may stand in front of a title
                    assertTrue(right < first - 110, "$title on $width")
                }
            }
        }
    }

    @Test
    fun `it fits between the enemies and the number of the wave`() {
        for (width in listOf(2160, 2340, 2400, 2520)) {
            assertTrue(line(width).left(Shape.Folded) >= 638, "$width")
            assertTrue(line(width).right(Shape.Folded, hasWins = true) <= width / 2 - 339, "$width")
        }
        assertEquals(588.5f..650.5f, line(1920).run { left(Shape.Folded)..right(Shape.Folded, hasWins = true) })
    }

    @Test
    fun `it is as small as the game on a tablet`() {
        assertEquals(619.5f * 3 / 4, line(1440).center(Shape.Folded))
        assertEquals(120f, line(1440).left(Shape.Open))
    }
}
