package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.FaceBook
import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import io.github.fate_grand_automata.scripts.fgagent.party.SeenParty

/** What to read from the game */
enum class AccountScan {
    Everything,

    /** Only the servants that are new or were raised since the last time */
    Changes,
    CraftEssences,
    Items,

    /** Only the servants, but every card that was raised, for players who have raised several of the same servant */
    Copies,
    MysticCodes,
}

/** The account as it was read last, and what is needed to read it */
interface AccountFiles {
    val catalog: Catalog

    /** These have the places of the Craft Essences and materials in the [catalog], from 1 */
    val craftEssenceFaces: FaceBook
    val materialFaces: FaceBook

    /** What this build reads of the account at all */
    val values: Set<AccountValue> get() = AccountValue.ALL

    /** What the next run reads */
    var scan: AccountScan

    /** What the last scan of everything had read when it was stopped */
    val memory: ScanMemory get() = ScanMemory()

    /** An empty one if nothing was read yet */
    fun account(): Account

    /** The pictures of [unclear cards][Account.unclear] are kept too. */
    fun save(account: Account)

    /** How much a party may cost now. It says nothing about what the account has. */
    fun setPartyLimit(limit: Int)

    /** The own servants who were put into the party with this [number]. This is no news about the account either. */
    fun setStoryParty(number: Int, members: List<PartyMember>)

    /** Who is in a party of the game that was only looked at */
    fun setOwnParty(number: Int, party: SeenParty)

    /** Mystic Codes that were seen while a party was put in. It says nothing about when all of them were read. */
    fun setMysticCodes(keys: List<String>)

    /** Nothing is left in a [chapter] but what its [number] is for, see [ChapterNotes]. No news about the account either. */
    fun setChapterDone(chapter: String, number: String)
}
