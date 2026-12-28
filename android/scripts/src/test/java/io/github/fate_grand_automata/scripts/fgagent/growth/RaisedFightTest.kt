package io.github.fate_grand_automata.scripts.fgagent.growth

import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.github.fate_grand_automata.scripts.fgagent.account.AccountSamples
import io.github.fate_grand_automata.scripts.fgagent.account.OwnedMaterials
import io.github.fate_grand_automata.scripts.fgagent.account.OwnedServant
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckFiles
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckRoster
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckStoryBattle
import io.github.fate_grand_automata.scripts.fgagent.decks.Decks
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryPlanner
import io.github.fate_grand_automata.scripts.fgagent.party.PartyCosts
import io.github.fate_grand_automata.scripts.fgagent.party.StoryParties
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Whoever is raised after a battle has to fight in the next one. Trismegistus, Sheba and the rules around them are the real ones here,
 * with accounts that somebody could have after some weeks.
 */
class RaisedFightTest {
    private val net = GrowthNet(File("../app/src/main/assets/ai/trismegistus_mlp_v2.onnx").readBytes())
    private val costs = GrowthCosts.parse(File("../app/src/main/assets/account/costs.json").readText())
    private val planner = GrowthPlanner(Decks.book, costs, Decks.net, net)
    private val battles = Decks.stories.wars.take(5).flatMap { it.battles }.filter { !it.restricted }
    private val everybody = Decks.book.servants(rarity = 5).filter { it in AccountSamples.catalog.servants }
    private val common = Decks.book.servants(rarity = 3).filter { it in AccountSamples.catalog.servants }

    private fun account(random: Random) = Account(
        servants = listOf(OwnedServant(STRONGEST, 90, 90), OwnedServant(everybody.random(random), 25, 50)) +
            common.shuffled(random).take(20).map {
                OwnedServant(
                    it,
                    level = if (random.nextInt(4) ==
                        0
                    ) {
                        30
                    } else {
                        1
                    },
                    40,
                )
            },
        qp = 50_000_000,
        materials = OwnedMaterials(embers = mapOf("4*/ALL" to 200)),
    )

    @Test
    fun `whoever is raised fights in the next battle`() {
        var raised = 0
        val leftOut = mutableListOf<String>()
        for (seed in 1..BATTLES) {
            val random = Random(seed)
            val battle = battles.random(random)
            val friends = everybody.shuffled(random).take(12).map { StoryFriend(it, 90) }
            val game = Game(account(random), battle, friends)
            game.account = game.account.withStoryParty(15, game.next())
            Comeback(ComebackRules(maxDefeats = 0, mayRaise = true), game.api).grow(battle.key, isSlow = true)
            if (game.account.raised.isEmpty()) continue
            raised++

            // It goes on after the next battle if somebody needs more than there was time for
            val front = game.next().take(2).map { it.servant }
            (game.account.raised - front.toSet()).filter {
                game.isEnough(it)
            }.mapTo(leftOut) { "$seed: No.$it, $front" }
        }

        assertTrue(raised >= BATTLES / 10, "Hardly anybody was raised: $raised of $BATTLES")
        assertTrue(leftOut.isEmpty(), "$raised raised, left out: $leftOut")
    }

    private inner class Game(var account: Account, val battle: DeckStoryBattle, val friends: List<StoryFriend>) {
        private val parties = StoryParties(
            api = mockk(relaxed = true),
            hud = mockk(),
            screen = mockk(),
            accounts = mockk<AccountFiles> { every { catalog } returns AccountSamples.catalog },
            files = mockk(),
            decks = mockk<DeckFiles> {
                every { deckBook } returns Decks.book
                every { deckStories } returns Decks.stories
                every { openDeckNet() } answers { Decks.newNet() }
            },
            scanner = mockk(),
            finder = mockk(),
            shown = mockk(),
            button = mockk(),
        ).also { it.friends = friends }

        fun next() = StoryPlanner(Decks.book, Decks.net).plan(
            DeckRoster.of(account, Decks.book),
            Decks.stories.quest(battle),
            friends,
            current = account.storyParty,
            raised = account.raised,
        ).members

        fun isEnough(servant: Int) =
            parties.wouldFight(servant, battle, account.copy(raised = account.raised - servant))

        val api = mockk<ComebackGame>(relaxed = true) {
            every { level(any()) } answers { account.servants.first { it.number == firstArg() }.level }
            every { advise(any(), any(), any(), any()) } answers {
                planner.advise(
                    account,
                    Decks.stories.quest(battle),
                    GrowthFacts(mayUseMaterials = false),
                    isUseful = arg(3),
                )
            }
            every { wouldFight(any(), any(), any()) } answers {
                val servant = secondArg<Int>()
                val natural = Decks.book.naturalLevel(AccountSamples.catalog.servants.getValue(servant).rarity)

                parties.wouldFight(
                    servant,
                    battle,
                    if (thirdArg()) account.withLevelsLeft(servant, natural) else account,
                )
            }
            every { raise(any(), any()) } answers {
                val servant = account.servants.first { it.number == firstArg() }
                val level = (servant.level..servant.maxLevel).last { exp(it) <= exp(servant.level) + EMBERS }
                account = account.withLevelRaised(servant.number, level, account.qp!!)

                true
            }
        }
    }

    private companion object {
        const val STRONGEST = 351
        const val BATTLES = 120

        /** What twenty small ones give */
        const val EMBERS = 180_000

        fun exp(level: Int) = 100 * (level - 1) * level * (level + 1) / 6
    }
}
