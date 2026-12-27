package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest.Kind
import io.github.fate_grand_automata.scripts.fgagent.account.MissionBook
import io.github.fate_grand_automata.scripts.fgagent.account.MissionGoal
import io.github.fate_grand_automata.scripts.fgagent.account.WeeklyMission
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MissionPlanTest {
    private val assets = File("../app/src/main/assets/quests")
    private val daily = MissionBook(File(assets, "missions.json").readText()).daily
    private val atlas = QuestAtlas(File(assets, "free_quests.json").readText())

    private fun plan(vararg wars: Int, level: Int = 40) = MissionPlan(daily, atlas.quests(wars.toSet()), level)

    private val giants = MissionGoal.EnemyTrait(2076, "초거대")
    private val divine = MissionGoal.EnemyTrait(2000, "신성")
    private val women = MissionGoal.Servant(2, "여성")
    private fun classes(vararg names: String) = MissionGoal.EnemyClass(names.toSet(), names.joinToString("·"))
    private fun mission(goal: MissionGoal?, wanted: Int, done: Int = 0) = WeeklyMission(goal, wanted, done)

    /** Clears whatever comes until nothing is left. @return how often, and the AP */
    private fun MissionPlan.run(missions: List<WeeklyMission>, hasWomen: Boolean = true): Pair<Int, Int> {
        var open = missions
        var battles = 0
        var ap = 0
        while (true) {
            update(open)
            val step = next() ?: return battles to ap
            repeat(step.times) {
                battles++
                ap += step.quest.ap
                onWon()
                open = open.map {
                    val goal = it.goal
                    val more = if (goal == null ||
                        (goal is MissionGoal.Servant && !hasWomen)
                    ) {
                        0
                    } else {
                        step.quest.brings(goal)
                    }
                    mission(goal, it.wanted, minOf(it.done + more, it.wanted))
                }
            }
            open = open.filter { it.left > 0 }
            assertTrue(battles < 100)
        }
    }

    @Test
    fun `a whole week`() {
        val week = listOf(
            mission(divine, 5),
            mission(women, 5),
            mission(classes("saber", "rider"), 15),
            mission(classes("archer", "assassin"), 15),
            mission(classes("lancer", "caster", "berserker"), 15),
            mission(MissionGoal.Drops, 5),
        )
        val plan = plan(100, 101, 102)
        val (battles, ap) = plan.run(week)

        assertEquals(emptyList(), plan.left.filter { it.left > 0 })
        println("$battles battles, $ap AP")
        assertTrue(battles <= 12 && ap <= 200)
    }

    @Test
    fun `there is no giant in the first chapters`() {
        val plan = plan(100, 101, 102, 103)
        plan.update(listOf(mission(MissionGoal.All, 6, 5), mission(giants, 5, 2)))

        assertNull(plan.next())
        assertEquals(listOf<MissionGoal?>(giants), plan.left.map { it.goal })
    }

    @Test
    fun `a later chapter has them`() {
        val plan = plan(100, 302)
        plan.update(listOf(mission(giants, 5, 2)))
        val step = plan.next()!!

        assertEquals(302, assertIs<FarmQuest.Free>(step.quest).war)
    }

    @Test
    fun `a party without such a servant ends it`() {
        val (battles, _) = plan(100).run(listOf(mission(women, 5)), hasWomen = false)

        assertEquals(5, battles)
    }

    @Test
    fun `a mission that two quests did not bring on is left`() {
        val plan = plan(100, 101, 102)
        val undead = MissionGoal.EnemyTrait(1002, "사령")
        val missions = listOf(mission(undead, 5))
        val tried = mutableListOf<FarmQuest>()
        while (true) {
            plan.update(missions)
            tried += plan.next()?.quest ?: break
            plan.onWon()
        }

        assertEquals(2, tried.size)
        assertEquals(2, tried.distinct().size)
        assertEquals(listOf<MissionGoal?>(undead), plan.left.map { it.goal })
    }

    @Test
    fun `an apple does not count against a quest`() {
        val plan = plan(100)
        val missions = listOf(mission(classes("saber"), 15))
        plan.update(missions)
        val step = plan.next()
        plan.update(missions)

        assertEquals(step, plan.next())
    }

    @Test
    fun `a lost training ground is tried again on a lower level`() {
        val plan = plan()
        plan.update(listOf(mission(classes("berserker"), 15)))
        val quest = assertIs<FarmQuest.Daily>(plan.next()!!.quest)
        assertEquals(Triple(Kind.Training, "berserker", 40), Triple(quest.kind, quest.className, quest.level))
        plan.onLost(quest)

        assertEquals(25, assertIs<FarmQuest.Daily>(plan.next()!!.quest).level)
    }

    @Test
    fun `what can't be read is left`() {
        val plan = plan(100)
        plan.update(listOf(mission(null, 1)))

        assertNull(plan.next())
        assertEquals(1, plan.left.size)
    }
}
