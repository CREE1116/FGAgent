package io.github.fate_grand_automata.scripts.fgagent.account

/**
 * What a scan has found out about a servant.
 *
 * @param before `null` if they are new
 */
data class ServantChange(val before: OwnedServant?, val now: OwnedServant) {
    enum class Kind(internal val value: AccountValue? = null) {
        Level,
        Np(AccountValue.NpLevels),
        Skills(AccountValue.Skills),
        Appends(AccountValue.AppendSkills),
    }

    /** With what it was and what it is, e.g. "4/1/1" and "5/1/1". A skill that is not unlocked is "-". */
    val steps = before?.let { old ->
        listOf(
            Triple(Kind.Level, "${old.level}", "${now.level}"),
            Triple(Kind.Np, "${old.np}", "${now.np}"),
            Triple(Kind.Skills, old.shownSkills(), now.shownSkills()),
            Triple(Kind.Appends, old.shownAppends(), now.shownAppends()),
        ).filter { (kind, then, now) -> then != now && kind.value !in old.unread }
    }.orEmpty()

    private fun OwnedServant.shownSkills() =
        skills.withIndex().joinToString("/") { (i, level) -> if (i + 1 in lockedSkills) "-" else "$level" }

    private fun OwnedServant.shownAppends() = appends.joinToString("/") { if (it == 0) "-" else "$it" }
}

/** Servants who are new or have grown since [before], in the order of the account. After the first scan there is nothing to compare. */
fun Account.changesSince(before: Account): List<ServantChange> {
    if (before.servants.isEmpty()) return emptyList()
    val known = before.servants.associateBy { it.number }

    return servants.map { ServantChange(known[it.number], it) }.filter { it.before == null || it.steps.isNotEmpty() }
}
