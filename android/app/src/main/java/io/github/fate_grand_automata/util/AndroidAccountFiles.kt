package io.github.fate_grand_automata.util

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.fate_grand_automata.BuildConfig
import io.github.fate_grand_automata.data.GameData
import io.github.fate_grand_automata.data.GameParts
import io.github.fate_grand_automata.prefs.core.AccountBook
import io.github.fate_grand_automata.runner.ScriptRunnerNotification
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.github.fate_grand_automata.scripts.fgagent.account.AccountPart
import io.github.fate_grand_automata.scripts.fgagent.account.AccountScan
import io.github.fate_grand_automata.scripts.fgagent.account.AccountValue
import io.github.fate_grand_automata.scripts.fgagent.account.ScanMemory
import io.github.fate_grand_automata.scripts.fgagent.account.UnclearCard
import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import io.github.fate_grand_automata.scripts.fgagent.party.SeenParty
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** The account that is chosen in the [book]. It is only for the app itself, so nobody else can read it. */
@Singleton
class AndroidAccountFiles @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val data: GameData,
    private val book: AccountBook,
) : AccountFiles {
    private val parts = GameParts(data)
    private val file get() = File(book.folder, FILE)
    private val looks get() = CardLooks(File(book.folder, "unclear"))

    override val catalog by data.made { parts.catalog }

    // Large, and only needed while the account is read
    override val craftEssenceFaces get() = parts.craftEssenceFaces
    override val materialFaces get() = parts.materialFaces

    override val values = AccountValue.allBut(BuildConfig.ACCOUNT_NOT_READ)

    @Volatile
    override var scan = AccountScan.Everything

    /** Whether the user has already chosen [scan] on the pages of the app */
    @Volatile
    var isAsked = false
        private set

    /** Whether the account is being read right now */
    @Volatile
    var isReading = false

    /** Whether anything runs that needs the account to stay the same */
    @Volatile
    var isRunning = false

    /** Grows with every part that is read, and when it is about another account */
    @Volatile
    var changes = 0
        private set

    private var remembered: Pair<File, ScanMemory>? = null

    /** Each account has its own. */
    override val memory
        @Synchronized get() = remembered?.takeIf { it.first == book.folder }?.second
            ?: ScanMemory().also { remembered = book.folder to it }

    val exists get() = file.isFile

    fun ask(scan: AccountScan) {
        this.scan = scan
        isAsked = true
    }

    @Synchronized
    override fun account(): Account = parse(file) ?: Account()

    private fun parse(file: File) = try {
        file.takeIf { it.isFile }?.let { Account.parse(it.readText()) }
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "The account is from another version of the app")
        null
    }

    @Synchronized
    override fun save(account: Account) {
        isAsked = false
        keep(account)
    }

    /**
     * What the user says about a card that was not certain.
     *
     * @param change gets the account and that card
     * @return `false` if it isn't there any more, because somebody has already answered
     */
    @Synchronized
    fun answer(part: AccountPart, guess: Int, change: (Account, UnclearCard) -> Account): Boolean {
        val account = account()
        val card = account.unclear.firstOrNull { it.part == part && it.guess == guess } ?: return false
        keep(change(account, card))

        return true
    }

    /**
     * What the user says about something that was read.
     *
     * @return `false` if something needs the account as it is right now
     */
    @Synchronized
    fun correct(change: (Account) -> Account): Boolean {
        if (isRunning || isReading) return false
        keep(change(account()))

        return true
    }

    private fun keep(account: Account) {
        val new = looks.save(account)
        write(if (new.isStrongerThan(account())) new.copy(isPartyOutdated = true) else new)
        looks.tidy(new)
        if (new.unclear.isEmpty()) {
            NotificationManagerCompat.from(context).cancel(ScriptRunnerNotification.UNCLEAR_CARDS)
        }
        changes++
    }

    /** It says nothing about what the account has, so that a recommended party stays right. */
    @Synchronized
    override fun setPartyLimit(limit: Int) {
        val account = account()
        if (account.partyLimit != limit) write(account.copy(partyLimit = limit))
    }

    @Synchronized
    override fun setStoryParty(number: Int, members: List<PartyMember>) {
        val account = account()
        // Without a file, there is no account that they could be from
        val new = account.withStoryParty(number, members)
        if (exists && new != account) write(new)
    }

    @Synchronized
    override fun setOwnParty(number: Int, party: SeenParty) {
        val account = account()
        if (exists && account.ownParties[number] != party) {
            write(account.copy(ownParties = account.ownParties + (number to party)))
        }
    }

    @Synchronized
    override fun setMysticCodes(keys: List<String>) {
        val account = account()
        if (exists && account.mysticCodes != keys) write(account.copy(mysticCodes = keys))
    }

    @Synchronized
    override fun setChapterDone(chapter: String, number: String) {
        val account = account()
        // Without a file, there is no account that it could be of
        if (exists && account.doneChapters[chapter] != number) {
            write(account.copy(doneChapters = account.doneChapters + (chapter to number)))
        }
    }

    private fun write(account: Account, file: File = this.file) {
        // Nobody may see half of it, also not if the app ends right now
        val part = File(file.parentFile, "account.part")
        part.writeText(account.toJson())
        if (!part.renameTo(file)) throw IOException("Can't save the account")
    }

    // -- several accounts -------------------------------------------------------------------------

    /** @param readAt when it was read last, in seconds. `null` if never */
    data class Entry(val id: Int, val name: String, val servants: Int, val readAt: Long?)

    val chosen get() = book.chosen
    val hasOthers get() = book.accounts.size > 1

    /** Large accounts take a while to read, and the pages ask often */
    private val counts = mutableMapOf<Int, Pair<List<Long>, Entry>>()

    @get:Synchronized
    val entries
        get() = book.accounts.map { (id, name) ->
            val file = File(book.folder(id), FILE)
            val state = listOf(file.lastModified(), file.length())
            val (_, entry) = counts[id]?.takeIf { it.first == state } ?: run {
                val account = parse(file) ?: Account()
                state to Entry(id, name, account.servants.size, account.readAt.values.maxOrNull())
            }.also { counts[id] = it }

            entry.copy(name = name)
        }

    /** @return `false` if something needs the account of before right now */
    fun choose(id: Int) = switch { book.choose(id) }

    fun add(name: String) = switch { book.add(name) }

    fun delete(id: Int) = switch { book.delete(id) }

    @Synchronized
    fun rename(id: Int, name: String) = book.rename(id, name)

    /** So that finished chapters are looked at again */
    fun forgetProgress(id: Int) = switch {
        val file = File(book.folder(id), FILE)
        parse(file)?.let { write(it.copy(doneChapters = emptyMap()), file) }
    }

    @Synchronized
    private fun switch(change: () -> Unit): Boolean {
        if (isRunning || isReading) return false
        val before = chosen.id
        change()
        if (chosen.id != before) {
            isAsked = false
            NotificationManagerCompat.from(context).cancel(ScriptRunnerNotification.UNCLEAR_CARDS)
            changes++
        }

        return true
    }

    /** @param name as in the [catalog]. @return `null` if there is no such picture */
    fun portrait(name: String) = picture("account/pictures/$name.webp")

    fun item(key: String) = picture("Kr/items/$key.png")

    /** @param name as in [UnclearCard.picture] */
    fun look(name: String) = looks.read(name)

    private fun picture(path: String) = try {
        data.read(path)
    } catch (e: IOException) {
        Timber.d(e, "No picture $path")
        null
    }

    private companion object {
        const val FILE = "account.json"
    }
}
