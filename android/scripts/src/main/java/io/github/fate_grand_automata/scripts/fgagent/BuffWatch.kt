package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.ai.Buff
import io.github.fate_grand_automata.scripts.ai.BuffKind
import io.github.fate_grand_automata.scripts.ai.ShownBuff
import io.github.fate_grand_automata.scripts.ai.SimpleBuffTracker
import io.github.fate_grand_automata.scripts.ai.isStanding
import io.github.fate_grand_automata.scripts.hud.BuffIcon

/** Who carries buffs. @param slot on the screen, 0-based */
data class BuffOwner(val isEnemy: Boolean, val slot: Int) {
    override fun toString() = "${if (isEnemy) "enemy" else "ally"} ${slot + 1}"
}

/**
 * Tells the [tracker] about buffs that nobody could foresee: those from skills and Noble Phantasms of the enemies.
 *
 * The icons on the battle screen say when there is something new. In a battle with a gimmick, the window that lists the buffs of
 * that unit is opened then. It says how many turns are left, but takes 1 to 30 seconds for each unit. That is too long for quests that
 * are played again and again, so there only the icons count.
 *
 * @param isGimmick asked in each turn, because the battle may not be known at first
 * @param castsOn what the enemies can have left on an enemy (`true`) or an ally with this position
 */
class BuffWatch(
    private val game: BattleGame,
    private val tracker: SimpleBuffTracker,
    private val isGimmick: () -> Boolean,
    private val castsOn: (isEnemy: Boolean, position: Int) -> List<Buff> = { _, _ -> emptyList() },
    private val log: (String) -> Unit,
) {
    /** What was there before the last attack, without what has ended since */
    private var before = emptyMap<BuffOwner, List<BuffIcon>>()

    /** What the [tracker] knew of then */
    private var known = emptyMap<BuffOwner, List<BuffKind>>()
    private var wave = 0

    /**
     * Call it once per turn, before anything is used.
     *
     * @param state without the buffs of the [tracker]
     * @param slotOf where the enemy with this position in [AiBattleState.enemies] is on the screen
     */
    fun turnBegins(state: AiBattleState, slotOf: (Int) -> Int) {
        if (state.wave != wave) {
            before = before.filterKeys { !it.isEnemy }
            known = known.filterKeys { !it.isEnemy }
        }
        wave = state.wave
        // Forgets those who are gone, or the enemies of the last wave would be missed
        tracker.addTo(state)

        val icons = game.buffIcons() ?: return
        val visible = game.visibleBuffs
        for ((owner, position) in owners(state, slotOf)) {
            val now = icons[owner].orEmpty()
            val remembered = expected(owner, position).map { it.kind }
            val expected = remembered.toSet() intersect visible
            // Our own NPs were played since the last look, and the tracker knows what they leave
            val ours = known[owner].orEmpty().fold(remembered) { left, kind -> left - kind }
            val new = (now - before[owner].orEmpty()).without(ours)
            val gone = expected.filter { kind -> now.none { kind in it.kinds } }
            if (new.isEmpty() && gone.isEmpty()) continue

            val seen = if (isGimmick()) game.readBuffs(owner, now) else null
            val why = listOf("new" to new, "gone" to gone).filter { (_, what) -> what.isNotEmpty() }
                .joinToString { (name, what) -> "$name: ${what.joinToString(" ")}" }
            if (isGimmick()) log("Buffs of $owner: ${seen ?: "not readable, only the icons $now"} ($why)")
            val shown = seen?.mapNotNull { buff ->
                buff.icon?.let { ShownBuff(it.kinds, buff.turns?.toDouble() ?: -1.0, buff.times) }
            } ?: now.map { ShownBuff.icon(it.kinds) }
            val casts = castsOn(owner.isEnemy, position)
            if (owner.isEnemy) {
                tracker.onEnemyRead(position, shown, visible, state, casts)
            } else {
                tracker.onAllyRead(position, shown, visible, state, casts)
            }
        }
    }

    /** Call it before the cards are opened, after the last look at the battle. */
    fun turnEnds(state: AiBattleState, slotOf: (Int) -> Int) {
        val icons = game.buffIcons() ?: return

        val owners = owners(state, slotOf)
        before = owners.associate { (owner, position) ->
            val ending = expected(owner, position).filter { it.turns in 0.0..1.0 }.map { it.kind }

            owner to icons[owner].orEmpty().without(ending)
        }
        known = owners.associate { (owner, position) -> owner to expected(owner, position).map { it.kind } }
    }

    private fun expected(owner: BuffOwner, position: Int) =
        if (owner.isEnemy) tracker.ofEnemy(position) else tracker.ofAlly(position)

    /** Everybody who stands there, with their positions in [state] */
    private fun owners(state: AiBattleState, slotOf: (Int) -> Int) = state.front.withIndex().filter { (_, ally) ->
        ally.isStanding()
    }.map { BuffOwner(false, it.index) to it.index } +
        state.enemies.withIndex().filter { (_, enemy) -> enemy.isStanding() }
            .map { BuffOwner(true, slotOf(it.index)) to it.index }

    /** One icon less for each of the [kinds] */
    private fun List<BuffIcon>.without(kinds: List<BuffKind>) = kinds.fold(this) { left, kind ->
        left.firstOrNull { kind in it.kinds }?.let { left - it } ?: left
    }

    /** Each one only counts as often as it is in [other] */
    private operator fun List<BuffIcon>.minus(other: List<BuffIcon>): List<BuffIcon> =
        other.fold(toMutableList()) { left, icon -> left.apply { remove(icon) } }
}
