package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.hud.toHsv
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An interlude or a Rank Up Quest that can be started now.
 *
 * @param y the upper end of its row
 * @param name what is written on it
 */
class ServantQuest(val y: Int, val name: Look, val row: QuestRow)

/**
 * Reads the lists of the interludes and the Rank Up Quests, and the interludes among the quests of a place on a map. All of them
 * have a brown row. Those that are not open yet are in the list too, but darker.
 */
object ServantQuestReader {
    /** The open ones whose row is in view, from the top */
    fun read(picture: MenuPicture): List<ServantQuest> = tops(picture).map { top ->
        val left = NAME_X + picture.stage.shift(Side.Right)

        ServantQuest(
            top,
            Look(picture.crop(left, top + NAME_Y, NAME_WIDTH, NAME_HEIGHT)),
            QuestRow(picture, left, top + NAME_Y),
        )
    }

    /** The upper ends of the rows. Behind the name, the row has its plain colour, and letters leave gaps in it. */
    private fun tops(picture: MenuPicture): List<Int> {
        val screen = picture.screen
        val shift = picture.stage.shift(Side.Right)
        val columns = ((PLAIN.first + shift) * picture.scale).toInt()..((PLAIN.last + shift) * picture.scale).toInt()
        val parts = mutableListOf<IntRange>()
        for (y in 0 until screen.height) {
            val plain = columns.count { x ->
                val (h, s, v) = toHsv(screen[x, y, 0], screen[x, y, 1], screen[x, y, 2])
                h in HUES && s >= MIN_SATURATION && v >= MIN_VALUE
            }
            if (plain < MIN_PLAIN * columns.count()) continue
            val last = parts.lastOrNull()
            if (last != null && y - last.last - 1 < MAX_GAP * picture.scale) {
                parts[parts.lastIndex] = last.first..y
            } else {
                parts += y..y
            }
        }

        return parts.filter { (it.last - it.first + 1) / picture.scale in HEIGHT }
            .map { (it.first / picture.scale).toInt() }
            .filter { it in VIEW }
    }

    private val PLAIN = 1400..1659
    private val HUES = 8..23
    private const val MIN_SATURATION = 120

    /** Open rows have 155 and more, the others up to 110. */
    private const val MIN_VALUE = 128
    private const val MIN_PLAIN = 0.5
    private const val MAX_GAP = 25

    /** Of the part with the name. It is higher in rows that only lead to a map. */
    private val HEIGHT = 85.0..205.0

    /** Where a row may start: its name must not be under the title bar, nor its middle under the MENU button. */
    private val VIEW = 152..850

    // From the upper end of the row
    private const val NAME_X = 1160
    private const val NAME_Y = 18
    private const val NAME_WIDTH = 420
    private const val NAME_HEIGHT = 51
}

/**
 * Finds interludes and Rank Up Quests in the Chaldea Gate and opens them. Only those that the game lists as open can be chosen.
 *
 * Tapping one of them does one of three things. Its support screen opens. Or the game asks whether to start it, as the party
 * is chosen after a scene. Or it leads to a place on the map of a chapter, where the interlude is one of the quests.
 *
 * @param isOpen whether the quest was opened: one of the screens that only come after that is there
 */
class InterludeWalk(
    screen: MenuScreen,
    menus: MenuFinder,
    private val log: (String) -> Unit,
    private val isOpen: () -> Boolean,
) : MenuWalk(screen, menus) {
    private enum class QuestList(val entry: MenuMark, val title: MenuMark) {
        Interludes(MenuMark.EntryInterludes, MenuMark.TitleInterludes),
        RankUps(MenuMark.EntryRankUps, MenuMark.TitleRankUps),
    }

    private enum class Opened { Quest, Place, Nothing }

    /** Lists where nothing is left for us */
    private val done = mutableSetOf<QuestList>()

    /** Quests that are not opened again */
    private val left = mutableListOf<Look>()

    /** Most quests have several battles, and stay in the list until the last one is won. */
    private class Try(val name: Look, var times: Int = 0)

    private val tries = mutableListOf<Try>()

    /** The one that was opened last */
    private var quest: Look? = null

    /** The row where it was tapped last, which says which one it is */
    var row: QuestRow? = null
        private set

    /** Whether nothing was looked for in the list since it was opened from the Chaldea Gate */
    private var isJustOpened = false

    /** How many quests were left out */
    val leftOut get() = left.size

    /** Leaves out the quest that was opened last. */
    fun leaveOut() {
        quest?.let { left += it }
        quest = null
    }

    /** Opens the next one, from any menu. @return `false` if there is none left */
    fun open(): Boolean {
        if (openNextBattle()) return true
        for (list in QuestList.entries - done) {
            if (openList(list)) {
                while (true) {
                    val quest = find(list) ?: break
                    if (open(quest, list)) return true
                    log("It did not open, so it is left out")
                    leaveOut()
                    // It may have led to a map
                    openList(list)
                }
            }
            log("Nothing is left in this list: $list")
            done += list
        }

        return false
    }

    /** The place on a map where the last battle was can already show the next one of the same quest. */
    private fun openNextBattle(): Boolean {
        val last = quest ?: return false
        if (here() != MenuMark.ToInterludes) return false
        val next = steadyQuests().firstOrNull { it.name.isLike(last) } ?: return false
        if (!mayTry(last)) return false
        log("The next battle of the quest is here too")

        return tap(next, canLeadOn = false) == Opened.Quest
    }

    /** It fades in after a battle. `null` if it is none of the screens on the way */
    private fun here() = steady { picture -> HERE.firstOrNull { picture.shows(it) } }

    /**
     * After a quest, the game is in its list again, or at a place on a map with a button that leads there. The way from the Terminal
     * takes much longer, so that is only for all other screens.
     *
     * @return `false` if the Chaldea Gate has no such list
     */
    private fun openList(list: QuestList): Boolean {
        for (step in 0 until MAX_BACK) {
            when (here()) {
                list.title -> return true
                MenuMark.TitleGate -> return openFromGate(list)
                MenuMark.ToInterludes -> leave(TO_INTERLUDES)
                MenuMark.TitleInterludes, MenuMark.TitleRankUps -> leave(CLOSE)
                else -> break
            }
        }

        log("To the Chaldea Gate, over the Terminal")
        toMenu(MenuMark.TitleTerminal, TERMINAL)
        log("At the Terminal")
        toTop()
        openEntry(MenuMark.EntryGate, MenuMark.TitleTerminal)
        waitFor(MenuMark.TitleGate)

        return openFromGate(list)
    }

    private fun leave(button: Point) {
        tap(button)
        screen.wait(1.seconds)
    }

    private fun openFromGate(list: QuestList): Boolean {
        toTop()
        // Events and Mystic Codes can have many quests above it
        repeat(MAX_GATE_PAGES) {
            waitFor(MenuMark.TitleGate)
            menus.find(shot(), list.entry)?.let {
                screen.tap(it.x, it.y)
                screen.wait(AFTER_TAP)
                waitFor(list.title)
                log("In the list: $list")
                isJustOpened = true
                return true
            }
            scroll(GATE_STEP)
        }
        log("The Chaldea Gate has no such list: $list")

        return false
    }

    /** The tap does nothing if the handle of the scroll bar is there already, though the list may still be a few rows down. */
    private fun toTop() {
        tap(LIST_TOP)
        screen.wait(1.seconds)
        repeat(2) {
            screen.swipe(screen.stage.x(Point(ROW_X, 0, Side.Right)), SWIPE_FROM - LIST_STEP, SWIPE_FROM)
            screen.wait(AFTER_SWIPE)
        }
    }

    private fun scroll(step: Int) {
        screen.swipe(screen.stage.x(Point(ROW_X, 0, Side.Right)), SWIPE_FROM, SWIPE_FROM - step)
        screen.wait(AFTER_SWIPE)
    }

    /**
     * An open quest that is not left out. It is in view then.
     *
     * After a quest, the list is still where that was, and everything above it is done. Only if nothing is left below, it is searched
     * from its top again, as a quest can open another one.
     */
    private fun find(list: QuestList): ServantQuest? {
        waitFor(list.title)
        val isWanted = { quest: ServantQuest -> left.none(quest.name::isLike) }
        if (!isJustOpened) search(isWanted)?.let { return it }
        isJustOpened = false
        toTop()

        return search(isWanted)
    }

    /** From where the list is, to its end. The open ones come before the others, but those of a campaign are mixed. */
    private fun search(isWanted: (ServantQuest) -> Boolean): ServantQuest? {
        var before: Look? = null
        var empty = 0
        while (empty < MAX_EMPTY_PAGES) {
            val quests = steadyQuests()
            quests.firstOrNull(isWanted)?.let { return it }
            empty = if (quests.isEmpty()) empty + 1 else 0
            val now = Look(shot().crop(screen.stage.x(Point(1100, 0, Side.Right)), 150, 500, 850))
            if (before?.isLike(now) == true) return null
            before = now
            scroll(LIST_STEP)
        }

        return null
    }

    /** While the list still moves, a row would not be where it is tapped. */
    private fun steadyQuests(): List<ServantQuest> {
        var before: List<ServantQuest>? = null
        repeat(LOOKS) {
            val now = ServantQuestReader.read(shot())
            if (now.map { it.y } == before?.map { it.y }) return now
            before = now
            screen.wait(LOOK_WAIT)
        }

        throw ScreenLostException("The list of quests does not stand still")
    }

    /** @return `false` if nothing came of it */
    private fun open(quest: ServantQuest, list: QuestList): Boolean {
        this.quest = quest.name
        if (!mayTry(quest.name)) return false

        log("Quest of a servant at ${quest.y} in $list")
        return when (tap(quest, canLeadOn = true)) {
            Opened.Quest -> true

            Opened.Nothing -> false

            Opened.Place -> {
                log("It leads to a map")
                // The game has scrolled to it already
                val there = search { it.name.isLike(quest.name) }

                there != null && tap(there, canLeadOn = false) == Opened.Quest
            }
        }
    }

    private fun mayTry(name: Look): Boolean {
        val before = tries.firstOrNull { it.name.isLike(name) } ?: Try(name).also { tries += it }

        return ++before.times <= MAX_TIMES
    }

    /** @param canLeadOn whether it may be a row that leads to a place on a map */
    private fun tap(quest: ServantQuest, canLeadOn: Boolean): Opened {
        row = quest.row
        screen.tap(screen.stage.x(Point(ROW_X, 0, Side.Right)), quest.y + ROW_Y)
        var places = 0
        repeat(OPEN_LOOKS) {
            screen.wait(LOOK_WAIT)
            if (isOpen()) return Opened.Quest
            if (!canLeadOn) return@repeat
            val picture = screen.look()
            val isPlace = picture.shows(MenuMark.CloseList) && TITLES.none { picture.shows(it) } &&
                ServantQuestReader.read(picture).isNotEmpty()
            places = if (isPlace) places + 1 else 0
            // Once can also be while one screen fades into the next
            if (places >= STEADY) return Opened.Place
        }

        return Opened.Nothing
    }

    private companion object {
        val TITLES = QuestList.entries.map { it.title } + MenuMark.TitleGate + MenuMark.TitleTerminal

        val HERE = TITLES + MenuMark.ToInterludes
        val TO_INTERLUDES = Point(137, 200, Side.Left)

        /** From a place to the list of the interludes, and from there to the Chaldea Gate */
        const val MAX_BACK = 3

        /** The upper end of the scroll bar */
        val LIST_TOP = Point(1886, 150, Side.Right)

        // Left of the MENU button, from the upper end of a row
        const val ROW_X = 1400
        const val ROW_Y = 60

        const val SWIPE_FROM = 850

        /** Less than two rows. More than two and a half are in view */
        const val LIST_STEP = 520
        const val GATE_STEP = 400
        val AFTER_SWIPE = 1100.milliseconds
        const val MAX_GATE_PAGES = 25

        /** With two rows each */
        const val MAX_EMPTY_PAGES = 15
        const val OPEN_LOOKS = 25
        const val STEADY = 3

        /** More battles than any of these quests has */
        const val MAX_TIMES = 8
    }
}
