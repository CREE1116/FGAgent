package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.ai.AiAction
import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.ai.AllyState
import io.github.fate_grand_automata.scripts.ai.Buff
import io.github.fate_grand_automata.scripts.ai.BuffKind
import io.github.fate_grand_automata.scripts.ai.BuffKind.ATK_UP
import io.github.fate_grand_automata.scripts.ai.BuffKind.DEF_DOWN
import io.github.fate_grand_automata.scripts.ai.BuffKind.EVADE
import io.github.fate_grand_automata.scripts.ai.BuffKind.OTHER
import io.github.fate_grand_automata.scripts.ai.BuffKind.SPECIAL_INVULN
import io.github.fate_grand_automata.scripts.ai.EnemyState
import io.github.fate_grand_automata.scripts.ai.ServantTables
import io.github.fate_grand_automata.scripts.ai.SimpleBuffTracker
import io.github.fate_grand_automata.scripts.hud.BuffIcon
import io.github.fate_grand_automata.scripts.hud.SeenBuff
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class BuffWatchTest {
    private val battle = FakeBattle().apply { showsBuffs = true }
    private val tracker = SimpleBuffTracker()
    private val log = mutableListOf<String>()
    private val watch = BuffWatch(battle, tracker, { isGimmick }, { isEnemy, _ -> casts[isEnemy].orEmpty() }) {
        log +=
            it
    }
    private var casts = emptyMap<Boolean, List<Buff>>()
    private var isGimmick = true
    private val enemy = BuffOwner(isEnemy = true, 1)
    private val ally = BuffOwner(isEnemy = false, 0)

    private val castoria = assertNotNull(tables.find("castoria"))
        .let { AllyState(it, hp = it.hp, np = 0.0, cooldowns = listOf(0, 0, 0), buffs = emptyList()) }
    private val state = AiBattleState(
        front = List(3) { castoria },
        reserve = emptyList(),
        enemies = List(3) { EnemyState("saber", hp = 50_000, maxHp = 50_000, charge = 0, maxCharge = 3) },
        target = 1,
        hand = emptyList(),
        turn = 1,
        wave = 1,
        waves = 3,
        mysticCode = null,
        masterCooldowns = listOf(0, 0, 0),
    )

    private fun icon(vararg kinds: BuffKind, number: Int = 300 + kinds[0].ordinal) = BuffIcon(number, kinds.toList())

    /** @param read who is looked at in this turn */
    private fun turn(vararg read: BuffOwner, state: AiBattleState = this.state, use: () -> Unit = {}) {
        battle.done.clear()
        watch.turnBegins(state) { it }
        assertEquals(read.map { "read $it" }, battle.done)
        use()
        watch.turnEnds(state) { it }
    }

    private fun show(owner: BuffOwner, vararg seen: SeenBuff) {
        battle.icons[owner] = seen.mapNotNull { it.icon }
        battle.windows[owner] = seen.toList()
    }

    private fun attackUp() = tracker.addTo(state).run { total(front[0]!!, ATK_UP) }

    @Test
    fun `an enemy is only looked at after it got something new`() {
        turn()
        tracker.onTurnEnd()

        show(enemy, SeenBuff(icon(EVADE), 2, 3), SeenBuff(icon(OTHER), 3, null))
        turn(enemy)
        assertEquals(listOf(Buff(EVADE, turns = 2.0, times = 3)), tracker.addTo(state).enemies[1]!!.buffs)
        assertEquals(
            listOf("Buffs of enemy 2: [EVADE 2T 3x, ${300 + OTHER.ordinal} 3T] (new: EVADE ${300 + OTHER.ordinal})"),
            log,
        )
        tracker.onTurnEnd()

        // Nothing new, and the turns are counted
        turn()
        assertEquals(listOf(Buff(EVADE, turns = 1.0, times = 3)), tracker.addTo(state).enemies[1]!!.buffs)
        tracker.onTurnEnd()

        show(enemy, SeenBuff(icon(OTHER), 1, null))
        turn()
        assertEquals(emptyList(), tracker.addTo(state).enemies[1]!!.buffs)
    }

    @Test
    fun `the same buff again after the old one has ended`() {
        show(enemy, SeenBuff(icon(EVADE), 1, null))
        turn(enemy)
        tracker.onTurnEnd()

        turn(enemy)
        assertEquals(listOf(Buff(EVADE, turns = 1.0)), tracker.addTo(state).enemies[1]!!.buffs)
    }

    @Test
    fun `one that was used up is gone`() {
        show(enemy, SeenBuff(icon(EVADE), 3, 1))
        turn(enemy)
        tracker.onTurnEnd()

        show(enemy)
        turn(enemy)
        assertEquals(emptyList(), tracker.addTo(state).enemies[1]!!.buffs)
    }

    /** They are known without a look, and how strong they are only from the tables. */
    @Test
    fun `our own skills need no look, and keep their values`() {
        turn {
            tracker.onUsed(AiAction.ServantSkill(servantIdx = 0, skillIdx = 0, allyTargetIdx = 0), state)
            for (slot in 0..2) battle.icons[BuffOwner(false, slot)] = listOf(icon(ATK_UP))
        }
        tracker.onTurnEnd()
        turn()
        assertEquals(0.2, attackUp(), 1e-6)

        // An enemy adds something. What was known stays as strong.
        show(ally, SeenBuff(icon(ATK_UP), 2, null), SeenBuff(icon(DEF_DOWN), 3, null))
        turn(ally)
        assertEquals(0.2, attackUp(), 1e-6)
        assertEquals(listOf(Buff(DEF_DOWN, turns = 3.0)), tracker.ofAlly(0).filter { it.kind == DEF_DOWN })
    }

    @Test
    fun `without the window only the icons count, and the next turn looks again`() {
        battle.icons[enemy] = listOf(icon(EVADE))
        battle.windows[enemy] = null
        turn(enemy)
        assertEquals(listOf(Buff(EVADE, turns = 1.0)), tracker.addTo(state).enemies[1]!!.buffs)
        tracker.onTurnEnd()

        show(enemy, SeenBuff(icon(EVADE), 2, null))
        turn(enemy)
        assertEquals(listOf(Buff(EVADE, turns = 2.0)), tracker.addTo(state).enemies[1]!!.buffs)
    }

    /** Usual quests are played again and again, so nothing may take long. */
    @Test
    fun `without a gimmick no window is ever opened`() {
        isGimmick = false
        show(enemy, SeenBuff(icon(EVADE), 2, null))
        repeat(3) {
            turn {
                if (it == 0) {
                    tracker.onUsed(AiAction.ServantSkill(servantIdx = 0, skillIdx = 0, allyTargetIdx = 0), state)
                    for (slot in 0..2) battle.icons[BuffOwner(false, slot)] = listOf(icon(ATK_UP))
                }
            }
            // As long as its icon is there
            assertEquals(listOf(Buff(EVADE, turns = 1.0)), tracker.addTo(state).enemies[1]!!.buffs)
            tracker.onTurnEnd()
        }
        assertEquals(emptyList(), log)

        show(enemy)
        turn()
        assertEquals(emptyList(), tracker.addTo(state).enemies[1]!!.buffs)
    }

    /** An icon doesn't say how long, so what is known from the tables stays. */
    @Test
    fun `icons leave what was known as it is`() {
        isGimmick = false
        turn {
            tracker.onUsed(AiAction.ServantSkill(servantIdx = 0, skillIdx = 0, allyTargetIdx = 0), state)
            for (slot in 0..2) battle.icons[BuffOwner(false, slot)] = listOf(icon(ATK_UP))
        }
        val before = tracker.ofAlly(0).single { it.kind == ATK_UP }

        battle.icons[ally] = listOf(icon(ATK_UP), icon(DEF_DOWN))
        turn()

        assertEquals(before, tracker.ofAlly(0).single { it.kind == ATK_UP })
        assertEquals(Buff(DEF_DOWN, turns = 1.0), tracker.ofAlly(0).single { it.kind == DEF_DOWN })
    }

    @Test
    fun `other enemies of the next wave`() {
        show(enemy, SeenBuff(icon(OTHER), null, null))
        turn(enemy)
        tracker.onTurnEnd()

        turn(enemy, state = state.copy(wave = 2))
        tracker.onTurnEnd()
        // Nobody opens the window of somebody who has fallen
        val fallen = state.enemies.map { it!!.copy(hp = 0) }
        turn(state = state.copy(wave = 3, enemies = fallen))
    }

    @Test
    fun `nobody looks for what enemies of the last wave had`() {
        show(enemy, SeenBuff(icon(EVADE), 3, null))
        turn(enemy)
        tracker.onTurnEnd()

        show(enemy)
        turn(state = state.copy(wave = 2))
    }

    /** The story database knows it, with its value. */
    @Test
    fun `what the state says already is not added once more`() {
        val listed = state.copy(
            enemies = state.enemies.map { it!!.copy(buffs = listOf(Buff(DEF_DOWN, 0.3), Buff(ATK_UP, 0.1))) },
        )
        show(enemy, SeenBuff(icon(ATK_UP), null, null), SeenBuff(icon(DEF_DOWN), null, null))
        turn(enemy, state = listed)

        assertEquals(listed.enemies[1]!!.buffs, tracker.addTo(listed).enemies[1]!!.buffs)
    }

    /** The window says how long, and the story database how strong. */
    @Test
    fun `what enemies can do tells the value`() {
        casts = mapOf(true to listOf(Buff(ATK_UP, 0.3, turns = 3.0)), false to listOf(Buff(DEF_DOWN, 0.2, turns = 3.0)))
        show(enemy, SeenBuff(icon(ATK_UP), 2, null))
        show(ally, SeenBuff(icon(DEF_DOWN), 3, null))
        turn(ally, enemy)

        assertEquals(listOf(Buff(ATK_UP, 0.3, turns = 2.0)), tracker.addTo(state).enemies[1]!!.buffs)
        assertEquals(listOf(Buff(DEF_DOWN, 0.2, turns = 3.0)), tracker.ofAlly(0))
    }

    /** It takes seconds to open a window, and the tables know better. */
    @Test
    fun `what our own noble phantasms leave needs no look`() {
        val ready = state.copy(front = state.front.map { it!!.copy(np = 100.0) })
        val attackUp = icon(ATK_UP)
        turn(state = ready)
        tracker.onUsed(AiAction.NoblePhantasm(0), ready)
        tracker.onTurnEnd()

        for (slot in 0..2) battle.icons[BuffOwner(false, slot)] = listOf(attackUp, icon(SPECIAL_INVULN))
        turn()
        assertEquals(0.3, attackUp(), 1e-6)
        tracker.onTurnEnd()

        // One more than that is from somebody else
        show(ally, SeenBuff(attackUp, 1, null), SeenBuff(attackUp, 3, null), SeenBuff(icon(SPECIAL_INVULN), 1, 1))
        turn(ally)
        assertEquals(listOf(0.3, 0.0), tracker.ofAlly(0).filter { it.kind == ATK_UP }.map { it.value })
    }

    /** An enemy can resist, or the battle can be over before the NP. */
    @Test
    fun `a noble phantasm that has left nothing`() {
        isGimmick = false
        val ready = state.copy(front = state.front.map { it!!.copy(np = 100.0) })
        turn(state = ready)
        tracker.onUsed(AiAction.NoblePhantasm(0), ready)
        tracker.onTurnEnd()
        assertEquals(0.3, attackUp(), 1e-6)

        turn()
        assertEquals(0.0, attackUp())
    }

    private companion object {
        val tables = ServantTables.parse(File("../app/src/main/assets/ai/fgo_android_tables.json").readText())
    }
}
