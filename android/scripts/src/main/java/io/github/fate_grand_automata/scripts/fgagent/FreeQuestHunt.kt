package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.fgagent.account.AccountScanner
import io.github.fate_grand_automata.scripts.fgagent.account.FreeQuestReader
import io.github.fate_grand_automata.scripts.fgagent.account.FreeQuestWalk
import io.github.fate_grand_automata.scripts.fgagent.account.LiveMenuScreen
import io.github.fate_grand_automata.scripts.fgagent.account.pixels
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject

/** What [AiFreeQuests] does in the menus of the game */
@ScriptScope
class FreeQuestHunt @Inject constructor(
    api: IFgoAutomataApi,
    private val screen: LiveMenuScreen,
    private val scanner: AccountScanner,
    private val help: QuestHelp,
    private val notes: QuestNotes,
) : IFgoAutomataApi by api,
    QuestHunt {
    private val quests by lazy {
        val reader = FreeQuestReader(images.loadPictures("free_quests").pixels())
        FreeQuestWalk(screen, scanner.readers.menus, reader, help::log, help::isQuestOpen)
    }

    override fun open() = quests.open().also { if (it) notes.free(quests.row) }
    override fun leaveOut() = quests.leaveOut()
}
