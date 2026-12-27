package io.github.fate_grand_automata.scripts.fgagent.decks

/**
 * The servants with five stars who are borrowed for what they do for somebody else: they fill the gauge of the one who fights, and
 * make the cards of that one stronger, or do nothing but help. These are the likes of Koyanskaya of Light, Oberon, Scathach-Skadi
 * and Castoria. New ones come with the game data.
 */
class Supporters(book: DeckBook) {
    /**
     * @param charge of the gauge of one other servant, in percent
     * @param boosts what else they get by all skills together, e.g. "BUSTER_UP" to 0.5
     */
    private class Help(val charge: Double, val boosts: Map<String, Double>) {
        fun isFor(card: String) = (boosts["${card}_UP"] ?: 0.0) >= MIN_BOOST

        /** How much more damage that is, about */
        fun worth(card: String) = charge / 100 + listOf("${card}_UP", "ATK_UP", "NP_DMG_UP").sumOf { boosts[it] ?: 0.0 }
    }

    private val helps = buildMap {
        for (number in book.servants(rarity = 5)) {
            val servant = book.servant(number, DeckGrowth(level = 90, skills = List(3) { 10 })) ?: continue
            val help = servant.help()
            val isForCards = CARDS.any(help::isFor)
            if (help.charge >= MIN_CHARGE && (isForCards || !servant.np.deals)) put(number, help)
        }
    }

    val numbers: Set<Int> get() = helps.keys

    /** Those who make this kind of card stronger, the best first. Then those who help everybody the same */
    fun of(card: String): List<Int> {
        val (own, others) = helps.keys.partition { helps.getValue(it).isFor(card) }
        val all = others.filter { number -> CARDS.none { helps.getValue(number).isFor(it) } }

        return (own to all).toList().flatMap { some -> some.sortedByDescending { helps.getValue(it).worth(card) } }
    }

    fun isFor(card: String, servant: Int) = helps[servant]?.isFor(card) == true

    private fun DeckServant.help(): Help {
        val effects = skills.flatMap { it.effects }
            .filter { it.target in OTHERS && !it.other && it.needs.isEmpty() }
            .groupBy { it.type }
            .mapValues { (_, some) -> some.sumOf { it.value * minOf(it.chance, 1.0) * it.share } }

        return Help(effects["NP_CHARGE"] ?: 0.0, effects)
    }

    private companion object {
        val CARDS = listOf("BUSTER", "ARTS", "QUICK")
        val OTHERS = setOf("ONE_ALLY", "OTHER_ALLIES", "NOT_ONE_ALLY", "ALL_ALLIES")
        const val MIN_CHARGE = 30.0
        const val MIN_BOOST = 0.4
    }
}
