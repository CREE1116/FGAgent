package io.github.fate_grand_automata.scripts.ai.sheba

import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckBook
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckGrowth
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckQuest
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckServant
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.fgagent.party.PartyMember
import java.util.Locale

/** Only the level is read. Skills are usually raised along with it. */
internal val StoryFriend.growth
    get() = DeckGrowth(level, skills = List(3) { ((level + 5) / 10).coerceIn(1, 10) })

/**
 * Whom to take to a story battle.
 *
 * @param members the own servants, two for the front line first
 * @param friends the strength with each, the best first
 * @param before what the model expects of the party that is in the game, `null` = there is none
 * @param after and of the best one, which may be another
 * @param isKept whether it is still that party
 * @param raised those of [members] who go because they were just raised, though another party is as good or a bit better
 * @param rank what the friend was chosen by: the strength, and a bit more for one of those who go first
 */
class StoryParty(
    val battle: String,
    val friend: StoryFriend,
    val members: List<PartyMember>,
    val forecast: DeckForecast,
    val friends: List<Pair<StoryFriend, Float>> = emptyList(),
    val before: DeckForecast? = null,
    val after: DeckForecast? = null,
    val isKept: Boolean = false,
    val rank: Float = forecast.strength,
    val raised: List<Int> = emptyList(),
) {
    /**
     * Why this friend, and why this party, for the player.
     *
     * @param name of a servant by its collection number
     */
    fun reasons(name: (Int) -> String): List<String> {
        fun percent(win: Float) = "${Math.rint(100.0 * win).toInt()}%"

        fun points(strength: Float) = "%.1f점".format(Locale.ROOT, 100.0 * strength)

        val others = friends.drop(1).take(2).joinToString { (friend, strength) ->
            "${name(friend.servant)} ${points(strength)}"
        }
        val isStrongest = friends.none { it.second > forecast.strength }
        val why = "프렌드: ${name(friend.servant)} Lv.${friend.level}. 예상 승률 ${percent(forecast.win)}, " +
            "점수 ${points(forecast.strength)}(승률, 턴 수, 생존)" +
            when {
                others.isEmpty() -> ""
                isStrongest -> "으로 ${friends.size}명 중 가장 높음. 다음 후보: $others"
                else -> ". 점수가 거의 같아서 서포터를 먼저 고름. 다른 후보: $others"
            }
        val party = if (before == null) {
            "파티: 이 전투에 맞춰 새로 짬"
        } else if (after == null) {
            "파티: 바꾸지 않고 출격. ${percent(before.win)}에 ${points(before.strength)}"
        } else {
            "파티: ${if (isKept) "그대로 둠" else "바꿈"}. 지금 파티는 ${percent(before.win)}에 ${points(before.strength)}, " +
                "새로 짜면 ${percent(after.win)}에 ${points(after.strength)}"
        } + if (raised.isEmpty()) "" else ". 방금 키운 ${raised.joinToString(transform = name)} 출전"

        return listOf(why, party)
    }
}

/**
 * Whom to look for in the support list, which only shows two of its many friends at a time.
 *
 * @param servants the best ones for the battle, the best first
 * @param strength with the best one
 * @param rank the one of [StoryParty] with the best one
 * @param supporters who go first if they are about as good
 */
class StoryWishes(
    val servants: List<Int>,
    val strength: Float,
    private val classOf: (Int) -> String?,
    private val rank: Float = strength,
    private val supporters: Set<Int> = emptySet(),
) {
    /**
     * The two class tabs to look at besides "all": the one where most of these are, and another one of those that the game marks
     * as [good] against the enemies. If the best one is a supporter, the first tab is the one of that.
     */
    fun tabs(good: List<SupportClass>): List<SupportClass> {
        val there = servants.take(WISHES_FOR_TABS).groupingBy(::tab).eachCount()
        val first = servants.firstOrNull()?.takeIf { it in supporters }?.let(::tab)
        val order = (CLASS_TABS.values + SupportClass.Extra)
            .sortedByDescending { if (it == first) Int.MAX_VALUE else there[it] ?: 0 }

        return listOf(order[0], order.drop(1).firstOrNull { it in good } ?: order[1])
    }

    private fun tab(servant: Int) = CLASS_TABS[classOf(servant)] ?: SupportClass.Extra

    /** Whether looking for a better friend than the one of this party is not worth the time */
    fun isNear(party: StoryParty) = party.rank.toDouble() >= rank - NEAR_WISH

    /**
     * For the player
     *
     * @param name of a servant by its collection number
     */
    fun text(name: (Int) -> String) = "찾는 프렌드: ${servants.take(3).joinToString { name(it) }} 등 " +
        "%.1f점에 가까운 서번트".format(Locale.ROOT, 100.0 * strength)

    private companion object {
        val CLASS_TABS = SupportClass.entries
            .filter { it in SupportClass.Saber..SupportClass.Berserker }
            .associateBy { it.name.lowercase() }
    }
}

/**
 * Sheba's part before a story battle: which friend to borrow, and which own servants go with them.
 *
 * It rates the good parties that [DeckBuilder] makes of the account, each with every friend who was seen in the support list.
 * This is `plan` of `harness/story_party.py` in FGAgent, and both have to choose the same.
 *
 * @param supporters who are taken first if they are about as good as the best friend, see [SUPPORTER_LEAD]. That is only for the
 * quests outside the story, so FGAgent doesn't have it.
 */
class StoryPlanner(
    private val book: DeckBook,
    private val rating: DeckRating,
    private val keepWithin: Double = KEEP_WITHIN,
    private val keepWithinStrength: Double = KEEP_WITHIN_STRENGTH,
    private val supporters: Set<Int> = emptySet(),
) {
    /**
     * Whom the model would borrow for this battle if everybody was in the support list
     *
     * @param servants the collection numbers of all who can be there
     * @throws IllegalArgumentException if there is no party for it
     */
    fun wishes(
        roster: DeckRoster,
        quest: DeckQuest,
        servants: List<Int>,
        limit: DeckLimit? = null,
        current: List<PartyMember> = emptyList(),
        count: Int = WISHES,
        isFixed: Boolean = false,
    ): StoryWishes {
        val everybody = servants.map { StoryFriend(it, WISH_LEVEL) }
        val first = plan(roster, quest, everybody, limit, current, maxParties = 1, isFixed)
        val best = plan(roster, quest, first.friends.take(count).map { it.first }, limit, current, isFixed = isFixed)

        return StoryWishes(
            best.friends.map { it.first.servant },
            best.forecast.strength,
            book::className,
            best.rank,
            supporters,
        )
    }

    /**
     * @param limit what the own servants may cost, if that is known
     * @param current the own servants who are in the game now. They stay if they are about as good, because it takes the game
     * more than a minute to change them
     * @param maxParties only tries the first ones, which is quicker
     * @param isFixed whether the game starts with those of [current], whoever would be better
     * @param raised who should fight now, because they were just raised for it: in the front line, or at least in the party, if that
     * is about as good
     * @throws IllegalArgumentException if there is no such party
     */
    fun plan(
        roster: DeckRoster,
        quest: DeckQuest,
        friends: List<StoryFriend>,
        limit: DeckLimit? = null,
        current: List<PartyMember> = emptyList(),
        maxParties: Int = Int.MAX_VALUE,
        isFixed: Boolean = false,
        raised: Set<Int> = emptySet(),
    ): StoryParty {
        val guests = friends.mapNotNull { friend -> book.servant(friend.servant, friend.growth)?.let { friend to it } }
        require(guests.isNotEmpty()) { "There is nobody to borrow whom the simulator knows" }

        val same = current.takeIf { it.size >= FRIEND_PLACE }?.let { roster.same(it) }
            ?.takeIf { limit == null || limit.fits(it.members, it.ces) }
        require(same != null || !isFixed) { "The account does not have the servants of this party" }
        val others = if (isFixed) {
            emptyList()
        } else {
            DeckBuilder(book, quest, roster.servants, roster.craftEssences, limit).partiesForSupport()
                .filter { it.members.size >= FRIEND_PLACE && !it.isSame(same) }
        }
        val parties = (listOfNotNull(same) + others).take(maxParties)
        require(parties.isNotEmpty()) {
            "The account has too few servants for a party" + limit?.let { " that costs at most ${it.limit}" }.orEmpty()
        }

        val encoder = DeckEncoder(book, quest)
        val options = guests.flatMap { (friend, servant) ->
            parties.map { Triple(friend, it, encoder.encode(it.with(servant))) }
        }
        val forecasts = rating.rate(options.map { it.third })
        val ranks = options.indices.map {
            forecasts[it].strength + if (options[it].first.servant in supporters) SUPPORTER_LEAD else 0f
        }
        val order = compareBy<Int>({ ranks[it] }, { forecasts[it].win })
        val strongest = options.indices.maxWith(order)

        fun use(option: Int) = options[option].second.members.withIndex()
            .sumOf { (place, it) ->
                if (it.number !in raised) {
                    0L
                } else if (place < FRIEND_PLACE) {
                    FRONT_USE
                } else {
                    1L
                }
            }
        val new = if (raised.isEmpty()) {
            strongest
        } else {
            options.indices.filter {
                ranks[it] >= ranks[strongest] - RAISED_LEAD &&
                    forecasts[it].win >= forecasts[strongest].win - RAISED_LEAD
            }.maxWith(compareBy(::use).then(order))
        }
        // With each friend, it is the first one
        val old = same?.let { options.indices.step(parties.size).maxWith(order) }
        val isKept =
            old != null && use(old) >= use(new) && forecasts[old].win.toDouble() >= forecasts[new].win - keepWithin &&
                forecasts[old].strength.toDouble() >= forecasts[new].strength - keepWithinStrength
        val best = if (isKept) old else new
        val (friend, party, _) = options[best]
        // Of each friend with this party, or the best one for that friend
        val each = guests.indices.map {
            it * parties.size
        }.map { if (isKept) it else (it until it + parties.size).maxWith(order) }
        val members = party.members.zip(party.ces) { servant, ce ->
            PartyMember(servant.number, servant.growth.level, ce?.number, ce?.full == true)
        }

        return StoryParty(
            quest.key,
            friend,
            members,
            forecasts[best],
            friends = each.sortedWith(order.reversed()).map { options[it].first to forecasts[it].strength },
            before = old?.let { forecasts[it] },
            after = old?.takeUnless { isFixed }?.let { forecasts[new] },
            isKept = isKept,
            rank = ranks[best],
            raised = members.map { it.servant }.filter { it in raised && !isFixed },
        )
    }

    /** These servants with their Craft Essences as they are today. `null` if the account does not have them all. */
    private fun DeckRoster.same(party: List<PartyMember>): Deck? {
        val left = craftEssences.toMutableList()
        val ces = party.map { member ->
            member.craftEssence?.let { number ->
                val ce = left.firstOrNull { it.number == number && it.full == member.isFull } ?: return null
                left.remove(ce)
                ce
            }
        }
        val members = party.map { member -> servants.firstOrNull { it.number == member.servant } ?: return null }

        return Deck(members, ces)
    }

    private fun Deck.isSame(other: Deck?) = other != null && members == other.members && ces == other.ces

    private fun Deck.with(friend: DeckServant) = Deck(
        members.take(FRIEND_PLACE) + friend + members.drop(FRIEND_PLACE),
        ces.take(FRIEND_PLACE) + null + ces.drop(FRIEND_PLACE),
    )
}

/** In the front line, from 0. The model rates every place in it the same. */
private const val FRIEND_PLACE = 2

/** How much weaker the party may be with somebody who was just raised */
private const val RAISED_LEAD = .01f

/** One in the front line is more than all in the reserve. */
private const val FRONT_USE = 10L

/** How much less likely to win the party of the game may be if it stays, and how much weaker. `harness/story_party.py` says why. */
private const val KEEP_WITHIN = .1
private const val KEEP_WITHIN_STRENGTH = .05

/**
 * How much weaker a supporter may be than the best friend and still go first. Laplace has played 41 free quests with both, each
 * for an account with many servants and for one with a single good one. Up to here the best friend won 97% and the supporter
 * 96%, in as many turns. With 4 to 6 points less, it was 97% and 77% for the second account.
 */
private const val SUPPORTER_LEAD = .02f

/** The level that most friends have */
private const val WISH_LEVEL = 90

/** How many are rated with every party, after all of them with one. This finds the same best one. */
private const val WISHES = 20
private const val WISHES_FOR_TABS = 15

/** `harness/story_party.py` says how this and the number of looks were chosen. */
private const val NEAR_WISH = .01
