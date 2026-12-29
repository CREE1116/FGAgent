package io.github.fate_grand_automata.scripts.fgagent.account

/** What the details of one servant have shown so far, while they are scrolled from the top to the bottom */
class ServantSheet {
    var head: DetailReader.Head? = null
    var codes: List<Int> = emptyList()
    private val own = mutableMapOf<Int, DetailReader.Skill>()
    private val appends = mutableMapOf<Int, Int>()
    private var np: Int? = null
    private var isBelowTitle = false

    fun add(page: DetailReader.Page) {
        for (skill in page.skills) {
            val level = skill.level ?: continue
            if (skill.isOwn) {
                if (skill.number <= SKILLS) own.getOrPut(skill.number) { skill }
            } else if (isBelowTitle || page.appendsFrom?.let { skill.y > it } == true) {
                // The class skills above the title are green too
                appends.getOrPut(skill.number) { level }
            }
        }
        if (page.appendsFrom != null) isBelowTitle = true
        np = np ?: page.np
    }

    /** As the game shows them, 0 = not unlocked yet. `null` if one is missing */
    private val skills: List<Int>? get() = (1..SKILLS).map { own[it]?.level ?: return null }
    private val appendLevels: List<Int>? get() = (1..APPENDS).map { appends[it] ?: return null }

    /** `null` if not all of it could be read */
    fun servant(number: Int, level: Int, maxLevel: Int): OwnedServant? {
        val top = head ?: return null
        val upgrades = (1..SKILLS).map { own[it]?.upgrades ?: return null }
        // The top says how many there are
        if (upgrades.sum() != top.doneSkills) return null

        return OwnedServant(
            number,
            level,
            maxLevel,
            np ?: return null,
            appends = appendLevels ?: return null,
            details = ServantDetails(top.fouHp, top.fouAtk, upgrades, top.doneNp, codes),
        ).withSkills(skills ?: return null)
    }

    /** For the user to fill in */
    fun unclear(number: Int, level: Int, maxLevel: Int) =
        UnclearCard(AccountPart.Servants, number, isKnown = true, level, maxLevel, np, skills, appendLevels)

    private companion object {
        const val SKILLS = 3
        const val APPENDS = 5
    }
}
