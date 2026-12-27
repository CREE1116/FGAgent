package io.github.fate_grand_automata.scripts.fgagent.party

import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals

class MysticCodeChoiceTest {
    private var account = Account()
    private val accounts = mockk<AccountFiles> {
        every { account() } answers { account }
        every { setMysticCodes(any()) } answers { account = account.copy(mysticCodes = firstArg()) }
    }

    /** What the game has. It shows them in this order */
    private var there = listOf("chaldea")
    private var worn = "chaldea"
    private var visits = 0

    private fun choose(isRead: Boolean = true) = MysticCodeChoice(accounts, ::wear) {}.wearBest(worn.takeIf { isRead })

    private fun wear(key: String): List<String> {
        visits++
        val seen = there.takeWhile { it != key }
        if (key !in there) return seen
        worn = key

        return seen + key
    }

    @Test
    fun `the best one is put on, and only once`() {
        there = listOf("mages_association", "atlas_50", "arctic", "combat_uniform", "chaldea")
        account = Account(mysticCodes = there - "atlas_50")
        worn = "arctic"
        choose()
        assertEquals("combat_uniform", worn)
        choose()
        assertEquals(1, visits)
    }

    @Test
    fun `an account whose Mystic Codes were never read`() {
        there = listOf("chaldea", "atlas_50", "combat_uniform")
        choose()
        assertEquals("combat_uniform", worn)
        assertEquals(setOf("chaldea", "combat_uniform"), account.mysticCodes.toSet())
        choose()
        assertEquals(2, visits)
    }

    @Test
    fun `the only one is not looked for again`() {
        repeat(3) { choose() }
        assertEquals(1, visits)
        assertEquals(listOf("chaldea"), account.mysticCodes)
    }

    @Test
    fun `one that is not in the account file counts too`() {
        account = Account(mysticCodes = listOf("chaldea"))
        worn = "decisive_battle"
        choose()
        assertEquals(0, visits)
        assertEquals(listOf("chaldea", "decisive_battle"), account.mysticCodes)
    }

    @Test
    fun `one that the account does not have any more`() {
        account = Account(mysticCodes = listOf("decisive_battle", "chaldea"))
        there = listOf("chaldea", "arctic")
        choose()
        assertEquals("arctic", worn)
        assertEquals(there.toSet(), account.mysticCodes.toSet())
    }

    @Test
    fun `it looks if our button covers the one of the party`() {
        account = Account(mysticCodes = listOf("arctic", "chaldea"))
        there = listOf("chaldea", "arctic")
        choose(isRead = false)
        assertEquals("arctic", worn)
    }
}
