package io.github.fate_grand_automata.scripts.enums

enum class ScriptModeEnum {
    Battle,

    /** Our own: the model plays the battle that is on the screen */
    AiBattle,

    /** Our own: the model plays the main story from here on */
    AiStory,

    /** Our own: clears the free quests of the story that were not cleared yet */
    AiFreeQuests,

    /** Our own: raises the servants whom the model chooses, farms for them, and then does the same as [AiFreeQuests] */
    AiRaise,

    /** Our own: clears the interludes and Rank Up Quests that are open */
    AiInterludes,

    /** Our own: clears daily quests of the Chaldea Gate */
    AiDaily,

    /** Our own: reads what the player has from the lists of the game */
    AiAccount,

    /** Our own: puts the recommended party into a party of the game */
    AiParty,
    FP,
    Lottery,
    PresentBox,
    SupportImageMaker,
    CraftEssence,
    ServantLevel,
    Skill,
}
