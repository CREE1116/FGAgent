package io.github.fate_grand_automata.scripts.ai.sheba

import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.enums.SupportClass.Archer
import io.github.fate_grand_automata.scripts.enums.SupportClass.Assassin
import io.github.fate_grand_automata.scripts.enums.SupportClass.Caster
import io.github.fate_grand_automata.scripts.enums.SupportClass.Extra
import io.github.fate_grand_automata.scripts.enums.SupportClass.Lancer
import io.github.fate_grand_automata.scripts.enums.SupportClass.Rider
import io.github.fate_grand_automata.scripts.enums.SupportClass.Saber
import io.github.fate_grand_automata.scripts.fgagent.StoryBattle
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckGrowth
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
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

    /**
     * Takes the place of Sheba where only what the planner does with its ratings is checked, so that a new model breaks none
     * of these tests. The parties come friend by friend, as many with each.
     *
     * @param worth of a party with this friend, and whether it is the one of the game
     */
    private fun rating(friends: List<StoryFriend>, worth: (StoryFriend, Boolean) -> DeckForecast) =
        DeckRating { parties ->
            val own = roster(*inGame.map { it.servant }.toIntArray()).servants
            val there = friends.map { friend ->
                val guest = checkNotNull(Decks.book.servant(friend.servant, friend.growth))
                val party = own.take(2) + guest + own.drop(2)
                DeckEncoder(Decks.book, quest).encode(Deck(party, party.map { null }))
            }

            parties.mapIndexed { i, numbers ->
                worth(friends[i * friends.size / parties.size], there.any { it.contentEquals(numbers) })
            }
        }

    private val inGame = listOf(PartyMember(15, 1), PartyMember(64, 1), PartyMember(17, 1))

    @Test
    fun `the party of the last battle stays if it is about as good`() {
        val account = roster(1, 12, 351, 15, 64, 17, 26)
        val friends = listOf(StoryFriend(37, 80), StoryFriend(2, 90))

        /** How much worse the party of the game is than the best one */
        fun stays(lessWin: Float, lessStrength: Float): Boolean {
            val planner = StoryPlanner(
                Decks.book,
                rating(friends) { friend, isInGame ->
                    val strength = if (friend == friends[1]) .82f else .8f
                    if (isInGame) DeckForecast(.9f - lessWin, strength - lessStrength) else DeckForecast(.9f, strength)
                },
            )
            val best = planner.plan(account, quest, friends)
            val plan = planner.plan(account, quest, friends, current = inGame)

            assertNull(best.before)
            assertEquals(friends[1] to friends[1], best.friend to plan.friend)
            assertEquals(DeckForecast(.9f - lessWin, .82f - lessStrength) to best.forecast, plan.before to plan.after)
            assertEquals(if (plan.isKept) plan.before else plan.after, plan.forecast)
            assertEquals(
                if (plan.isKept) listOf(15 to 50, 64 to 50, 17 to 50) else best.members.map { it.servant to it.level },
                plan.members.map { it.servant to it.level },
            )
            return plan.isKept
        }

        assertTrue(stays(0f, 0f))
        // It may win 10% less often and be 5 points weaker
        assertTrue(stays(.09f, .04f))
        assertFalse(stays(.11f, 0f))
        // Even if it wins as often, it goes if it is much weaker
        assertFalse(stays(0f, .06f))
    }

    @Test
    fun `whoever was just raised goes if that is about as good`() {
        val account = roster(1, 12, 351, 15, 64, 17, 26)
        val friends = listOf(StoryFriend(2, 90))

        /** @param less how much weaker every other party is than the one of the game */
        fun goes(less: Float): StoryParty {
            val rating = rating(friends) { _, isInGame -> DeckForecast(.9f, if (isInGame) .8f else .8f - less) }

            return StoryPlanner(Decks.book, rating).plan(account, quest, friends, current = inGame, raised = setOf(12))
        }

        val plan = goes(.005f)
        assertFalse(plan.isKept)
        assertTrue(12 in plan.members.take(2).map { it.servant })
        assertTrue("방금 키운 12 출전" in plan.reasons { "$it" }.last())
        // More than a point is too much
        assertTrue(goes(.02f).isKept)
    }

    @Test
    fun `a party that the account does not have any more does not stay`() {
        val account = roster(1, 12, 351, 15, 64, 17, 26)
        fun before(party: List<PartyMember>) = StoryPlanner(Decks.book, Decks.net, 1.0, 1.0)
            .plan(account, quest, listOf(StoryFriend(2, 90)), current = party).before

        assertTrue(before(inGame) != null)
        assertNull(before(inGame + PartyMember(2, 1)))
        assertNull(before(listOf(PartyMember(15, 1), PartyMember(64, 1, craftEssence = 34))))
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
        assertTrue("바꾸지 않고 출격" in plan.reasons { "$it" }.last())
        assertEquals(
            plan.friend.servant,
            planner.wishes(account, quest, listOf(37, 2), current = party, isFixed = true).servants.first(),
        )
        assertFailsWith<IllegalArgumentException> { planner.plan(account, quest, friends, isFixed = true) }
    }

    @Test
    fun `supporters go first if they are about as good`() {
        val account = roster(1, 12, 351, 15, 64)
        val friends = Decks.book.servants(rarity = 5).take(8).map { StoryFriend(it, 90) }
        // Each is half a point weaker than the one before, and a supporter may be 2 points weaker
        val rating = rating(friends) { friend, _ -> DeckForecast(.9f, .8f - .005f * friends.indexOf(friend)) }
        fun with(vararg supporters: StoryFriend) =
            StoryPlanner(Decks.book, rating, supporters = supporters.map { it.servant }.toSet())
                .plan(account, quest, friends)

        val usual = with()
        val (best, near, far) = listOf(friends[0], friends[3], friends[5])
        assertEquals(friends, usual.friends.map { it.first })
        assertEquals(best, usual.friend)
        assertEquals(near, with(near).friend)
        assertEquals(near, with(near, far).friend)
        assertEquals(best, with(far).friend)
        assertEquals(best, with(near, best).friend)
        // What the model expects is still said as it is
        assertEquals(.785f, with(near).forecast.strength)
        assertTrue("서포터를 먼저 고름" in with(near).reasons { "$it" }.first())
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
