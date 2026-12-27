package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.DailyPlan.Step
import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DailyPlanTest {
    /** Everything is won. @return what was fought */
    private fun DailyPlan.winAll() = generateSequence { next?.also { onWon() } }.toList()

    @Test
    fun `each kind as often as it is wanted`() {
        val plan = DailyPlan(mapOf(Kind.Qp to 1, Kind.Embers to 2, Kind.Training to 0), 40)

        assertEquals(listOf(Step(Kind.Embers, 40), Step(Kind.Embers, 40), Step(Kind.Qp, 40)), plan.winAll())
        assertEquals(emptySet(), plan.givenUp)
    }

    @Test
    fun `nothing is wanted`() {
        assertNull(DailyPlan(Kind.entries.associateWith { 0 }, 80).next)
        assertNull(DailyPlan(emptyMap(), 80).next)
    }

    @Test
    fun `after a defeat with an easier one, but only of this kind`() {
        val plan = DailyPlan(mapOf(Kind.Embers to 2, Kind.Qp to 1), 80)
        plan.onLost(80)
        assertEquals(Step(Kind.Embers, 60), plan.next)
        // The game had only an easier one
        plan.onLost(40)

        assertEquals(listOf(Step(Kind.Embers, 25), Step(Kind.Embers, 25), Step(Kind.Qp, 80)), plan.winAll())
        assertEquals(emptySet(), plan.givenUp)
    }

    @Test
    fun `a kind is given up if the easiest one is lost`() {
        val plan = DailyPlan(mapOf(Kind.Embers to 1, Kind.Qp to 1), 10)
        plan.onLost(null)
        assertEquals(Step(Kind.Embers, 5), plan.next)
        plan.onLost(5)

        assertEquals(listOf(Step(Kind.Qp, 10)), plan.winAll())
        assertEquals(setOf(Kind.Embers), plan.givenUp)
        // Nothing happens after the end
        plan.onLost(5)
    }

    @Test
    fun `a kind that is not there today`() {
        val plan = DailyPlan(Kind.entries.associateWith { 1 }, 40)
        plan.onWon()
        plan.leaveOut()

        assertEquals(listOf(Step(Kind.Qp, 40)), plan.winAll())
        assertEquals(setOf(Kind.Training), plan.givenUp)
    }
}
