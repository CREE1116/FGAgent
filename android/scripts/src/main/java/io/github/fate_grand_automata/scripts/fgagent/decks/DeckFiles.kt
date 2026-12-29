package io.github.fate_grand_automata.scripts.fgagent.decks

import io.github.fate_grand_automata.scripts.fgagent.growth.GrowthCosts

/** What the game says about parties and battles, and about raising servants */
interface DeckFiles {
    val deckBook: DeckBook

    /** Every battle of the story, with all that its enemies can do to a party */
    val deckStories: DeckStories

    /** The same for the battles of all other quests */
    val sideQuests: SideQuests

    /** What ascensions and skills take */
    val growthCosts: GrowthCosts
}
