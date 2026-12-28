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
import io.github.fate_grand_automata.scripts.fgagent.PartyNews
import io.github.fate_grand_automata.scripts.fgagent.PartyTooSmallException
import io.github.fate_grand_automata.scripts.fgagent.QuestNotes
import io.github.fate_grand_automata.scripts.fgagent.QuestRowReader
import io.github.fate_grand_automata.scripts.fgagent.RunButton
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.fgagent.StoryBattle
import io.github.fate_grand_automata.scripts.fgagent.SupporterChooser
import io.github.fate_grand_automata.scripts.fgagent.account.Account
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
import io.github.fate_grand_automata.scripts.prefs.PartyPick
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
 * That is for [PartyPick.Ai]. With the others the party stays as it is, and only the friend is chosen for it. So it is with a battle
 * that nothing is known about: then the party goes that was put in last. The support list comes before the party, so a party that
 * nobody has seen yet is looked at first, see [isUnseen]. Who can go to a battle with rules is up to the game.
 *
 * This is a port of `_note_quest`, `_plan_party` and `_put_party` in `harness/navigator.py` in FGAgent, which always lets the
 * party model choose.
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
    private val button: RunButton,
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

    private val check = PartyCheck(
        look = {
            val picture = hud.screenshot()

            PartyCheck.Seen(shown.read(picture), finder.partyScreen.supportPlace(picture, centerX = picture.width))
        },
        wait = { 1.seconds.wait() },
        ::log,
    )

    private val supporters by lazy { Supporters(decks.deckBook) }

    /**
     * What a party can be chosen for
     *
     * @param isLimited whether there are rules for who can go there
     * @param fixed the party that goes whoever would be better, so that only the friend can be chosen. `null` if it can be changed
     */
    private class Target(
        val battle: DeckStoryBattle,
        val quest: DeckQuest,
        val isStory: Boolean,
        val isLimited: Boolean,
        val fixed: List<PartyMember>? = null,
    ) {
        val isFixed get() = fixed != null

        fun with(party: List<PartyMember>) = Target(battle, quest, isStory, isLimited, party)
    }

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

    /** Whether this run has opened the quest itself. Then the party screen is certain to come after the support list. */
    private var isOpened = false

    /** Whether the game starts the last quest again, without its party screen */
    private var isAgain = false

    /** Whether the party of the battle that is about to start is no business of ours any more: it is ready, or the game's own */
    private var isDone = false

    /** What was seen of the parties in this run, by their number. `null` stands for the one that the game shows. */
    private val seen = mutableMapOf<Int?, SeenParty>()

    /** The own servants who are certain to be in the party of the last battle. `null` if somebody else has chosen them */
    private var inGame: List<PartyMember>? = null

    /** The battle that was started last, as far as the quest list said. If it isn't certain which one, that is the hardest. */
    var started: StoryBattle? = null
        private set

    /** Who was in the support list the last time. Most of them are there the next time as well. */
    internal var friends = emptyList<StoryFriend>()

    /** Battles that were lost in this run */
    private val lost = mutableSetOf<String>()

    /** The lists of servants look different on the other servers. */
    val isOn get() = prefs.gameServer is GameServer.Kr

    private val pick get() = prefs.parties[prefs.scriptMode]

    /** Whether the party model may change the party */
    val isChosen get() = isOn && pick == PartyPick.Ai

    /** Which party goes as it is, if none is chosen for the battle. `null` = the one that the game shows */
    private val ownNumber
        get() = when (val pick = pick) {
            PartyPick.Ai -> prefs.recommendedParty.takeIf { accounts.account().storyParty.isNotEmpty() }
            PartyPick.Shown -> null
            is PartyPick.Own -> pick.number
        }

    /** What is known about it, maybe from an earlier run. The party screen tells whether it is still the same. */
    private fun known(number: Int?) = seen[number] ?: accounts.account().run {
        ownParties[number] ?: storyParty.takeIf { number == prefs.recommendedParty && it.isNotEmpty() }
            ?.let(SeenParty::put)
    }

    /**
     * @param at where to tap for the next quest in the quest list, which is on the [screen]
     * @return `false` if its name can't be read, or not yet
     */
    fun note(screen: Pixels, at: Location): Boolean {
        if (!isOn) return true

        isOpened = true
        isAgain = false
        isDone = false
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
        isOpened = true
        isAgain = false
        isDone = false
        quest = null
        other = battles.map { Target(it, decks.sideQuests.quest(it), isStory = false, isLimited = it.restricted) }
            .maxByOrNull { target -> target.quest.enemies.sumOf { it.totalHp } }
        last = other
        if (battles.isEmpty()) log("Nothing is known about the enemies of this quest, so no party is chosen for it")
    }

    /** The game starts the quest of the last battle again. It does not show the party then. */
    fun noteAgain() {
        isAgain = true
        other = last?.with(inGame.orEmpty())
    }

    /** The game has put together a party of its own, for a quest that has rules for it. That one stays. */
    fun leaveToGame() {
        choice = null
        isDone = true
    }

    /**
     * The party of the game stays if it is about as good as the best one. After a servant has become stronger it has to be nearly
     * as good, or somebody who was raised could be left out. Where it has lost, the best one goes.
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

    /**
     * Whether the party goes as it is, but nobody has seen it yet. The support list comes before it, so somebody has to be picked only
     * to look at the party, before the right friend can be chosen for it. On a support list that was there already, it could be that the
     * battle starts right after that. So nobody is picked only for a look there, and the party screen says whether to go back.
     */
    fun isUnseen(): Boolean {
        isDone = false
        if (!isOn || isAgain || !isOpened) return false
        val target = target()
        if (target != null && (target.isLimited || isChosen)) return false

        return known(ownNumber) == null
    }

    /** @return `null` if nothing is known that helps to choose, so that the strongest friend has to go */
    fun chooser(): FriendChooser? {
        choice = null
        isDone = false
        val target = target()
        if (target?.isLimited == true) {
            // Nobody knows either whom the game will take
            log("${target.battle.title} only allows certain servants, so the party of the game goes")
            return null
        }

        if (target != null && (target.isFixed || isChosen)) chooser(target)?.let { return it }
        // Without its party screen, it is the party of the last battle
        val party = if (isOn && !isAgain) known(ownNumber) else null
        if (target?.isFixed == false && party?.isComplete == true) {
            if (party.front < FRONT_LINE) {
                chooser(target.with(party.members))?.let { return it }
            } else {
                // This order is what the player wants, but the model only knows friends who fight from the first turn on
                logOnce("The support is in the reserve of the party, so nobody knows how likely it is to win")
            }
        }

        return supporterChooser(party)
    }

    private fun chooser(target: Target): FriendChooser? {
        val limit = accounts.account().partyLimit
        val wishes = tryFor(target) { wishes(target, limit) } ?: return null
        log("Next battle: ${target.battle.title} (${target.battle.key})")
        log(wishes.text(::nameOf))

        return object : FriendChooser {
            override fun tabs(good: List<SupportClass>) = listOf(SupportClass.All) + wishes.tabs(good)

            override fun chooseAtOnce(friends: List<StoryFriend>) = tryFor(target) { planWith(friends) }
                ?.takeIf(wishes::isNear)
                ?.let {
                    log("Found somebody as good as that")
                    use(target, it)
                }

            override fun choose(friends: List<StoryFriend>) =
                tryFor(target) { planWith(friends) }?.let { use(target, it) }

            private fun planWith(friends: List<StoryFriend>): StoryParty {
                this@StoryParties.friends = friends

                return plan(target, friends, limit)
            }

            override fun forget() {
                log("The friend who was chosen is not in the list any more, so the party of before goes")
                choice = null
            }
        }
    }

    /** For a battle that nothing better is known for. `null` if there is nobody strong in the [party]. */
    private fun supporterChooser(party: SeenParty?): FriendChooser? {
        val levels = accounts.account().servants.associate { it.number to it.level }
        val front = party?.run { members.take(front).map { it.servant } }
            ?: files.lastParty()?.party?.take(FRONT_LINE)?.mapNotNull { files.tables.find(it)?.collectionNo }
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
            logOnce("No party can be chosen before the account was read")
            return null
        }

        return target
    }

    private fun target(battle: StoryBattle): Target? {
        val known = decks.deckStories.battle(battle.key)
        if (known == null) logOnce("$battle is not known well enough to choose a party for it")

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
        plan(
            roster(),
            target.quest,
            friends,
            limitFor(target, limit),
            keep,
            isFixed = target.isFixed,
            raised = accounts.account().raised,
        )
    }

    /**
     * Whether Sheba would send this servant into the front line of a battle, together with friends like the last ones, and with
     * everybody who was raised before and still waits for that.
     *
     * @param account as it would be then
     */
    fun wouldFight(servant: Int, battle: DeckStoryBattle, account: Account): Boolean {
        if (friends.isEmpty()) return true
        val roster = DeckRoster.of(account, decks.deckBook)
        val quest = decks.deckStories.quest(battle)
        val raised = account.raised + servant
        val now = if (battle.key in lost) emptyList() else account.storyParty
        val limit = account.partyLimit?.let(::costLimit)

        return try {
            decks.openDeckNet().use {
                val planner = StoryPlanner(decks.deckBook, it)
                fun front(raised: Set<Int>) = planner.plan(roster, quest, friends, limit, now, raised = raised)
                    .members.take(FRONT_LINE - 1).map { it.servant }.filter { it in raised }
                val front = front(raised)

                servant in front && front.size > front(raised - servant).size
            }
        } catch (_: IllegalArgumentException) {
            // Then nobody knows
            true
        }
    }

    /** @throws IllegalArgumentException if there is no party for this battle */
    private fun wishes(target: Target, limit: Int?) = withPlanner(target) {
        val servants = decks.deckBook.servants(rarity = 5).filter { it in accounts.catalog.servants }
        val keep = partyToKeep(target)

        wishes(roster(), target.quest, servants, limitFor(target, limit), keep, isFixed = target.isFixed)
    }

    private fun <T> withPlanner(target: Target, choose: StoryPlanner.() -> T) = decks.openDeckNet().use {
        val first = if (target.isStory) emptySet() else supporters.numbers

        if (accounts.account().isPartyOutdated) {
            StoryPlanner(decks.deckBook, it, KEEP_OUTDATED_WITHIN, KEEP_OUTDATED_WITHIN, first).choose()
        } else {
            StoryPlanner(decks.deckBook, it, supporters = first).choose()
        }
    }

    private fun roster() = DeckRoster.of(accounts.account(), decks.deckBook)

    private fun partyToKeep(target: Target) = target.fixed
        ?: if (target.battle.key in lost) emptyList() else accounts.account().storyParty

    /** A party that has started already does not cost too much. */
    private fun limitFor(target: Target, limit: Int?) = limit?.takeUnless { target.isFixed }?.let(::costLimit)

    /** What a party may cost, and what the servants and Craft Essences do */
    fun costLimit(limit: Int) = DeckLimit(limit) { servant, ce -> costs.of(servant.number, ce?.number) }

    // -- into the game ----------------------------------------------------------------------------

    /**
     * Brings the right party to the party screen before the battle.
     *
     * @param canGoBack whether there is a way back to the support list
     * @return whether to go back there, as the friend was chosen without knowing the party. Nothing else has happened then.
     * @throws ScreenLostException if the game shows something else afterwards, or doesn't show the party that the player has picked
     */
    fun put(canGoBack: Boolean = false): Boolean {
        inGame = null
        if (isOn && !isDone) {
            val chosen = choice?.takeUnless { it.target.isFixed }
            when {
                chosen != null -> put(chosen.target, chosen.party)
                target()?.isLimited == true -> showLimited()
                look(canGoBack) -> return true
            }
        }
        isDone = true
        isOpened = false
        // The next battle is another one
        started = quest?.hardest
        quest = null
        other = null
        choice = null

        return false
    }

    /** The game may not let these go, and its party screen can look different. */
    private fun showLimited() {
        val number = (pick as? PartyPick.Own)?.number ?: return
        try {
            walk.show(number)
        } catch (e: ScreenLostException) {
            log("This battle only allows certain servants, so the party of the game goes: ${e.message}")
        }
    }

    /**
     * Shows the party that goes as it is, and looks who is in it.
     *
     * @return whether the friend has to be chosen again, for the party that is really there
     * @throws PartyTooSmallException if it can't start a quest
     */
    private fun look(canGoBack: Boolean): Boolean {
        val number = ownNumber
        val before = known(number)
        tell(if (before == null) PartyNews.Looking(number) else PartyNews.Fixed(number, choice?.party?.forecast?.win))
        if (number != null) show(number)

        val name = number?.let { "Party $it" } ?: "The party of the game"
        val members = before?.members.orEmpty()
        // `null` if it is the same as before, or if nothing can be seen
        val there = if (before?.isComplete == true) check.insteadOf(members, members) else check.settled()
        val now = there?.run { support?.let { party.seen(it, accounts.account(), members) } }
        // Somebody who isn't recognised this time is no news
        val isSame = before != null &&
            (now == null || now == before || (!now.isComplete && members.containsAll(now.members)))
        val party = if (isSame) before else now ?: SeenParty.UNKNOWN
        if (party.isComplete) {
            if (party.front < FRONT_LINE - 1) throw PartyTooSmallException(number)
            inGame = party.members
        }
        if (isSame) {
            log("$name goes as it is")
            return false
        }
        seen[number] = party
        if (number != null) accounts.setOwnParty(number, party)
        log(
            "$name was seen: ${party.members.joinToString { nameOf(it.servant) }}" +
                if (party.isComplete) "" else ", and somebody who is not known",
        )
        if (canGoBack) choice = null

        return canGoBack
    }

    private fun show(number: Int) = try {
        walk.show(number)
    } catch (e: ScreenLostException) {
        // Nobody has asked for this one. But a party that the player has picked is not replaced by another one.
        if (pick is PartyPick.Own) throw e
        log("The party of the game goes: ${e.message}")
    }

    private fun tell(news: PartyNews) {
        button.status = button.status?.copy(party = news)
    }

    private fun put(target: Target, chosen: StoryParty) {
        var plan = chosen
        val party = prefs.recommendedParty
        tell(plan.news(party))
        var before: Int? = null
        try {
            before = walk.number()
            walk.show(party)
            walk.bringSupportToFront(party)
            val account = accounts.account()
            val known = account.storyParty
            var keep = partyToKeep(target)
            val there = check.insteadOf(plan.members, known)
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
                    tell(new.news(party))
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
        accounts.setStoryParty(prefs.recommendedParty, members)
        seen[prefs.recommendedParty] = SeenParty.put(members)
        inGame = members
        chooseMysticCode()
    }

    /**
     * Puts on the best Mystic Code that the account has. The party is right already, so if this doesn't work, it goes with the one
     * that it has.
     */
    private fun chooseMysticCode() {
        if (!prefs.storyMysticCodes) return
        var isTouched = false
        val wear = { key: String ->
            isTouched = true
            scanner.equipment.wear(key)
        }
        try {
            MysticCodeChoice(accounts, wear, ::log).wearBest(finder.mysticCode(hud.screenshot()))
            // It takes seconds to be sure that there is nothing to save
            if (isTouched) walk.save(prefs.recommendedParty)
        } catch (e: ScreenLostException) {
            log("The Mystic Code was not changed: ${e.message}")
        }
    }

    private fun StoryParty.news(number: Int) = if (isKept) {
        PartyNews.Kept(number, forecast.win)
    } else {
        PartyNews.Changed(number, before?.win, forecast.win)
    }

    /** The one from before goes, if the party screen is still there. */
    private fun keep(party: Int, reason: Exception) {
        log("The chosen party was not put in, so the one of before goes: ${reason.message}")
        walk.show(party)
        tell(PartyNews.Fixed(party, win = null))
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

    private val said = mutableSetOf<String>()

    /** What is found out again and again on the way to one battle */
    private fun logOnce(text: String) {
        if (said.add(text)) log(text)
    }

    private fun log(text: String) = messages.log(ScriptLog.FgAgent(text))

    private companion object {
        const val FRONT_LINE = 3

        /** To change the party takes most of a minute, so not even somebody who was just raised gets in for less than a point. */
        const val KEEP_OUTDATED_WITHIN = .01
    }
}
