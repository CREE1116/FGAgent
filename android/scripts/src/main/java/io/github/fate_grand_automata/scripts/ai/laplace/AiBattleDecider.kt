package io.github.fate_grand_automata.scripts.ai.laplace

import io.github.fate_grand_automata.scripts.ai.AiAction
import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.ai.ServantTables

/**
 * The model as a function from a battle to its next action, for those who bring their own loop. [AiDecisionLoop] is one
 * that is ready to use.
 *
 * Remembers nothing: the same battle always gets the same answer. So a skill that was used has to be on cooldown in the
 * next state, even if the screen can't be read, or it is picked again.
 */
class AiBattleDecider(tables: ServantTables, private val policy: PolicyInference) {
    private val inputs338 = ObsBuilder338(tables)
    private val inputs1611 = ObsBuilder1611(tables)

    /**
     * @param state including the buffs from skills, see [SimpleBuffTracker.addTo], and the cards that were already
     * picked this turn. The battle must not be over.
     * @return number of a legal action, 0 to 55. [ActionMask56.decode] tells what it is.
     */
    fun next(state: AiBattleState): Int = choose(state).action

    /** @param excluded actions that are not to be picked, even if they look legal */
    internal fun choose(state: AiBattleState, excluded: BooleanArray? = null): PolicyResult {
        val legal = ActionMask56.build(state)
        val mask = if (excluded == null) legal else BooleanArray(legal.size) { legal[it] && !excluded[it] }
        val obs = if (policy.obsSize == ObsBuilder1611.SIZE) inputs1611.build(state) else inputs338.build(state)

        return policy.selectAction(obs, mask)
    }

    /**
     * Who changes places with whom, once the model wants an Order Change.
     *
     * The model hardly ever takes the last one of the reserve, no matter who that is: in its training, the useful ones were
     * in front of it. So it is asked for every order of the reserve, and the answers count together.
     *
     * @param first what the model said to the real order
     */
    internal fun orderChange(state: AiBattleState, first: PolicyResult): PolicyResult {
        if (state.reserve.size < 2) return first

        val onlyChanges =
            BooleanArray(ActionMask56.SIZE) { it !in ActionMask56.ORDER_CHANGES until ActionMask56.TARGETS }
        val votes = DoubleArray(ActionMask56.SIZE)
        var latency = first.latencyMs
        for (order in orders(state.reserve.indices.toList())) {
            val answer = choose(state.copy(reserve = order.map { state.reserve[it] }), onlyChanges)
            val change = ActionMask56.decode(answer.action) as AiAction.OrderChange
            votes[change.copy(backIdx = order[change.backIdx]).index] += answer.confidence.toDouble()
            latency += answer.latencyMs
        }

        return PolicyResult(votes.indices.maxBy { votes[it] }, first.confidence, latency)
    }

    private fun orders(of: List<Int>): List<List<Int>> = if (of.size < 2) {
        listOf(of)
    } else {
        of.flatMap { first -> orders(of - first).map { listOf(first) + it } }
    }
}
