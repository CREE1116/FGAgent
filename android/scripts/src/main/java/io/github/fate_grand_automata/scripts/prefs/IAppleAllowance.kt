package io.github.fate_grand_automata.scripts.prefs

import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum

/** How many of each kind the player allows. Whoever eats one counts it down. There is never any Saint Quartz in it. */
interface IAppleAllowance {
    operator fun get(kind: RefillResourceEnum): Int
    operator fun set(kind: RefillResourceEnum, count: Int)
}
