package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.MatchTemplate
import io.github.lib_automata.Pixels

/**
 * Tells which Mystic Code a picture shows. This is a port of `harness/mystic_codes.py` in FGAgent, which draws the samples.
 *
 * @param pictures by the key, a "+" and the gender of the Master. Black pixels don't count
 */
class MysticCodeBook(pictures: Map<String, Pixels>) {
    private val samples = pictures.map { (name, picture) ->
        val gray = GrayImage.of(picture)

        name.substringBefore('+') to MatchTemplate(gray) { x, y -> gray[x, y] > 0 }
    }

    /**
     * @param area where the icon is as large as on the party screen at 720p
     * @return the key. One that the model doesn't know starts with [OTHER]. `null` if it isn't certain
     */
    internal fun which(area: GrayImage): String? {
        val ranked = samples.groupBy({ it.first }) { it.second.findIn(area)?.score ?: 0.0 }
            .map { (key, scores) -> key to scores.max() }
            .sortedByDescending { it.second }
        if (ranked.size < 2) return null
        val (best, next) = ranked

        return best.first.takeIf { best.second >= MIN_SCORE && best.second - next.second >= MIN_LEAD }
    }

    companion object {
        const val OTHER = "atlas_"

        /** Which one to wear, the best first. See section 47 of `docs/GOAL_AND_REQUIREMENTS.md`. All of them are known to the model. */
        val PRIORITY = listOf(
            "decisive_battle",
            "normal_chaldea",
            "combat_uniform",
            "arctic",
            "chaldea",
            "atlas_academy",
            "mages_association",
        )

        val NAMES = mapOf(
            "decisive_battle" to "결전용 칼데아 제복",
            "normal_chaldea" to "노멀 칼데아 제복",
            "combat_uniform" to "칼데아 전투복",
            "arctic" to "극지용 칼데아 제복",
            "chaldea" to "칼데아",
            "atlas_academy" to "아틀라스원 제복",
            "mages_association" to "마술협회 제복",
        )

        fun isKnown(key: String) = key in PRIORITY

        /** @return `null` if none of them is known */
        fun best(keys: Collection<String>) = PRIORITY.firstOrNull { it in keys }

        /** Pixels of an icon */
        internal const val SIZE = 56

        // The right one scores 0.97, or 0.80 with our button over a part of it. The two most alike have 0.77
        private const val MIN_SCORE = 0.80
        private const val MIN_LEAD = 0.12
    }
}
