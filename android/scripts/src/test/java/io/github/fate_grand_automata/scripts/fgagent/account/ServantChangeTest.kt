package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.account.ServantChange.Kind
import kotlin.test.Test
import kotlin.test.assertEquals

class ServantChangeTest {
    private val gil = OwnedServant(12, level = 50, skills = listOf(4, 1, 1), lockedSkills = listOf(3))
    private val before = Account(listOf(gil, OwnedServant(15)))

    @Test
    fun `who is new and who has grown`() {
        val grown = gil.copy(
            level = 60,
            np = 2,
            skills = listOf(5, 1, 1),
            lockedSkills = emptyList(),
            appends = listOf(0, 3, 0, 0, 0),
        )
        val changes = Account(listOf(OwnedServant(17), grown, OwnedServant(15))).changesSince(before)

        assertEquals(listOf(17 to true, 12 to false), changes.map { it.now.number to (it.before == null) })
        assertEquals(emptyList(), changes[0].steps)
        assertEquals(
            listOf(
                Triple(Kind.Level, "50", "60"),
                Triple(Kind.Np, "1", "2"),
                Triple(Kind.Skills, "4/1/-", "5/1/1"),
                Triple(Kind.Appends, "-/-/-/-/-", "-/3/-/-/-"),
            ),
            changes[1].steps,
        )
    }

    @Test
    fun `a skill that was only unlocked is a change too`() {
        val change = before.copy(servants = listOf(gil.copy(lockedSkills = emptyList()))).changesSince(before).single()

        assertEquals(listOf(Triple(Kind.Skills, "4/1/-", "4/1/1")), change.steps)
    }

    @Test
    fun `nothing to say`() {
        assertEquals(emptyList(), before.changesSince(before))
        // More cards of somebody make nobody stronger
        assertEquals(emptyList(), before.copy(servants = listOf(gil.copy(cards = 2))).changesSince(before))
        // Everybody is new in the first scan
        assertEquals(emptyList(), before.changesSince(Account()))
    }
}
