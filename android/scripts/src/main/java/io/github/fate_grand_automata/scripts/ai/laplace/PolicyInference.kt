package io.github.fate_grand_automata.scripts.ai.laplace

import io.github.fate_grand_automata.scripts.ai.AiAction
import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.contract.BattleAnswer

/** Something that picks the next action, normally the trained model. */
interface PolicyInference : AutoCloseable {
    /** Expected observation vector length (338 for v9 MLP, 1611 for token_v1 Attention). */
    val obsSize: Int get() = ObsBuilder338.SIZE

    /**
     * @param obs338 from [ObsBuilder338] (or 1611 floats from [ObsBuilder1611] when [obsSize] == 1611)
     * @param mask56 from [ActionMask56]. Only an action that is `true` here is ever picked.
     */
    fun selectAction(obs338: FloatArray, mask56: BooleanArray): PolicyResult

    /** Direct v2 contract hook (e.g. ChaldeasNet v2 GDN). Returns null to fall back to legacy 56-action loop. */
    fun act(state: AiBattleState, legal: List<AiAction>): BattleAnswer? = null

    override fun close() {}
}

data class PolicyResult(
    /** 0 to 55, see [ActionMask56.decode] */
    val action: Int,
    /** How likely the model finds this action among the legal ones, 0 to 1 */
    val confidence: Float,
    val latencyMs: Double,
)
