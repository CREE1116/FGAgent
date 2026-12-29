package io.github.fate_grand_automata.scripts.fgagent.party

import io.github.fate_grand_automata.scripts.fgagent.PartyPlaces
import io.github.fate_grand_automata.scripts.fgagent.PartyScreenReader
import io.github.fate_grand_automata.scripts.fgagent.RunActivity
import io.github.fate_grand_automata.scripts.fgagent.account.AccountSamples
import io.github.fate_grand_automata.scripts.fgagent.account.ListLayout
import io.github.fate_grand_automata.scripts.fgagent.account.MenuMark
import io.github.fate_grand_automata.scripts.fgagent.account.MenuWord
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The party screen has to read the same here as in FGAgent (`python -m harness.compare_account party`). */
open class PartyParityTest {
    private val readers by lazy { PartyReaders.of(AccountSamples.readers, AccountSamples.pictures("item_digits")) }

    @TestFactory
    fun parties() = AccountSamples.each("parties") { (file, number, cancel, words) ->
        val picture = AccountSamples.picture(file, RunActivity.Party)
        val seen = listOf(
            "select" to MenuWord.Select,
            "support" to MenuWord.Support,
        ).joinToString(" ") { (name, word) ->
            "$name:" + PLACES.filter { readers.menus.isInPlace(picture, word, it) }.joinToString(",")
        }

        assertEquals(number.toIntOrNull(), picture.partyNumber())
        assertEquals(cancel == "cancel", readers.menus.find(picture, MenuMark.CancelChanges) != null)
        assertEquals(words, seen)
    }

    /** Those before a battle, in both sizes. After a scene the button says something else. */
    @TestFactory
    fun beforeBattles(): List<DynamicTest> {
        val reader = LiveBattlePartyReader(
            listOf("start_quest", "start_quest_small", "start_battle").map { BattleSamples.asset("Kr/$it.png") },
            parties,
        )
        val shown = listOf("before" to true, "before_wide" to true, "after_scene" to true, "changed_wide" to false)

        return shown.map { (name, isShown) ->
            DynamicTest.dynamicTest(name) {
                val picture = AccountSamples.picture("battle_party_$name.png", RunActivity.Party)

                assertEquals(isShown, reader.isShown(picture))
                assertEquals(!isShown, readers.menus.find(picture, MenuMark.CancelChanges) != null)
                assertEquals(2, reader.support(picture))
                assertEquals(null, readers.menus.find(picture, MenuMark.TitleParty))
            }
        } + AccountSamples.lines("parties").map { it.substringBefore('\t') }.map { file ->
            // One of them is from before a battle too
            DynamicTest.dynamicTest(file) {
                assertEquals(file == "parties-01.png", reader.isShown(AccountSamples.picture(file, RunActivity.Party)))
            }
        }
    }

    private val parties by lazy {
        val marks = AccountSamples.pictures("marks")
        val places = PartyPlaces(marks.getValue("party_cost"), marks.getValue("party_mystic_code"))

        PartyScreenReader(AccountSamples.pictures("party_digits"), places)
    }

    /** Everybody who has a cost, and where all places are, in both sizes. That of the support can have nothing to measure from */
    @TestFactory
    fun places() = listOf(
        "parties-01" to listOf(0, 1, 2, 5),
        "parties-02" to listOf(0, 1, 2),
        "battle_party_before" to listOf(0, 1, 2, 5),
        "battle_party_after_scene" to PLACES,
        "battle_party_before_wide" to listOf(0, 1, 2, 5),
        "battle_party_changed_wide" to PLACES,
    ).map { (name, taken) ->
        DynamicTest.dynamicTest(name) {
            val picture = AccountSamples.picture("$name.png", RunActivity.Party)
            assertEquals(taken, parties.read(picture.screen, centerX = picture.screen.width).places)

            val isWide = "wide" in name
            for ((place, x) in PLACE_X.withIndex()) {
                if (readers.menus.isInPlace(picture, MenuWord.Support, place)) continue
                val (left, top) = assertNotNull(readers.menus.findPlace(picture, place), "$place")
                assertTrue(abs(left - x - (if (isWide) 210 else 0)) <= 3, "$place: $left")
                assertTrue(abs(top - (if (isWide) 420 else 457)) <= 3, "$place: $top")
            }
        }
    }

    @Test
    fun `there are no places on other screens`() {
        for (file in listOf("lists-00.png", "party_lists-00.png", "party_lists-05.png", "wide-level-servant.png")) {
            val picture = AccountSamples.picture(file, RunActivity.Party)

            assertEquals(emptyList(), parties.read(picture.screen, centerX = picture.screen.width).places)
            assertTrue(PLACES.all { readers.menus.findPlace(picture, it) == null }, file)
        }
    }

    @TestFactory
    fun lists() = AccountSamples.each("party_lists") { (file, kind, cost, tiles) ->
        val picture = AccountSamples.picture(file, RunActivity.Party)
        val layout = if (kind == "ces") ListLayout.PartyCraftEssences else ListLayout.PartyServants

        assertEquals(cost.split("/").map { it.toInt() }, readers.cost(picture)?.let { listOf(it.used, it.limit) })
        assertEquals(
            tiles.replace(" | ", "\n"),
            readers.cards(picture, layout).joinToString("\n", transform = AccountSamples::text),
        )
    }
}
