package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import io.github.fate_grand_automata.scripts.fgagent.account.QuestRow
import io.github.fate_grand_automata.scripts.fgagent.account.SideQuestReader
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckFiles
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckStoryBattle
import io.github.fate_grand_automata.scripts.fgagent.decks.SideQuest
import io.github.fate_grand_automata.scripts.fgagent.party.StoryParties
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject

/**
 * Tells [StoryParties] which quest outside the main story was opened, so that the party model can choose the friend and the party
 * for its enemies. Each of these is for after the tap on the quest, and before the support list.
 */
@ScriptScope
class QuestNotes @Inject constructor(
    private val files: AiFiles,
    private val decks: DeckFiles,
    private val parties: StoryParties,
) {
    private val reader by lazy { SideQuestReader(files.questLetters, decks.sideQuests.quests) }

    /** @param row where it was tapped */
    fun free(row: QuestRow?) = note { row?.let { reader.read(it, setOf(SideQuest.Kind.Free)) } }

    /** An interlude or a Rank Up Quest */
    fun ofServant(row: QuestRow?) =
        note { row?.let { reader.read(it, setOf(SideQuest.Kind.Interlude, SideQuest.Kind.RankUp)) } }

    fun daily(quest: DailyQuest, row: QuestRow?) = note { reader.read(quest, row) }

    /** One that is chosen by what is known about it, so it doesn't have to be read */
    fun free(quest: FarmQuest.Free) =
        note { decks.sideQuests.quests.flatMap { it.battles }.filter { it.key.startsWith("${quest.quest.id}/") } }

    /** The game starts the last one again, with the same party. */
    fun again() = parties.noteAgain()

    private fun note(read: () -> List<DeckStoryBattle>?) {
        if (parties.isOn) parties.note(read().orEmpty())
    }
}
