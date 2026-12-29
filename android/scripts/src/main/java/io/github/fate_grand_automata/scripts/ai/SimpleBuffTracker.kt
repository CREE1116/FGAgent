package io.github.fate_grand_automata.scripts.ai

import io.github.fate_grand_automata.scripts.ai.SkillBuffEffect.Target
import io.github.fate_grand_automata.scripts.enums.CardTypeEnum

/**
 * What the game shows of a buff. How strong it is doesn't show.
 *
 * @param kinds what its icon can stand for, the most frequent first
 * @param turns and [times] as in [Buff]
 * @param isIcon if only the icon was seen, so [turns] and [times] are not known. The buff is there for one turn at least.
 */
data class ShownBuff(val kinds: List<BuffKind>, val turns: Double, val times: Int?, val isIcon: Boolean = false) {
    companion object {
        fun icon(kinds: List<BuffKind>) = ShownBuff(kinds, turns = 1.0, times = null, isIcon = true)
    }
}

/**
 * Remembers the buffs from skills that were used, because the screen does not show how strong they are. The tables know
 * what each skill leaves on whom and for how long ([SkillInfo.appliedBuffs]).
 *
 * What nobody can see is a guess: effects with a chance to fail work if that is more likely than not, and enemies have
 * none of the traits that some effects ask for.
 *
 * What NPs, enemies and triggered effects do, buffs that are removed and those that attacks of enemies use up are only known
 * once somebody has read them from the screen ([onAllyRead], [onEnemyRead]).
 *
 * Not tracked: what skills change about the battlefield ([AiBattleState.field]) or the NP
 * ([AllyState.npInUse]).
 */
class SimpleBuffTracker {
    /** @param attacks how many it is still good for, `null` = no limit */
    private data class Remembered(val buff: Buff, val attacks: Int?)

    private class Carrier(val servant: ServantInfo) {
        var turnsInFront = 0
        var buffs = emptyList<Remembered>()
    }

    /** @param uses the kinds of buffs that take part in it */
    private class Attack(val by: Carrier, val uses: Set<BuffKind>)

    private var front = emptyList<Carrier?>()
    private var reserve = emptyList<Carrier>()
    private val enemies = mutableMapOf<Int, List<Remembered>>()
    private val attacks = mutableListOf<Attack>()
    private var wave = 0

    /**
     * Adds what is remembered to [state].
     *
     * @param state in which the servants only have their [startingBuffs], no matter how many turns have passed
     */
    fun addTo(state: AiBattleState): AiBattleState {
        follow(state)

        return state.copy(
            front = state.front.mapIndexed { i, ally -> front[i]?.let { ally?.withBuffsOf(it) } ?: ally },
            reserve = state.reserve.mapIndexed { i, ally -> ally.withBuffsOf(reserve[i]) },
            enemies = state.enemies.mapIndexed { i, enemy -> enemy?.withBuffsOf(i) },
        )
    }

    /**
     * Skills count at the level that [AllyState.skillLevels] says, those of the Mystic Code at level 10.
     *
     * @param state right before the [action], as for [addTo]
     * @param choice which option was picked if the skill has some ([SkillBuffEffect.choice]), 0-based
     */
    fun onUsed(action: AiAction, state: AiBattleState, choice: Int = 0) {
        follow(state)

        when (action) {
            is AiAction.ServantSkill -> {
                val user = state.front[action.servantIdx] ?: return
                val skill = user.servant.skills[action.skillIdx]
                val level = user.skillLevels[action.skillIdx]
                apply(skill, state, action.servantIdx, action.allyTargetIdx, choice, level)
            }

            is AiAction.MasterSkill -> {
                val skill = state.mysticCode?.skills?.get(action.skillIdx) ?: return
                apply(skill, state, user = null, action.allyTargetIdx, choice)
            }

            is AiAction.OrderChange -> {
                val leaving = front[action.frontIdx] ?: return
                val entering = reserve[action.backIdx]
                front = front.mapIndexed { i, it -> if (i == action.frontIdx) entering else it }
                reserve = reserve.mapIndexed { i, it -> if (i == action.backIdx) leaving else it }
            }

            is AiAction.CommandCard -> {
                val card = state.hand.getOrNull(action.handIdx) ?: return
                val attacker = card.slot?.let { front.getOrNull(it) } ?: return
                if (state.front[card.slot]?.let(state::isStunned) == true) return
                attacks += Attack(attacker, setOfNotNull(BuffKind.ATK_UP, cardBuff(card.card)))
            }

            is AiAction.NoblePhantasm -> {
                val attacker = front[action.servantIdx] ?: return
                val np = state.front[action.servantIdx]?.noblePhantasm ?: return
                val uses = setOfNotNull(BuffKind.ATK_UP, BuffKind.NP_DMG_UP, cardBuff(np.card))
                attacks += Attack(attacker, if (np.isAttack) uses else emptySet())
            }

            is AiAction.SetTarget -> {}
        }
    }

    /** What is remembered of the ally in this slot */
    fun ofAlly(slot: Int): List<Buff> = front.getOrNull(slot)?.buffs.orEmpty().map { it.buff }

    /** What is remembered of the enemy with this position in [AiBattleState.enemies] */
    fun ofEnemy(position: Int): List<Buff> = enemies[position].orEmpty().map { it.buff }

    /**
     * Call it with everything that the game lists for this ally. What was remembered without being there is forgotten, and what
     * nobody knew of counts from now on, with a value of 0.
     *
     * @param visible kinds of buffs that the game lists. All others stay.
     * @param state as for [addTo]
     */
    fun onAllyRead(slot: Int, shown: List<ShownBuff>, visible: Set<BuffKind>, state: AiBattleState) {
        follow(state)
        val carrier = front[slot] ?: return
        val given = state.front[slot]?.buffs.orEmpty().mapNotNull { it.after(carrier.turnsInFront) }
        carrier.buffs = merge(carrier.buffs, shown, visible, given)
    }

    /** The same for the enemy with this [position] in [AiBattleState.enemies] */
    fun onEnemyRead(position: Int, shown: List<ShownBuff>, visible: Set<BuffKind>, state: AiBattleState) {
        follow(state)
        enemies[position] =
            merge(enemies[position].orEmpty(), shown, visible, state.enemies[position]?.buffs.orEmpty())
    }

    /** @param given are in the state already, so they aren't added once more */
    private fun merge(
        remembered: List<Remembered>,
        shown: List<ShownBuff>,
        visible: Set<BuffKind>,
        given: List<Buff>,
    ): List<Remembered> {
        val left = remembered.toMutableList()
        val known = given.toMutableList()
        val result = arrayOfNulls<Remembered>(shown.size)
        val open = shown.indices.toMutableList()

        // First those that are just as expected. Of the others only the kind has to be the same.
        for (isExact in listOf(true, false)) {
            fun ShownBuff.fits(buff: Buff) = buff.kind in kinds && (!isExact || (!isIcon && buff.turns == turns))
            open.removeAll { i ->
                val now = shown[i]
                val match = left.firstOrNull { now.fits(it.buff) }
                if (match != null) {
                    left -= match
                    result[i] = if (now.isIcon) {
                        match
                    } else {
                        Remembered(match.buff.copy(turns = now.turns, times = now.times), now.times)
                    }
                }

                match != null || known.firstOrNull { now.fits(it) }?.let { known.remove(it) } == true
            }
        }
        for (i in open) {
            val kind = shown[i].kinds.first()
            if (kind != BuffKind.OTHER) {
                result[i] = Remembered(Buff(kind, turns = shown[i].turns, times = shown[i].times), shown[i].times)
            }
        }

        return result.filterNotNull() + left.filter { it.buff.kind !in visible }
    }

    /** Our half of the turn and that of the enemies are over. Buffs of those in reserve stand still. */
    fun onTurnEnd() {
        useUpAttacks()

        for (carrier in front.filterNotNull()) {
            carrier.turnsInFront++
            carrier.buffs = carrier.buffs.mapNotNull { it.after(1) }
        }
        for ((enemy, buffs) in enemies) enemies[enemy] = buffs.mapNotNull { it.after(1) }
    }

    /** @param user slot, `null` for a master skill */
    private fun apply(
        skill: SkillInfo,
        state: AiBattleState,
        user: Int?,
        picked: Int,
        choice: Int,
        skillLevel: Int = SkillInfo.MAX_LEVEL,
    ) {
        for (effect in skill.appliedBuffs) {
            if (!isLikely(effect, state, choice, skillLevel)) continue

            val buff = effect.toBuff(skillLevel)
            // Nothing ever looks at those
            if (buff.kind == BuffKind.OTHER && buff.marks.isEmpty() && !buff.hasSubEffects) continue

            // Looks at the buffs as they are now, because effects can depend on earlier ones of the same skill
            fun reaches(unit: BattleUnit) =
                effect.reaches(unit) && (effect.needsHp.isEmpty() || state.hpShare(unit) in effect.needsHp.range())

            for (slot in slots(effect.target, state, user, picked)) {
                if (effect.target.isEnemy) {
                    val enemy = state.enemies[slot]?.withBuffsOf(slot) ?: continue
                    if (reaches(enemy)) enemies[slot] = enemies[slot].orEmpty() + Remembered(buff, effect.times)
                } else {
                    val carrier = front[slot] ?: continue
                    val ally = state.front[slot]?.withBuffsOf(carrier) ?: continue
                    if (reaches(ally)) carrier.buffs += Remembered(buff, effect.times)
                }
            }
        }
    }

    private fun isLikely(effect: SkillBuffEffect, state: AiBattleState, choice: Int, skillLevel: Int) =
        effect.chance(skillLevel) > EVEN &&
            (effect.roll.isEmpty() || (effect.roll[0] <= EVEN && EVEN < effect.roll[1])) &&
            (effect.choice == null || effect.choice == choice) &&
            state.heldStars >= effect.minStars &&
            (effect.whileField.isEmpty() || effect.whileField.any { it in state.field }) &&
            (effect.onlyWith.isEmpty() || front.any { it != null && it.servant.id in effect.onlyWith })

    /** Those who are aimed at and still standing */
    private fun slots(target: Target, state: AiBattleState, user: Int?, picked: Int) = when (target) {
        Target.SELF -> listOfNotNull(user)
        Target.ONE_ALLY -> listOf(picked)
        Target.ALL_ALLIES -> front.indices.toList()
        Target.OTHER_ALLIES -> front.indices - setOfNotNull(user)
        Target.NOT_ONE_ALLY -> front.indices - picked
        Target.ONE_ENEMY -> listOf(state.target)
        Target.ALL_ENEMIES -> state.enemies.indices.toList()
    }.filter { if (target.isEnemy) state.enemies.getOrNull(it).isStanding() else front.getOrNull(it) != null }

    /** "For the next 3 attacks". Only when the turn is over: all cards are picked before the first attack. */
    private fun useUpAttacks() {
        val attackers = attacks.map { it.by }
        // Three cards of one servant come with an Extra Attack
        if (attackers.size == CARDS_PER_TURN && attackers.distinct().size == 1) {
            attacks += Attack(attackers[0], setOf(BuffKind.ATK_UP))
        }

        for (attack in attacks) {
            attack.by.buffs = attack.by.buffs.mapNotNull {
                if (it.attacks == null || it.buff.kind !in attack.uses) {
                    it
                } else {
                    it.copy(attacks = it.attacks - 1).takeIf { left -> left.attacks != 0 }
                }
            }
        }
        attacks.clear()
    }

    /** Those who have fallen lose everything, and those from the reserve take their places. */
    private fun follow(state: AiBattleState) {
        if (state.wave != wave) enemies.clear()
        wave = state.wave
        enemies.keys.retainAll { state.enemies.getOrNull(it).isStanding() }

        val waiting = reserve.toMutableList()
        fun enter(servant: ServantInfo) =
            waiting.firstOrNull { it.servant.id == servant.id }?.also { waiting.remove(it) } ?: Carrier(servant)

        front = state.front.mapIndexed { i, ally ->
            when {
                ally == null || !ally.isStanding() -> null
                front.getOrNull(i)?.servant?.id == ally.servant.id -> front[i]
                else -> enter(ally.servant)
            }
        }
        reserve = state.reserve.map { enter(it.servant) }
    }

    private fun AllyState.withBuffsOf(carrier: Carrier) =
        copy(buffs = buffs.mapNotNull { it.after(carrier.turnsInFront) } + carrier.buffs.map { it.buff })

    private fun EnemyState.withBuffsOf(position: Int) = copy(buffs = buffs + ofEnemy(position))

    private fun Buff.after(passed: Int) = if (turns < 0) this else copy(turns = turns - passed).takeIf { it.turns > 0 }

    private fun Remembered.after(passed: Int) = buff.after(passed)?.let { copy(buff = it) }

    private fun List<Double>.range() = this[0]..this[1]

    private val Target.isEnemy get() = this == Target.ONE_ENEMY || this == Target.ALL_ENEMIES

    private fun cardBuff(card: CardTypeEnum) = when (card) {
        CardTypeEnum.Buster -> BuffKind.BUSTER_UP
        CardTypeEnum.Arts -> BuffKind.ARTS_UP
        CardTypeEnum.Quick -> BuffKind.QUICK_UP
        CardTypeEnum.Unknown -> null
    }

    private companion object {
        /** What the dice are expected to show */
        const val EVEN = 0.5
        const val CARDS_PER_TURN = 3
    }
}
