package io.github.fate_grand_automata.util

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountPart
import io.github.fate_grand_automata.scripts.fgagent.account.UnclearCard
import io.github.fate_grand_automata.scripts.fgagent.account.without
import io.github.lib_automata.Pixels
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test

/** The pictures of the cards that the user is asked about */
class CardLooksTest {
    private val folder = Files.createTempDirectory("looks").toFile()
    private val looks = CardLooks(File(folder, "unclear"))
    private val picture = Pixels(2, 2, ByteArray(12) { it.toByte() })

    private fun card(guess: Int, look: Pixels? = picture) = UnclearCard(AccountPart.Servants, guess, look = look)

    @AfterTest
    fun cleanUp() {
        folder.deleteRecursively()
    }

    @Test
    fun aPictureLastsAsLongAsItsQuestion() {
        val account = looks.save(Account(unclear = listOf(card(2), card(3), card(4, look = null))))
        val (first, second, third) = account.unclear

        assertThat(account.unclear.mapNotNull { it.look }).isEmpty()
        assertThat(looks.read(first.picture)).isNotNull()
        assertThat(second.picture).isNotEqualTo(first.picture)
        assertThat(third.picture).isEqualTo("")
        // Only the names are in the file of the account
        assertThat(looks.save(Account.parse(account.toJson()))).isEqualTo(account)

        looks.tidy(account.without(first))
        assertThat(looks.read(first.picture)).isNull()
        assertThat(looks.read(second.picture)).isNotNull()
    }

    @Test
    fun nothingToKeep() {
        looks.tidy(Account())
        assertThat(looks.read("servants-2-1")).isNull()
    }
}
