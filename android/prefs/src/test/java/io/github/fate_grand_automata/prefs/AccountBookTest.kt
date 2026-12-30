package io.github.fate_grand_automata.prefs

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.github.fate_grand_automata.prefs.core.AccountBook
import io.github.fate_grand_automata.scripts.enums.ScriptModeEnum
import io.github.fate_grand_automata.scripts.prefs.PartyPick
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

class AccountBookTest {
    private val files = Files.createTempDirectory("accounts").toFile()
    private val old = mapOf(
        "story_raises" to true,
        "free_quest_apples_gold" to 3,
        "recommended_party" to 9,
        "skill_delay" to 500,
    )

    private fun book(settings: Map<String, *> = old) = AccountBook(files) { settings }
    private fun file(path: String) = File(files, path)
    private fun put(path: String, text: String) = file(path).apply { parentFile!!.mkdirs() }.writeText(text)

    @AfterTest
    fun cleanUp() {
        files.deleteRecursively()
    }

    private fun putOldFiles() {
        put("account.json", """{"servants":[]}""")
        put("last_party.json", "party")
        put("unclear/servants-1-2.bmp", "picture")
    }

    @Test
    fun `the account of before becomes the first one`() {
        putOldFiles()
        val book = book()

        assertThat(book.problem).isNull()
        assertThat(book.accounts.map { it.name }).containsExactly("계정 1")
        assertThat(book.folder).isEqualTo(file("accounts/1"))
        for (name in listOf("account.json", "last_party.json", "unclear/servants-1-2.bmp")) {
            assertThat(File(book.folder, name).readText()).isEqualTo(file(name).readText())
        }
        assertThat(book.bool("story_raises").get()).isTrue()
        assertThat(book.int("free_quest_apples_gold").get()).isEqualTo(3)
        assertThat(book.int("recommended_party", 15).get()).isEqualTo(9)
        assertThat(book.bool("story_quartz_summons").get()).isFalse()
        assertThat("skill_delay" in file("accounts/1/settings.json").readText()).isFalse()
    }

    @Test
    fun `it happens only once`() {
        putOldFiles()
        book()
        put("accounts/1/account.json", "newer")
        book(emptyMap<String, Any>())

        assertThat(file("accounts/1/account.json").readText()).isEqualTo("newer")
        assertThat(book().bool("story_raises").get()).isTrue()
    }

    @Test
    fun `if the app ends in between, it starts over`() {
        putOldFiles()
        put("accounts/1/account.json", "half of i")
        put("accounts/1/unclear/other.bmp", "")
        book()

        assertThat(file("accounts/1/account.json").readText()).isEqualTo(file("account.json").readText())
        assertThat(file("accounts/1/unclear/other.bmp").exists()).isFalse()
    }

    @Test
    fun `without room for it, the account stays where it was`() {
        putOldFiles()
        put("accounts", "a file in the way")
        val book = book()

        assertThat(book.problem).isNotNull()
        assertThat(book.bool("story_raises").get()).isTrue()
        assertFailsWith<IOException> { book.add("two") }
        assertThat(file("account.json").readText()).isEqualTo("""{"servants":[]}""")
    }

    @Test
    fun `every account has its own files and settings`() {
        putOldFiles()
        val book = book()
        val raises = book.bool("story_raises")
        val apples = book.int("free_quest_apples_gold")
        val two = book.add("  부\n계정 ")

        assertThat(book.chosen).isEqualTo(two)
        assertThat(two.name).isEqualTo("부 계정")
        assertThat(raises.get()).isFalse()
        assertThat(apples.get()).isEqualTo(0)
        assertThat(book.int("recommended_party", 15).get()).isEqualTo(15)
        assertThat(File(book.folder, "account.json").exists()).isFalse()

        apples.set(7)
        book.choose(1)
        assertThat(raises.get()).isTrue()
        assertThat(apples.get()).isEqualTo(3)
        // Also after the app was closed
        val later = book()
        assertThat(later.chosen.id).isEqualTo(1)
        later.choose(2)
        assertThat(later.int("free_quest_apples_gold").get()).isEqualTo(7)
    }

    @Test
    fun `every kind of run has its own party, in every account`() {
        val book = book()
        val parties = AccountBook.PARTY_MODES.associateWith { book.int(AccountBook.partyKey(it), -100) }
        parties.getValue(ScriptModeEnum.AiStory).set(PartyPick.Ai.value)
        parties.getValue(ScriptModeEnum.AiDaily).set(PartyPick.Own(3).value)

        val picks = { AccountBook.PARTY_MODES.map { PartyPick.of(parties.getValue(it).get()) } }
        assertThat(picks()).containsExactly(PartyPick.Ai, null, null, PartyPick.Own(3), null, null)
        val two = book.add("two")
        assertThat(picks()).containsExactly(null, null, null, null, null, null)
        assertThat(two.id).isEqualTo(book.chosen.id)
    }

    @Test
    fun `every party that can be picked is found again`() {
        for (pick in PartyPick.all) assertThat(PartyPick.of(pick.value)).isEqualTo(pick)
        assertThat(PartyPick.of(16)).isNull()
    }

    @Test
    fun `names are only in the list`() {
        val book = book()
        book.add("")
        book.rename(1, "본계정")
        assertThat(book.accounts.map { it.name }).containsExactly("본계정", "계정 2")
        assertThat(book.folder(1)).isEqualTo(file("accounts/1"))
        book.rename(1, " ")
        assertThat(book.accounts.map { it.name }).containsExactly("계정 1", "계정 2")
        assertThat(book.add("x".repeat(50)).name.length).isEqualTo(AccountBook.MAX_NAME)
    }

    @Test
    fun `names that are left empty are numbers`() {
        val book = book()

        assertThat(book.add("").name).isEqualTo("계정 2")
        assertThat(book.add(" ").name).isEqualTo("계정 3")
    }

    @Test
    fun `a deleted account takes only its own files along`() {
        putOldFiles()
        val book = book()
        val two = book.add("")
        put("accounts/2/account.json", "two")

        book.delete(1)
        assertThat(book.accounts).containsExactly(two)
        assertThat(file("accounts/1").exists()).isFalse()
        assertThat(file("accounts/2/account.json").readText()).isEqualTo("two")

        // The last one leaves an empty one, and the account of before does not come back
        book.delete(2)
        assertThat(book.accounts.size).isEqualTo(1)
        assertThat(File(book.folder, "account.json").exists()).isFalse()
        assertThat(File(book().folder, "account.json").exists()).isFalse()
        assertThat(book.bool("story_raises").get()).isFalse()
    }

    @Test
    fun `a broken list does not cost an account`() {
        putOldFiles()
        book().add("two")
        put("accounts/2/account.json", "two")
        put("accounts/1/account.json", "newer")
        put("accounts.json", "{")
        val book = book()

        assertThat(book.accounts.map { it.id }).containsExactly(1, 2)
        assertThat(file("accounts/1/account.json").readText()).isEqualTo("newer")
        assertThat(file("accounts/2/account.json").readText()).isEqualTo("two")
    }

    @Test
    fun `with broken settings nothing may be spent`() {
        val book = book()
        book.bool("story_quartz_summons").set(true)
        assertThat(book().bool("story_quartz_summons").get()).isTrue()
        put("accounts/1/settings.json", "{\"story_quartz_summons\":tr")

        assertThat(book().bool("story_quartz_summons").get()).isFalse()
    }
}
