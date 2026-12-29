package io.github.fate_grand_automata.scripts.ai

/** What append skills do in a battle, as in `simulator/models.py`. Level 0 = not unlocked. */
object AppendSkills {
    /** NP at the start of a battle from the second one, in percent */
    fun startNp(level: Int) = when (level) {
        0 -> 0.0
        10 -> 20.0
        else -> 9.0 + level
    }

    /** How many skills per battle are ready a turn earlier thanks to the fifth one. Each skill only once. */
    fun reloads(level: Int) = when (level) {
        0 -> 0
        in 1..5 -> 1
        in 6..9 -> 2
        else -> 3
    }
}
