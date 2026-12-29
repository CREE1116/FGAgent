package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.ScriptLog
import io.github.fate_grand_automata.scripts.ScriptNotify
import io.github.fate_grand_automata.scripts.fgagent.AiFiles
import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.PartyFinder
import io.github.fate_grand_automata.scripts.fgagent.RunButton
import io.github.lib_automata.dagger.ScriptScope
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Reads parts of the account from the game and saves each as soon as it is complete. */
@ScriptScope
class AccountScanner @Inject constructor(
    api: IFgoAutomataApi,
    private val screen: LiveMenuScreen,
    private val files: AccountFiles,
    private val aiFiles: AiFiles,
    private val button: RunButton,
    private val finder: PartyFinder,
) : IFgoAutomataApi by api {
    val readers by lazy { accountReaders(files, aiFiles, images) }
    val equipment by lazy { EquipmentWalk(screen, readers.menus, finder.mysticCodes, finder::equipmentButton) }

    /**
     * Shows next to our button how far everything that [run] reads is.
     *
     * @param lists how many it reads
     */
    fun <T> showing(lists: Int, run: () -> T): T {
        button.scan = ScanReport(lists, ::say)
        try {
            return run()
        } finally {
            button.scan = null
        }
    }

    fun read(part: AccountPart, read: AccountWalk.() -> Account) {
        val report = button.scan ?: return showing(lists = 0) { read(part, read) }
        val before = files.account()
        val account = AccountWalk(screen, readers, before, report).read()
        val now = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())

        files.save(account.copy(readAt = account.readAt + (part to now)))
        ask(before, account)
    }

    /** About cards that were not certain, unless the user has already heard of them */
    private fun ask(before: Account, now: Account) {
        val known = before.unclear.map { it.part to it.guess }.toSet()
        val new = now.unclear.filter { (it.part to it.guess) !in known }
        for (card in new) {
            val cards = if (card.part == AccountPart.Servants) files.catalog.servants else files.catalog.craftEssences
            say(
                "확실하지 않은 카드: ${cards[card.guess] ?: "모름"}${if (card.isKnown) "" else "?"}, ${card.level}/${card.maxLevel}",
            )
        }
        if (new.isNotEmpty()) messages.notify(ScriptNotify.UnclearCards(now.unclear.size))
    }

    /** Servants that are new or were raised, or all of them if they were never read */
    fun readChanges() {
        // Their details, because what was read of them is kept if it stops
        if (!files.account().isComplete) return readDetails()
        if (button.scan == null) return showing(AccountWalk.SERVANT_LISTS) { readChanges() }

        read(AccountPart.Servants, AccountWalk::changes)
    }

    /** Everything about the servants from their details, one by one. See [AccountWalk.details] */
    fun readDetails() {
        if (button.scan == null) return showing(lists = 2) { readDetails() }

        read(AccountPart.Servants) { details(files::save) }
    }

    /** Which Mystic Codes the account has. Those that the model doesn't know are only in the log. */
    fun readMysticCodes() = read(AccountPart.MysticCodes) {
        val (known, others) = equipment.owned().partition(MysticCodeBook::isKnown)
        say(
            "마스터 예장: ${known.joinToString().ifEmpty { "없음" }}" +
                if (others.isEmpty()) "" else ", 모델이 모르는 것 ${others.size}개",
        )

        files.account().copy(mysticCodes = known)
    }

    private fun say(text: String) = messages.log(ScriptLog.FgAgent("${AiAccount.MARK} $text"))
}
