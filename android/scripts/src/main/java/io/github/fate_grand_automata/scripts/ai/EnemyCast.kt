package io.github.fate_grand_automata.scripts.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a skill or the Noble Phantasm of an enemy can leave on somebody. The files of the story have it.
 *
 * @param buff with the turns that it lasts when it is new
 */
@Serializable
data class EnemyCast(val to: To, val buff: Buff) {
    @Serializable
    enum class To {
        @SerialName("self")
        SELF,

        /** Any of the enemies */
        @SerialName("allies")
        ALLIES,

        /** Any of our servants */
        @SerialName("foes")
        FOES,
    }
}

/**
 * What nobody foresaw. The screen says what kind it is, and those who could have done it say how strong. If they don't agree, the
 * value stays 0, which means that it is not known.
 *
 * @param casts what can have been done to the one who carries it
 * @return `null` if the model has no use for it
 */
internal fun ShownBuff.explainedBy(casts: List<Buff>): Buff? {
    val possible = casts
        .filter { it.kind in kinds && (isIcon || if (turns < 0) it.turns < 0 else it.turns < 0 || it.turns >= turns) }
        .map { it.copy(turns = turns, times = times) }
        .distinct()
    val kind = possible.map { it.kind }.distinct().singleOrNull() ?: kinds.first()

    return (possible.singleOrNull() ?: Buff(kind, turns = turns, times = times)).takeIf { it.kind != BuffKind.OTHER }
}
