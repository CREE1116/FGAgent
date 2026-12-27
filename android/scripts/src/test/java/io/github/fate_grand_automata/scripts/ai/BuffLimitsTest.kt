package io.github.fate_grand_automata.scripts.ai

import io.github.fate_grand_automata.scripts.enums.CardTypeEnum
import kotlin.test.Test
import kotlin.test.assertEquals

/** Some buffs only count for some cards, attacks or foes. */
class BuffLimitsTest {
    private val dragonSlayer = Buff(BuffKind.POWER_UP, 0.5, versus = listOf("dragon", "attributeSky"))
    private val forBuster = Buff(BuffKind.CRIT_DMG_UP, 0.3, card = "B")
    private val forCards = Buff(BuffKind.POWER_UP, 0.2, on = listOf("faceCard"))

    private fun foe(attribute: String?, vararg buffs: Buff) =
        EnemyState("saber", hp = 1, maxHp = 1, charge = 0, maxCharge = 3, attribute = attribute, buffs = buffs.toList())

    private fun state(unit: EnemyState) = AiBattleState(
        front = emptyList(),
        reserve = emptyList(),
        enemies = listOf(unit),
        target = 0,
        hand = emptyList(),
        turn = 1,
        wave = 1,
        waves = 1,
        mysticCode = null,
        masterCooldowns = listOf(0, 0, 0),
    )

    private fun power(buff: Buff, foe: BattleUnit?, attack: Set<String> = emptySet()): Double {
        val unit = foe(null, buff)
        return state(unit).total(unit, BuffKind.POWER_UP, foe = foe, attack = attack)
    }

    @Test
    fun againstSomeFoes() {
        assertEquals(0.5, power(dragonSlayer, foe("sky")))
        assertEquals(0.5, power(dragonSlayer.copy(versus = listOf("classSaber")), foe(null)))
        // The app doesn't know whether it is a dragon
        assertEquals(0.0, power(dragonSlayer, foe("earth")))
        assertEquals(0.0, power(dragonSlayer, foe = null))
    }

    @Test
    fun againstFoesWithADebuff() {
        val againstBurned = dragonSlayer.copy(versus = listOf("buffBurn"))

        assertEquals(0.0, power(againstBurned, foe("sky")))
        assertEquals(0.5, power(againstBurned, foe("sky", Buff(BuffKind.OTHER, marks = listOf("buffBurn")))))
    }

    @Test
    fun againstFoesWithAllTraits() {
        val both = dragonSlayer.copy(versus = listOf("classSaber", "attributeSky"), versusAll = true)

        assertEquals(0.5, power(both, foe("sky")))
        assertEquals(0.0, power(both, foe("earth")))
    }

    @Test
    fun forSomeCardsAndAttacks() {
        val unit = foe(null, forBuster)
        fun crit(card: CardTypeEnum?) = state(unit).total(unit, BuffKind.CRIT_DMG_UP, card = card)

        assertEquals(0.3, crit(CardTypeEnum.Buster))
        assertEquals(0.0, crit(CardTypeEnum.Arts))
        assertEquals(0.0, crit(null))
        assertEquals(0.2, power(forCards, foe(null), setOf("cardBuster", "faceCard")))
        assertEquals(0.0, power(forCards, foe(null), setOf("cardBuster", "cardNP")))
    }

    /** The first 338 inputs of the model are without limits, as in the training */
    @Test
    fun allOfThem() {
        val unit = foe(null, dragonSlayer, forCards)

        assertEquals(0.7, state(unit).totalOfAll(unit, BuffKind.POWER_UP), 1e-9)
    }
}
