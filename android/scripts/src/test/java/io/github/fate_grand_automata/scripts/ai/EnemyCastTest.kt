package io.github.fate_grand_automata.scripts.ai

import io.github.fate_grand_automata.scripts.ai.BuffKind.ATK_UP
import io.github.fate_grand_automata.scripts.ai.BuffKind.DEF_UP
import io.github.fate_grand_automata.scripts.ai.BuffKind.OTHER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EnemyCastTest {
    private fun shown(vararg kinds: BuffKind, turns: Double = 2.0) = ShownBuff(kinds.toList(), turns, times = null)
    private val weak = Buff(ATK_UP, 0.1, turns = 1.0)
    private val strong = Buff(ATK_UP, 0.3, turns = 3.0)

    @Test
    fun `the only one that it can be tells the value`() {
        assertEquals(Buff(ATK_UP, 0.3, turns = 2.0), shown(ATK_UP).explainedBy(listOf(strong, Buff(DEF_UP, 0.2))))
    }

    @Test
    fun `two that are as strong say the same`() {
        val casts = listOf(strong, strong.copy(turns = 5.0))
        assertEquals(Buff(ATK_UP, 0.3, turns = 2.0), shown(ATK_UP).explainedBy(casts))
    }

    /** Nobody guesses: 0 means that the value is not known. */
    @Test
    fun `without a cast or with several the value is not known`() {
        for (casts in listOf(emptyList(), listOf(Buff(DEF_UP, 0.2)), listOf(strong, strong.copy(value = 0.2)))) {
            assertEquals(Buff(ATK_UP, turns = 2.0), shown(ATK_UP).explainedBy(casts))
        }
    }

    @Test
    fun `one that would be over by now is not the one`() {
        assertEquals(0.3, shown(ATK_UP).explainedBy(listOf(weak, strong))?.value)
        // An icon doesn't say how many turns are left
        assertEquals(0.0, ShownBuff.icon(listOf(ATK_UP)).explainedBy(listOf(weak, strong))?.value)
    }

    @Test
    fun `an icon that stands for several kinds`() {
        assertEquals(Buff(DEF_UP, 0.2, turns = 2.0), shown(ATK_UP, DEF_UP).explainedBy(listOf(Buff(DEF_UP, 0.2))))
        // Both can be, so it is the more frequent one
        assertEquals(Buff(ATK_UP, turns = 2.0), shown(ATK_UP, DEF_UP).explainedBy(listOf(strong, Buff(DEF_UP, 0.2))))
    }

    @Test
    fun `conditions come along`() {
        val against = Buff(ATK_UP, 0.5, versus = listOf("divine"))
        assertEquals(against.copy(turns = 2.0), shown(ATK_UP).explainedBy(listOf(against)))
    }

    @Test
    fun `nothing that the model could use`() {
        assertNull(shown(OTHER).explainedBy(listOf(strong)))
    }
}
