package io.github.fate_grand_automata.scripts.prefs

import io.github.fate_grand_automata.scripts.enums.ScriptModeEnum

/** Which party of the game goes into battle */
sealed interface PartyPick {
    /** As it is kept in the settings */
    val value: Int

    /** The party model chooses one for every battle that it knows, and puts it into one party of the game. */
    data object Ai : PartyPick {
        override val value = 0
    }

    /** Whichever the game shows. It is not changed. */
    data object Shown : PartyPick {
        override val value = -1
    }

    /** Always this one, from 1. It is not changed. */
    data class Own(val number: Int) : PartyPick {
        override val value get() = number
    }

    companion object {
        const val PARTIES = 15

        /** What can be chosen where nobody has chosen the quest yet */
        val all = listOf(Ai, Shown) + (1..PARTIES).map(::Own)

        fun of(value: Int) = all.firstOrNull { it.value == value }
    }
}

/** What the player has picked, for each kind of run on its own */
interface IPartyPreferences {
    operator fun get(mode: ScriptModeEnum): PartyPick
    operator fun set(mode: ScriptModeEnum, pick: PartyPick)
}
