package io.github.fate_grand_automata.scripts.fgagent.account

import kotlin.time.Duration.Companion.minutes

/**
 * What a scan of everything has already read, so that the next one goes on where it was stopped.
 *
 * It is only kept while the app runs, and forgotten as soon as something else may have changed the account.
 */
class ScanMemory(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lists = mutableMapOf<String, Cards>()
    private val parts = mutableSetOf<AccountPart>()
    private var account: Any? = null
    private var at = 0L

    /** Before a scan of everything. Forgets what belongs to another account, or is too old. */
    @Synchronized
    fun open(account: Account) {
        if (now() - at > KEPT.inWholeMilliseconds || this.account != contents(account)) clear()
        this.account = contents(account)
    }

    @Synchronized
    fun has(part: AccountPart) = part in parts

    /** @param account as it is after this part was saved */
    @Synchronized
    fun add(part: AccountPart, account: Account) {
        parts += part
        lists.clear()
        this.account = contents(account)
        at = now()
    }

    @Synchronized
    fun list(name: String) = lists[name]

    @Synchronized
    fun add(name: String, cards: Cards) {
        lists[name] = cards
        at = now()
    }

    @Synchronized
    fun clear() {
        lists.clear()
        parts.clear()
        account = null
    }

    private fun contents(account: Account) = listOf(account.servants, account.craftEssences, account.items, account.qp)

    private companion object {
        val KEPT = 15.minutes
    }
}
