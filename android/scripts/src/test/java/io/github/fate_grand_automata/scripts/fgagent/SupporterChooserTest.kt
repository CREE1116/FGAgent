package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.fgagent.decks.Decks
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.fgagent.decks.Supporters
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SupporterChooserTest {
    private val supporters = Supporters(Decks.book)
    private fun chooser(card: String) = SupporterChooser(card, supporters)

    @Test
    fun `who counts as a supporter`() {
        assertTrue(setOf(OBERON, KOYANSKAYA, MERLIN) == supporters.of("BUSTER").take(3).toSet())
        assertEquals(CASTORIA, supporters.of("ARTS").first())
        assertEquals(setOf(SKADI, RULER_SKADI), supporters.of("QUICK").take(2).toSet())
        // They help everybody, and are the last ones
        assertTrue(listOf("BUSTER", "ARTS", "QUICK").all { WAVER in supporters.of(it).drop(1) })
        // Strong fighters who also give a bit to others
        assertTrue(supporters.numbers.intersect(setOf(KUKULKAN, ARCUEID)).isEmpty())
        assertTrue(supporters.numbers.size < 15, "${supporters.numbers}")
    }

    @Test
    fun `the tabs of the supporters come before all`() {
        val (assassin, caster, extra) = listOf(SupportClass.Assassin, SupportClass.Caster, SupportClass.Extra)
        val good = listOf(SupportClass.Saber)

        assertEquals(listOf(assassin, extra, SupportClass.All), chooser("BUSTER").tabs(good))
        assertEquals(listOf(caster, SupportClass.All), chooser("ARTS").tabs(good))
        assertEquals(listOf(caster, extra, SupportClass.All), chooser("QUICK").tabs(good))
    }

    @Test
    fun `a raised one who fits is taken at once`() {
        val koyanskaya = StoryFriend(KOYANSKAYA, 90)
        val fighter = StoryFriend(ARCUEID, 120)

        assertEquals(koyanskaya, chooser("BUSTER").chooseAtOnce(listOf(fighter, koyanskaya)))
        // There may be a better one on the next tab
        assertNull(chooser("BUSTER").chooseAtOnce(listOf(fighter, StoryFriend(KOYANSKAYA, 70), StoryFriend(WAVER, 90))))
        assertNull(chooser("ARTS").chooseAtOnce(listOf(koyanskaya)))
    }

    @Test
    fun `the best of those who were seen`() {
        val young = StoryFriend(KOYANSKAYA, 70)
        val waver = StoryFriend(WAVER, 90)

        assertEquals(waver, chooser("BUSTER").choose(listOf(young, waver, StoryFriend(ARCUEID, 120))))
        assertEquals(young, chooser("BUSTER").choose(listOf(young, StoryFriend(ARCUEID, 120))))
        // Then it is the strongest one, as without a chooser
        assertNull(chooser("BUSTER").choose(listOf(StoryFriend(KOYANSKAYA, 20), StoryFriend(CASTORIA, 90))))
    }

    private companion object {
        const val WAVER = 37
        const val MERLIN = 150
        const val SKADI = 215
        const val CASTORIA = 284
        const val KOYANSKAYA = 314
        const val OBERON = 316
        const val ARCUEID = 351
        const val RULER_SKADI = 357
        const val KUKULKAN = 373
    }
}
