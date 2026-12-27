package io.github.fate_grand_automata.scripts.fgagent.party

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.Images
import io.github.fate_grand_automata.scripts.ScriptLog
import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.fgagent.AiFiles
import io.github.fate_grand_automata.scripts.fgagent.FriendChooser
import io.github.fate_grand_automata.scripts.fgagent.NextQuest
import io.github.fate_grand_automata.scripts.fgagent.PartyCards
import io.github.fate_grand_automata.scripts.fgagent.PartyFinder
import io.github.fate_grand_automata.scripts.fgagent.QuestNotes
import io.github.fate_grand_automata.scripts.fgagent.QuestRowReader
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.fgagent.StoryBattle
import io.github.fate_grand_automata.scripts.fgagent.SupporterChooser
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.github.fate_grand_automata.scripts.fgagent.account.AccountScanner
import io.github.fate_grand_automata.scripts.fgagent.account.LiveMenuScreen
import io.github.fate_grand_automata.scripts.fgagent.account.pixels
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckFiles
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckGrowth
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckLimit
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckQuest
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckRoster
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckStoryBattle
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryParty
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryPlanner
import io.github.fate_grand_automata.scripts.fgagent.decks.Supporters
import io.github.fate_grand_automata.scripts.modules.BattleHudReader
import io.github.lib_automata.Location
import io.github.lib_automata.Pixels
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/**
 * The party for the next battle: which battle of the story comes is read from the quest list, and [QuestNotes] tells which one of
 * another quest. The party model chooses a friend and the own servants for it, and those are put into one party of the game before
 * the battle starts.
 *
 * If any of this isn't possible, the party that the game shows goes, with a supporter if it has somebody strong. This is a
 * port of `_note_quest`, `_plan_party` and `_put_party` in `harness/navigator.py` in FGAgent.
 */
@ScriptScope
class StoryParties @Inject constructor(
    api: IFgoAutomataApi,
    private val hud: BattleHudReader,
    private val screen: LiveMenuScreen,
    private val accounts: AccountFiles,
    private val files: AiFiles,
    private val decks: DeckFiles,
    private val scanner: AccountScanner,
    private val finder: PartyFinder,
    private val shown: ShownPartyReader,
) : IFgoAutomataApi by api {
    private val quests by lazy { QuestRowReader(files.questLetters, files.storyBattles) }
    private val costs by lazy { PartyCosts(accounts.catalog) }
    private val walk by lazy {
        val battleParty = LiveBattlePartyReader(
            listOf(Images.StartQuest, Images.StartQuestSmall, Images.StartBattle).map { images[it].pixels() },
            finder.partyScreen,
        )
        val readers = PartyReaders.of(scanner.readers, images.loadPictures("item_digits").pixels(), battleParty, shown)

        PartyWalk(screen, readers, costs, ::log)
    }

    private val supporters by lazy { Supporters(decks.deckBook) }

    /**
     * What a party can be chosen for
     *
     * @param isLimited whether there are rules for who can go there
     * @param isFixed whether the game starts it with the party of the last battle, so that only the friend can be chosen
     */
    private class Target(
        val battle: DeckStoryBattle,
        val quest: DeckQuest,
        val isStory: Boolean,
        val isLimited: Boolean,
        val isFixed: Boolean = false,
    )

    private class Choice(val target: Target, val party: StoryParty)

    /** What the quest list said last. `null` if that isn't a quest of the story. */
    private var quest: NextQuest? = null

    /** The same for another quest. If it isn't certain which of its battles comes, that is the hardest. */
    private var other: Target? = null

    /** The one that was started last, which the game may offer again */
    private var last: Target? = null

    /** Of the quest that was read from the quest list. `null` if that isn't one of those that are known. */
    var place: StoryBattle.Place? = null
        private set

    /** For the battle that is about to start */
    private var choice: Choice? = null

    /** The own servants who are certain to be in the party of the last battle. `null` if somebody else has chosen them */
    private var inGame: List<PartyMember>? = null

    /** The battle that was started last, as far as the quest list said. If it isn't certain which one, that is the hardest. */
    var started: StoryBattle? = null
        private set

    /** Battles that were lost in this run */
    private val lost = mutableSetOf<String>()

    /** The lists of servants look different on the other servers. */
    val isOn get() = prefs.storyParties && prefs.gameServer is GameServer.Kr

    /**
     * @param at where to tap for the next quest in the quest list, which is on the [screen]
     * @return `false` if its name can't be read, or not yet
     */
    fun note(screen: Pixels, at: Location): Boolean {
        if (!isOn) return true

        other = null
        last = null
        quest = quests.read(screen, at)
        quest?.let {
            place = it.place
            log("Next quest: $it")
        }

        return quest != null
    }

    /** @param battles that can come next in a quest outside the story. Empty if nothing is known about it */
    fun note(battles: List<DeckStoryBattle>) {
        quest = null
        other = battles.map { Target(it, decks.sideQuests.quest(it), isStory = false, isLimited = it.restricted) }
            .maxByOrNull { target -> target.quest.enemies.sumOf { it.totalHp } }
        last = other
        if (battles.isEmpty()) log("Nothing is known about the enemies of this quest, so no party is chosen for it")
    }

    /** The game starts the quest of the last battle again. It does not show the party then. */
    fun noteAgain() {
        other = last?.run { Target(battle, quest, isStory, isLimited, isFixed = true) }
    }

    /** The game has put together a party of its own, for a quest that has rules for it. That one stays. */
    fun leaveToGame() {
        choice = null
    }

    /**
     * The party of the game stays if it is about as good as the best one. Not after a servant has become stronger, or where it
     * has lost: there the best one goes, or somebody who was raised could be left out.
     */
    fun onLost(battle: String) {
        lost += battle
    }

    /** What was read is about a battle that is over */
    fun forgetPlace() {
        place = null
    }

    /** After [note] has failed for good */
    fun warnOfUnknown() {
        place = null
        log("The next quest is not one of those that are known, so no party is chosen for it")
    }

    // -- choosing ---------------------------------------------------------------------------------

    /** @return `null` if nothing is known that helps to choose, so that the strongest friend has to go */
    fun chooser(): FriendChooser? {
        choice = null
        val target = target()
        if (target?.isLimited == true) {
            // Nobody knows either whom the game will take
            log("${target.battle.title} only allows certain servants, so the party of the game goes")
            return null
        }

        return target?.let(::chooser) ?: supporterChooser()
    }

    private fun chooser(target: Target): FriendChooser? {
        val limit = accounts.account().partyLimit
        val wishes = tryFor(target) { wishes(target, limit) } ?: return null
        log("Next battle: ${target.battle.title} (${target.battle.key})")
        log(wishes.text(::nameOf))

        return object : FriendChooser {
            override fun tabs(good: List<SupportClass>) = listOf(SupportClass.All) + wishes.tabs(good)

            override fun chooseAtOnce(friends: List<StoryFriend>) = tryFor(target) { plan(target, friends, limit) }
                ?.takeIf(wishes::isNear)
                ?.let {
                    log("Found somebody as good as that")
                    use(target, it)
                }

            override fun choose(friends: List<StoryFriend>) =
                tryFor(target) { plan(target, friends, limit) }?.let { use(target, it) }

            override fun forget() {
                log("The friend who was chosen is not in the list any more, so the party of the game goes")
                choice = null
            }
        }
    }

    /** For a battle that no party can be chosen for. `null` if there is nobody strong in the party of the game. */
    private fun supporterChooser(): FriendChooser? {
        val levels = accounts.account().servants.associate { it.number to it.level }
        val front = files.lastParty()?.party?.take(FRONT_LINE)?.mapNotNull { files.tables.find(it)?.collectionNo }
            ?: accounts.account().storyParty.take(FRONT_LINE - 1).map { it.servant }
        val leader = (front - supporters.numbers)
            .filter { (levels[it] ?: 0) >= SupporterChooser.RAISED }
            .mapNotNull { decks.deckBook.servant(it, DeckGrowth(levels.getValue(it))) }
            .filter { it.np.deals }
            .maxByOrNull { it.atk } ?: return null
        val names = supporters.of(leader.np.card).take(3).joinToString(transform = ::nameOf)
        log("Looking for a supporter for the ${leader.np.card} Noble Phantasm of ${nameOf(leader.number)}: $names")

        return SupporterChooser(leader.np.card, supporters)
    }

    private fun use(target: Target, party: StoryParty): StoryFriend {
        choice = Choice(target, party)
        party.reasons(::nameOf).forEach(::log)

        return party.friend
    }

    private fun nameOf(servant: Int) = accounts.catalog.servants[servant]?.name ?: "No.$servant"

    private fun <T> tryFor(target: Target, choose: () -> T) = try {
        choose()
    } catch (e: IllegalArgumentException) {
        log("No party was chosen for ${target.battle.title}: ${e.message}")
        null
    }

    /** What to be ready for */
    private fun target(): Target? {
        if (!isOn) return null
        val target = other ?: quest?.hardest?.let(::target) ?: return null
        if (accounts.account().servants.isEmpty()) {
            log("No party can be chosen before the account was read")
            return null
        }

        return target
    }

    private fun target(battle: StoryBattle): Target? {
        val known = decks.deckStories.battle(battle.key)
        if (known == null) log("$battle is not known well enough to choose a party for it")

        return known?.let { Target(it, decks.deckStories.quest(it), isStory = true, isLimited = battle.limited) }
    }

    /** The one to be ready for. If it isn't certain which one comes, that is the hardest. */
    private val NextQuest.hardest get() = battles.maxByOrNull { it.totalHp }

    private val StoryBattle.totalHp
        get() = waves.sumOf { wave -> (wave.front.values + wave.reserve).sumOf { it.maxHp + it.breakBars.sum() } }

    /** @throws IllegalArgumentException if there is no such party */
    private fun plan(
        target: Target,
        friends: List<StoryFriend>,
        limit: Int?,
        keep: List<PartyMember> = partyToKeep(target),
    ) = withPlanner(target) {
        plan(roster(), target.quest, friends, limitFor(target, limit), keep, isFixed = target.isFixed)
    }

    /** @throws IllegalArgumentException if there is no party for this battle */
    private fun wishes(target: Target, limit: Int?) = withPlanner(target) {
        val servants = decks.deckBook.servants(rarity = 5).filter { it in accounts.catalog.servants }
        val keep = partyToKeep(target)

        wishes(roster(), target.quest, servants, limitFor(target, limit), keep, isFixed = target.isFixed)
    }

    private fun <T> withPlanner(target: Target, choose: StoryPlanner.() -> T) = decks.openDeckNet().use {
        val first = if (target.isStory) emptySet() else supporters.numbers

        StoryPlanner(decks.deckBook, it, supporters = first).choose()
    }

    private fun roster() = DeckRoster.of(accounts.account(), decks.deckBook)

    private fun partyToKeep(target: Target) = if (target.isFixed) {
        inGame.orEmpty()
    } else {
        accounts.account().run { if (target.battle.key in lost || isPartyOutdated) emptyList() else storyParty }
    }

    /** A party that has started already does not cost too much. */
    private fun limitFor(target: Target, limit: Int?) = limit?.takeUnless { target.isFixed }?.let(::costLimit)

    /** What a party may cost, and what the servants and Craft Essences do */
    fun costLimit(limit: Int) = DeckLimit(limit) { servant, ce -> costs.of(servant.number, ce?.number) }

    // -- into the game ----------------------------------------------------------------------------

    /**
     * Puts the chosen party into the game, on the party screen before the battle.
     *
     * @throws ScreenLostException if the game shows something else afterwards
     */
    fun put() {
        // The next battle is another one
        started = quest?.hardest
        quest = null
        other = null
        inGame = null
        val (target, chosen) = choice?.run { target to party } ?: return
        var plan = chosen
        choice = null
        val party = prefs.recommendedParty
        var before: Int? = null
        try {
            before = walk.number()
            walk.show(party)
            val account = accounts.account()
            val known = account.storyParty
            var keep = partyToKeep(target)
            val there = insteadOf(plan, known)
            if (there == null) {
                log("Party $party is the right one already")
                hasPut(plan.members)
                return
            }
            // Only what is in the game is a reason not to change it, whatever was put in before
            val changed = there.support?.takeIf {
                target.battle.key !in lost
            }?.let { there.party.changedFrom(known, it, account) }
            if (changed != null && (changed.isNotEmpty() || plan.isKept)) {
                log("Somebody has changed party $party, so that one counts as the party of now")
                keep = changed
                val new = tryFor(target) { plan(target, listOf(plan.friend), account.partyLimit, changed) }
                if (new != null) {
                    log(new.reasons(::nameOf).last())
                    if (new.isKept) {
                        hasPut(new.members)
                        return
                    }
                    plan = new
                }
            }
            log("Putting the chosen party into party $party: ${plan.members.joinToString { "No.${it.servant}" }}")
            var put = plan.members
            walk.putHere(party, known) { limit -> members(target, plan, limit, keep).also { put = it } }
            hasPut(put)
        } catch (e: PartyException) {
            keep(before ?: party, e)
        } catch (e: ScreenLostException) {
            keep(before ?: party, e)
        }
    }

    private fun hasPut(members: List<PartyMember>) {
        accounts.setStoryParty(members)
        inGame = members
    }

    /** The one from before goes, if the party screen is still there. */
    private fun keep(party: Int, reason: Exception) {
        log("The chosen party was not put in, so the one of before goes: ${reason.message}")
        walk.show(party)
    }

    /** @param limit what the game allows. It grows with the level of the Master */
    private fun members(target: Target, plan: StoryParty, limit: Int, keep: List<PartyMember>): List<PartyMember> {
        if (limit == accounts.account().partyLimit) return plan.members
        accounts.setPartyLimit(limit)

        return try {
            plan(target, listOf(plan.friend), limit, keep).members
        } catch (_: IllegalArgumentException) {
            throw PartyException(PartyProblem.TooExpensive)
        }
    }

    /** @param support its place, `null` if that isn't clear */
    private class Seen(val party: ShownParty, val support: Int?)

    /**
     * What is on the screen instead of the party of the plan, `null` if it has the same servants and Craft Essences. If it seems
     * to be another one, the pictures may still be loading: a second look costs much less than to put somebody in again.
     */
    private fun insteadOf(plan: StoryParty, known: List<PartyMember>): Seen? {
        var seen: Seen? = null
        repeat(LOOKS) { look ->
            if (look > 0) 1.seconds.wait()
            val picture = hud.screenshot()
            val now = Seen(shown.read(picture), finder.partyScreen.supportPlace(picture, centerX = picture.width))
            if (now.support != null && plan.members.areIn(now.party, now.support, known)) return null
            seen = now
        }

        return seen
    }

    private fun log(text: String) = messages.log(ScriptLog.FgAgent(text))

    private companion object {
        const val LOOKS = 3
        const val FRONT_LINE = 3
    }
}
