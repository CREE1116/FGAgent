package io.github.fate_grand_automata.util

import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.UnclearCard
import io.github.fate_grand_automata.scripts.fgagent.account.toBmp
import java.io.File

/**
 * What the game showed of the cards that were not certain. The pictures are too much for the file of the account, which is read
 * often.
 */
internal class CardLooks(private val folder: File) {
    /** Saves the pictures of [account], which has their names afterwards. */
    fun save(account: Account): Account {
        val now = System.currentTimeMillis()

        return account.copy(
            unclear = account.unclear.map { card ->
                val look = card.look ?: return@map card
                // The pages keep every picture that they have seen, so a new one needs a new name
                val name = "${card.part.name.lowercase()}-${card.guess}-$now"
                folder.mkdirs()
                file(name).writeBytes(look.toBmp())

                card.copy(picture = name, look = null)
            },
        )
    }

    /** Deletes the pictures that [account] has no use for any more. */
    fun tidy(account: Account) {
        val used = account.unclear.map { file(it.picture) }.toSet()
        folder.listFiles()?.filter { it !in used }?.forEach { it.delete() }
    }

    /** @param name as in [UnclearCard.picture] */
    fun read(name: String) = file(name).takeIf { it.isFile }?.readBytes()

    private fun file(name: String) = File(folder, "$name.bmp")
}
