package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.FgoGameAreaManager
import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.fate_grand_automata.scripts.fgagent.AiScript.Screen
import io.github.fate_grand_automata.scripts.fgagent.account.AccountSamples
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.findFast
import io.github.fate_grand_automata.scripts.locations.Locations
import io.github.fate_grand_automata.scripts.locations.ScriptAreaTransforms
import io.github.fate_grand_automata.scripts.prefs.IPreferences
import io.github.lib_automata.Location
import io.github.lib_automata.PlatformImpl
import io.github.lib_automata.RealScale
import io.github.lib_automata.Region
import io.github.lib_automata.Size
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.TestFactory
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the game says and asks before a quest that has rules for the party, on both shapes of screen */
class PartyWindowTest {
    private enum class Mark(val file: String, val region: Locations.() -> Region) {
        Start("start_battle", { startQuestRegion }),
        Notice("notice_close", { noticeCloseRegion }),
        Rules("notice_close", { rulesCloseRegion }),
        AutoParty("auto_party", { autoPartyRegion }),
        Confirm("confirm_party", { startQuestRegion }),
        Stop("stop_question", { stopQuestionRegion }),
        StartQuestion("start_question", { startQuestionRegion }),
        StartScene("start_scene_question", { startQuestionRegion }),
    }

    @TestFactory
    fun `marks of the windows`() = AccountSamples.each("party-windows") { (file, expected) ->
        val screen = BattleSamples.screen(
            BattleSamples.local(AccountSamples.folder.resolve(file)),
            RunActivity.Party,
        )
        val size = Size(screen.width, screen.height)
        val locations = locations(size)
        val scale = screen.height / 1440.0

        val seen = Mark.entries.filter { mark ->
            val place = mark.region(locations)
            val left = (place.x * scale).roundToInt().coerceAtLeast(0)
            val top = (place.y * scale).roundToInt()
            val part = GrayImage.of(
                screen,
                left,
                top,
                minOf((place.width * scale).roundToInt(), screen.width - left),
                minOf((place.height * scale).roundToInt(), screen.height - top),
            )
            val score = GrayImage.of(BattleSamples.asset("Kr/${mark.file}.png")).findFast(part)?.score ?: 0.0

            score > MIN_SIMILARITY
        }

        assertEquals(expected, seen.joinToString(" "))
    }

    /** The button below the question looks like the one that closes the rules, and the party can be seen behind both. */
    @Test
    fun `the question comes before the rules and the party`() {
        assertTrue(Screen.AutoParty < Screen.PartyRules && Screen.PartyRules < Screen.Party)
    }

    private fun locations(size: Size): Locations {
        val area = FgoGameAreaManager(size) { Location() }
        val prefs = mockk<IPreferences> { every { gameServer } returns GameServer.Kr }
        val platform = mockk<PlatformImpl> { every { canLongSwipe } returns true }

        return Locations(
            ScriptAreaTransforms(prefs, RealScale(area), area, platform),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
        )
    }

    private companion object {
        const val MIN_SIMILARITY = .8
    }
}
