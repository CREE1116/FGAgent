package io.github.fate_grand_automata.scripts.fgagent.decks

import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.enums.SupportClass.Archer
import io.github.fate_grand_automata.scripts.enums.SupportClass.Assassin
import io.github.fate_grand_automata.scripts.enums.SupportClass.Caster
import io.github.fate_grand_automata.scripts.enums.SupportClass.Extra
import io.github.fate_grand_automata.scripts.enums.SupportClass.Lancer
import io.github.fate_grand_automata.scripts.enums.SupportClass.Rider
import io.github.fate_grand_automata.scripts.enums.SupportClass.Saber
import io.github.fate_grand_automata.scripts.fgagent.StoryBattle
import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Same cases as `tests/test_story_party.py` in FGAgent. That both choose the same is in [DeckParityTest]. */
class StoryPlannerTest {
    private val quest = Decks.quest("1000008/1")
    private val planner = StoryPlanner(Decks.book, Decks.net)

    private fun roster(vararg servants: Int) = DeckRoster(
        servants.map {
            checkNotNull(Decks.book.servant(it, DeckGrowth(50)))
        },
        emptyList(),
    )

    @Test
    fun `an account with few servants gets a party too`() {
        for (count in 2..5) {
            val plan = planner.plan(
                roster(*listOf(1, 12, 351, 15, 64).take(count).toIntArray()),
                quest,
                listOf(StoryFriend(2, 90)),
            )

            assertEquals(count, plan.members.size)
        }
        assertFailsWith<IllegalArgumentException> { planner.plan(roster(1), quest, listOf(StoryFriend(2, 90))) }
    }

    @Test
    fun `friends whom nobody knows are left out`() {
        val known = StoryFriend(2, 90)

        assertEquals(known, planner.plan(roster(1, 12, 351), quest, listOf(StoryFriend(99999, 120), known)).friend)
        assertFailsWith<IllegalArgumentException> {
            planner.plan(roster(1, 12, 351), quest, listOf(StoryFriend(99999, 120)))
        }
        assertFailsWith<IllegalArgumentException> { planner.plan(roster(1, 12, 351), quest, emptyList()) }
    }

    @Test
    fun `the party of the last battle stays if it is about as good`() {
        val account = roster(1, 12, 351, 15, 64, 17, 26)
        val friends = listOf(StoryFriend(37, 80), StoryFriend(2, 90))
        val best = planner.plan(account, quest, friends)
        val other = listOf(PartyMember(15, 1), PartyMember(64, 1), PartyMember(17, 1))
        fun with(within: Double, party: List<PartyMember> = other) =
            StoryPlanner(Decks.book, Decks.net, within, within).plan(account, quest, friends, current = party)

        assertNull(best.before)
        val kept = with(1.0)
        assertTrue(kept.isKept && kept.before == kept.forecast)
        assertEquals(listOf(15 to 50, 64 to 50, 17 to 50), kept.members.map { it.servant to it.level })
        val new = with(-1.0)
        assertFalse(new.isKept)
        assertEquals(kept.before, new.before)
        assertEquals(best.members to best.friend, new.members to new.friend)
        // Even if it wins as often, it goes if it is much weaker
        assertTrue(kept.before!!.strength < best.forecast.strength)
        assertFalse(
            StoryPlanner(Decks.book, Decks.net, 1.0, 0.0).plan(account, quest, friends, current = other).isKept,
        )
        // The account does not have these any more
        assertNull(with(1.0, other + PartyMember(2, 1)).before)
        assertNull(with(1.0, listOf(PartyMember(15, 1), PartyMember(64, 1, craftEssence = 34))).before)
    }

    @Test
    fun `with a party that is fixed only the friend is chosen`() {
        val account = roster(1, 12, 351, 15, 64, 17, 26)
        val friends = listOf(37, 2).map { StoryFriend(it, 90) }
        val party = listOf(PartyMember(15, 1), PartyMember(64, 1), PartyMember(17, 1))
        val strict = StoryPlanner(Decks.book, Decks.net, -1.0, -1.0)

        assertFalse(strict.plan(account, quest, friends, current = party).isKept)
        val plan = StoryPlanner(Decks.book, Decks.net).plan(account, quest, friends, current = party, isFixed = true)
        assertEquals(party.map { it.servant }, plan.members.map { it.servant })
        assertTrue("같은 파티로 다시 출격" in plan.reasons { "$it" }.last())
        assertEquals(
            plan.friend.servant,
            planner.wishes(account, quest, listOf(37, 2), current = party, isFixed = true).servants.first(),
        )
        assertFailsWith<IllegalArgumentException> { planner.plan(account, quest, friends, isFixed = true) }
    }

    @Test
    fun `supporters go first if they are about as good`() {
        val account = roster(1, 12, 351, 15, 64)
        val friends = Decks.book.servants(rarity = 5).map { StoryFriend(it, 90) }
        val usual = planner.plan(account, quest, friends)
        val (best, strongest) = usual.friends.first()
        fun strengthOf(friend: StoryFriend) = usual.friends.single { it.first == friend }.second
        fun with(vararg supporters: Int) =
            StoryPlanner(Decks.book, Decks.net, supporters = supporters.toSet()).plan(account, quest, friends)

        val near = usual.friends.last { strongest - it.second < .018f }.first
        val far = usual.friends.first { strongest - it.second > .022f }.first
        assertTrue(near != best)
        assertEquals(near, with(near.servant).friend)
        assertEquals(near, with(near.servant, far.servant).friend)
        assertEquals(best, with(far.servant).friend)
        assertEquals(best, with(near.servant, best.servant).friend)
        // What the model expects is still said as it is
        assertEquals(strengthOf(near), with(near.servant).forecast.strength)
        assertTrue("서포터를 먼저 고름" in with(near.servant).reasons { "$it" }.first())
        assertTrue("가장 높음" in usual.reasons { "$it" }.first())
    }

    @Test
    fun `which tabs are looked at`() {
        fun tabs(vararg servants: Int, good: List<SupportClass> = emptyList()) =
            StoryWishes(servants.toList(), 1f, Decks.book::className).tabs(good)

        // Artoria, Altera, Emiya, and Jeanne, who is on the "extra" tab
        assertEquals(listOf(Saber, Archer), tabs(2, 8, 11, 59))
        // A good class of which nobody is wanted, too
        assertEquals(listOf(Saber, Lancer), tabs(2, 8, 11, 59, good = listOf(Rider, Lancer)))
        assertEquals(listOf(Archer, Saber), tabs(2, 11, 12, good = listOf(Archer, Saber)))
        assertEquals(listOf(Extra, Assassin), tabs(59, 106, good = listOf(Assassin)))
        assertEquals(listOf(Saber, Caster), tabs(good = listOf(Caster)))
        // Koyanskaya of Light, though most of the others are Sabers
        val wishes = listOf(314, 2, 8, 11)
        assertEquals(listOf(Saber, Archer), StoryWishes(wishes, 1f, Decks.book::className).tabs(emptyList()))
        assertEquals(
            listOf(Assassin, Saber),
            StoryWishes(wishes, 1f, Decks.book::className, supporters = setOf(314)).tabs(emptyList()),
        )
    }

    @Test
    fun `nobody is wished for without a party`() {
        assertFailsWith<IllegalArgumentException> { planner.wishes(roster(1), quest, listOf(2, 8)) }
        val wishes = planner.wishes(roster(1, 12, 351), quest, listOf(2, 8, 37, 59), count = 3)
        val best = planner.plan(roster(1, 12, 351), quest, listOf(2, 8, 37, 59).map { StoryFriend(it, 90) })

        assertEquals(3, wishes.servants.size)
        assertEquals(best.friend.servant to best.forecast.strength, wishes.servants[0] to wishes.strength)
        assertTrue(wishes.isNear(best))
    }

    @Test
    fun `skills of a friend are guessed from the level`() {
        assertEquals(
            listOf(1, 1, 9, 10, 10),
            listOf(1, 14, 90, 100, 120).map {
                StoryFriend(2, it).growth.skills.distinct().single()
            },
        )
    }

    @Test
    fun `craft essences are known by their names in the simulator`() {
        assertEquals(34, Decks.book.craftEssenceNumber("kaleidoscope"))
        assertNull(Decks.book.craftEssenceNumber("nothing"))
    }

    @Test
    fun `the story files say how many battles a quest has and which only allow some servants`() {
        val battles = File("../app/src/main/assets/story").listFiles()!!.flatMap { StoryBattle.parse(it.readText()) }
        val training = battles.filter { it.key.substringBefore('/') == "1000008" }

        assertEquals(listOf(5), training.map { it.phases }.distinct())
        assertEquals((1..training.size).toList(), training.map { it.phase }.sorted())
        assertTrue(battles.any { it.limited } && battles.count { it.limited } < battles.size / 3)
        assertTrue(battles.all { it.phase <= it.phases })
    }
}
