package io.github.fate_grand_automata.scripts.ai

/**
 * What a skill changes on the battle screen at once.
 *
 * @param np what each ally in front gets, in percent
 */
data class ScreenChange(val np: List<Double>, val stars: Int)
