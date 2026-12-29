package io.github.fate_grand_automata.scripts.fgagent.account

/**
 * What a scan can leave out, because no model needs it any more. Whoever builds the app decides that, with `laplace.read.*` in
 * `android/gradle.properties`.
 *
 * The level of a servant is not one of them: the lists are told apart by it, and servants are found again.
 *
 * @param key what is behind `laplace.read.`
 */
enum class AccountValue(val key: String) {
    NpLevels("npLevels"),
    Skills("skills"),
    AppendSkills("appendSkills"),
    RankUps("rankUps"),
    Fous("fous"),
    CommandCodes("commandCodes"),
    CraftEssences("craftEssences"),

    /** With the QP */
    Items("items"),
    MysticCodes("mysticCodes"),
    ;

    companion object {
        val ALL = entries.toSet()

        /** Of a servant, in a list */
        val inLists = setOf(NpLevels, Skills, AppendSkills)

        /** Of a servant, only in its details */
        val inDetails = setOf(RankUps, Fous, CommandCodes)

        /** @param keys of those that are not read, with commas between them */
        fun allBut(keys: String): Set<AccountValue> {
            val off = keys.split(",").filter { it.isNotBlank() }

            return ALL -
                off.map { key -> requireNotNull(entries.find { it.key == key }) { "Nothing is called $key" } }.toSet()
        }
    }
}

internal fun Set<AccountValue>.reads(part: AccountPart) = when (part) {
    AccountPart.Servants -> true
    AccountPart.CraftEssences -> AccountValue.CraftEssences in this
    AccountPart.Items -> AccountValue.Items in this
    AccountPart.MysticCodes -> AccountValue.MysticCodes in this
}

/** Whether there is anything to do for [scan] */
fun Set<AccountValue>.offers(scan: AccountScan) = when (scan) {
    AccountScan.Everything, AccountScan.Changes -> true

    AccountScan.CraftEssences -> reads(AccountPart.CraftEssences)

    AccountScan.Items -> reads(AccountPart.Items)

    AccountScan.MysticCodes -> reads(AccountPart.MysticCodes)

    // The lists only tell the copies of a servant apart by their level
    AccountScan.Copies -> needDetails
}

/** Whether each servant has to be opened. If not, the lists show all the rest much faster. */
internal val Set<AccountValue>.needDetails get() = any { it in AccountValue.inDetails }

/**
 * Leaves what is not among [values] as it was.
 *
 * @param before the same servant until now, `null` if new
 */
fun OwnedServant.keeping(before: OwnedServant?, values: Set<AccountValue>): OwnedServant {
    val old = before ?: OwnedServant(number)
    val hasSkills = AccountValue.Skills in values

    return copy(
        np = if (AccountValue.NpLevels in values) np else old.np,
        skills = if (hasSkills) skills else old.skills,
        lockedSkills = if (hasSkills) lockedSkills else old.lockedSkills,
        appends = if (AccountValue.AppendSkills in values) appends else old.appends,
        unread = AccountValue.inLists.filter { it !in values && (before == null || it in before.unread) }.toSet(),
    )
}

/** The same for the details */
internal fun ServantDetails.keeping(before: ServantDetails?, values: Set<AccountValue>): ServantDetails {
    val old = before ?: ServantDetails()
    val hasFous = AccountValue.Fous in values
    val hasRankUps = AccountValue.RankUps in values

    return ServantDetails(
        fouHp = if (hasFous) fouHp else old.fouHp,
        fouAtk = if (hasFous) fouAtk else old.fouAtk,
        skillUpgrades = if (hasRankUps) skillUpgrades else old.skillUpgrades,
        npUpgrades = if (hasRankUps) npUpgrades else old.npUpgrades,
        codes = if (AccountValue.CommandCodes in values) codes else old.codes,
        unread = AccountValue.inDetails.filter { it !in values && (before == null || it in before.unread) }.toSet(),
    )
}
