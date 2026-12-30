package io.github.fate_grand_automata.scripts.fgagent.party

import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles

/**
 * Puts on the best Mystic Code of the account, on the party screen that is open. Whatever is seen on the way is noted in the account.
 *
 * @param wear puts on this one if it is there. It returns all that were seen until then
 */
internal class MysticCodeChoice(
    private val accounts: AccountFiles,
    private val wear: (key: String) -> List<String>,
    private val log: (String) -> Unit,
) {
    /** @param worn what the party has now, `null` if that isn't certain */
    fun wearBest(worn: String?) {
        val known = accounts.account().mysticCodes
        if (worn == MysticCodeBook.PRIORITY.first()) return note(known, known + worn)
        // Nobody has read them yet, so the first look is for the best one that there could be
        val owned = known.ifEmpty { lookFor(MysticCodeBook.PRIORITY.first(), known) }.let {
            if (worn ==
                null
            ) {
                it
            } else {
                it + worn
            }
        }
        val best = MysticCodeBook.best(owned) ?: return
        note(known, owned)
        if (best == worn) return
        if (known.isEmpty() && best == MysticCodeBook.PRIORITY.first()) return log("Mystic Code: $best")

        log("Changing the Mystic Code from ${worn ?: "one that is not certain"} to $best")
        val seen = lookFor(best, known)
        if (best in seen) return
        // All of them were seen then
        log("The account does not have $best: ${seen.joinToString()}")
        MysticCodeBook.best(seen)?.takeIf { it != worn }?.let(wear)
    }

    private fun lookFor(key: String, known: List<String>): List<String> {
        val seen = wear(key).filter(MysticCodeBook::isKnown)
        note(known, if (key in seen) known + seen else seen)

        return seen
    }

    private fun note(before: List<String>, now: List<String>) {
        if (now.toSet() != before.toSet()) accounts.setMysticCodes(now.distinct())
    }
}
