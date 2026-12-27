package io.github.fate_grand_automata.util

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.fate_grand_automata.data.GameData
import io.github.fate_grand_automata.data.GameParts
import io.github.fate_grand_automata.runner.ScriptRunnerNotification
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.github.fate_grand_automata.scripts.fgagent.account.AccountPart
import io.github.fate_grand_automata.scripts.fgagent.account.AccountScan
import io.github.fate_grand_automata.scripts.fgagent.account.UnclearCard
import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** The account is only for the app itself, so nobody else can read it. */
@Singleton
class AndroidAccountFiles @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val data: GameData,
) : AccountFiles {
    private val parts = GameParts(data)
    private val file get() = File(context.filesDir, "account.json")

    private val looks by lazy { CardLooks(File(context.filesDir, "unclear")) }

    override val catalog by data.made { parts.catalog }

    // Large, and only needed while the account is read
    override val craftEssenceFaces get() = parts.craftEssenceFaces
    override val materialFaces get() = parts.materialFaces

    @Volatile
    override var scan = AccountScan.Everything

    /** Whether the user has already chosen [scan] on the pages of the app */
    @Volatile
    var isAsked = false
        private set

    /** Whether the account is being read right now */
    @Volatile
    var isReading = false

    /** Grows with every part that is read, and when the account is deleted */
    @Volatile
    var changes = 0
        private set

    val exists get() = file.isFile

    fun ask(scan: AccountScan) {
        this.scan = scan
        isAsked = true
    }

    @Synchronized
    override fun account(): Account = try {
        file.takeIf { it.isFile }?.let { Account.parse(it.readText()) }
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "The account is from another version of the app")
        null
    } ?: Account()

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
    override fun setStoryParty(members: List<PartyMember>) {
        val account = account()
        // Without a file, there is no account that they could be from
        val new = account.copy(storyParty = members, isPartyOutdated = false)
        if (exists && new != account) write(new)
    }

    @Synchronized
    override fun setChapterDone(chapter: String, number: String) {
        val account = account()
        // Without a file, there is no account that it could be of
        if (exists && account.doneChapters[chapter] != number) {
            write(account.copy(doneChapters = account.doneChapters + (chapter to number)))
        }
    }

    private fun write(account: Account) {
        // Nobody may see half of it, also not if the app ends right now
        val part = File(context.filesDir, "account.part")
        part.writeText(account.toJson())
        if (!part.renameTo(file)) throw IOException("Can't save the account")
    }

    @Synchronized
    fun delete() {
        file.delete()
        looks.tidy(Account())
        NotificationManagerCompat.from(context).cancel(ScriptRunnerNotification.UNCLEAR_CARDS)
        changes++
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
}
