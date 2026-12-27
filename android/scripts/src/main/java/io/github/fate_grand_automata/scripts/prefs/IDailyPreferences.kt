package io.github.fate_grand_automata.scripts.prefs

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest

/** What to do in the daily quests */
interface IDailyPreferences {
    /** How often to clear each kind */
    operator fun get(kind: DailyQuest.Kind): Int
    operator fun set(kind: DailyQuest.Kind, times: Int)

    /** The hardest one to try, one of [DailyQuest.LEVELS] */
    var level: Int

    /** Whether to go on with quests for the weekly missions */
    var fillsWeekly: Boolean
}
