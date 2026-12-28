package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountTest {
    private val gil = OwnedServant(12, level = 50, np = 1, skills = listOf(4, 1, 1), lockedSkills = listOf(3))
    private val before = Account(listOf(gil, OwnedServant(15)))

    @Test
    fun `a servant who is new or stronger is told apart from other news`() {
        fun with(servant: OwnedServant) =
            before.copy(servants = listOf(servant, OwnedServant(15))).isStrongerThan(before)

        assertFalse(with(gil))
        // Copies and materials are no reason to choose the party again, and somebody who was sold isn't there any more anyway
        assertFalse(with(gil.copy(cards = 2)) || with(gil.copy(maxLevel = 70)))
        assertFalse(before.copy(servants = listOf(gil)).isStrongerThan(before))
        assertFalse(before.copy(storyParty = listOf(PartyMember(12, 50))).isStrongerThan(before))
        for (raised in listOf(
            gil.copy(level = 51),
            gil.copy(np = 2),
            gil.copy(skills = listOf(4, 2, 1)),
            gil.copy(lockedSkills = emptyList()),
            gil.copy(appends = listOf(0, 1, 0, 0, 0)),
        )) {
            assertTrue(with(raised), "$raised")
        }
        assertTrue(before.copy(servants = before.servants + OwnedServant(17)).isStrongerThan(before))
        assertTrue(before.isStrongerThan(Account()))
    }

    @Test
    fun `an account of an older version of the app is still readable`() {
        val old = Account.parse("""{"servants":[{"number":12}],"storyParty":[{"servant":12,"level":50}]}""")
        assertEquals(12, old.storyParty.single().servant)
        assertFalse(old.isPartyOutdated)
        assertTrue(Account.parse(old.copy(isPartyOutdated = true).toJson()).isPartyOutdated)
    }

    /** Otherwise somebody who was raised would only get in if that makes a big difference. */
    @Test
    fun `a party that stays after a raise is still outdated`() {
        val (old, new) = listOf(12, 17).map { listOf(PartyMember(it, 50)) }
        val account = Account(storyParty = old, isPartyOutdated = true)

        assertTrue(account.withStoryParty(15, old).isPartyOutdated)
        assertFalse(account.withStoryParty(15, new).isPartyOutdated)
        assertFalse(Account(storyParty = old).withStoryParty(15, old).isPartyOutdated)
        assertEquals(new, account.withStoryParty(15, new).ownParties.getValue(15).members)
    }

    /** The roster of FGAgent has the same field. */
    @Test
    fun `Mystic Codes come with and without levels`() {
        val account = Account(mysticCodes = listOf("chaldea", "arctic"))

        assertEquals(account, Account.parse(account.toJson()))
        assertEquals(account, Account.parse("""{"mystic_codes": ["chaldea", "arctic"]}"""))
        assertEquals(account, Account.parse("""{"mystic_codes": {"chaldea": 6, "arctic": 10}}"""))
    }

    @Test
    fun `finished chapters are kept in the account`() {
        assertEquals(emptyMap(), Account.parse("""{"servants":[]}""").doneChapters)
        val done = mapOf("100" to "0f3a", "record_1_5" to "ffee")
        assertEquals(done, Account.parse(Account(doneChapters = done).toJson()).doneChapters)
    }
}
