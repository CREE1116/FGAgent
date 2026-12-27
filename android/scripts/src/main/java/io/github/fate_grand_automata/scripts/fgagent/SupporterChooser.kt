package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.fgagent.decks.Supporters

/**
 * For a battle that nobody knows anything about, if the own party has somebody who can win it: looks for a supporter who fits the
 * Noble Phantasm of that one, before anybody else.
 *
 * @param card of the Noble Phantasm: BUSTER, ARTS or QUICK
 */
class SupporterChooser(private val card: String, private val supporters: Supporters) : FriendChooser {
    private val order = supporters.of(card)

    /** Where these supporters are. All of them could be on the first tab too, but there are many more friends. */
    override fun tabs(good: List<SupportClass>) = when (card) {
        "BUSTER" -> listOf(SupportClass.Assassin, SupportClass.Extra)
        "ARTS" -> listOf(SupportClass.Caster)
        else -> listOf(SupportClass.Caster, SupportClass.Extra)
    } + SupportClass.All

    override fun chooseAtOnce(friends: List<StoryFriend>) =
        choose(friends.filter { supporters.isFor(card, it.servant) && it.level >= RAISED })

    /** @return `null` if there is no such supporter. Then it is the strongest one of all, as for a party without a leader. */
    override fun choose(friends: List<StoryFriend>) = friends
        .filter { it.servant in order && it.level >= MIN_LEVEL }
        .minWithOrNull(compareBy({ it.level < RAISED }, { order.indexOf(it.servant) }, { -it.level }))

    override fun forget() = Unit

    companion object {
        /** From this level on a servant can carry a party, and most supporters have good skills. */
        const val RAISED = 80
        private const val MIN_LEVEL = 60
    }
}
