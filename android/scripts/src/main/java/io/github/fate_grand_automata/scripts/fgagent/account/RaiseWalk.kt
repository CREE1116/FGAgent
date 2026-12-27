package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.fgagent.growth.GrowthCost
import io.github.fate_grand_automata.scripts.fgagent.growth.LORE
import io.github.fate_grand_automata.scripts.hud.round
import io.github.lib_automata.Pixels
import kotlin.time.Duration.Companion.milliseconds

/**
 * Pictures of FGA for the buttons of dialogs
 *
 * @param ok the Korean game says "결정" or "확인", even in the same dialog on the same day
 * @param close in news such as a new story
 */
class RaiseButtons(ok: List<Pixels>, close: Pixels) {
    private val ok = ok.map { FgaPicture(it, MIN_SCORE) }
    private val close = FgaPicture(close, MIN_SCORE)

    /** The last question before something is used up */
    internal fun isAsking(picture: MenuPicture) = ok.any { it.isIn(picture, OK_X, OK_Y) }

    internal fun isNews(picture: MenuPicture) = close.isIn(picture, CLOSE_X, CLOSE_Y)

    internal companion object {
        private const val MIN_SCORE = 0.8
        val OK = Point(1264, 881)
        val CANCEL = Point(665, 881)
        val CLOSE_NEWS = Point(959, 843)
        private val OK_X = 1201..1328
        private val OK_Y = 844..918
        private val CLOSE_X = 875..1043
        private val CLOSE_Y = 814..871
    }
}

/**
 * Raises a servant: its level with the embers that the game recommends, a skill, or the highest level with an ascension. This
 * uses up what the account has, so nobody may call it unless the player has allowed that.
 *
 * It is `ScreenWalk` in `harness/screens.py`, `enhance_servant_auto_embers` in `harness/menus.py` and `harness/raising.py` in
 * FGAgent.
 */
class RaiseWalk(screen: MenuScreen, readers: AccountReaders, private val buttons: RaiseButtons) :
    AccountWalk(screen, readers, Account(), ScanReport()) {
    override val closesDialogs = false

    /**
     * Once, with up to 20 embers. Which ones may be used is what was last set in the dialog of the game.
     *
     * @param servant the collection number, and [level] = which of its cards
     * @return whether that card is in the list. Otherwise the account has changed since it was read, or a filter hides it.
     */
    fun raise(servant: Int, level: Int): Boolean {
        if (!open(MenuMark.EntryLevels, MenuMark.TitleLevels, ListLayout.Levels, servant, level)) return false
        for (button in if (screen.stage.isWide) WIDE_BUTTONS else BUTTONS) {
            screen.tap(button)
            screen.wait(AFTER_BUTTON)
        }
        leaveResult(MenuMark.TitleLevels, buttons)

        return true
    }

    /**
     * One level of a skill. The game says how much QP it wants before it takes anything. Only if that is what [cost] says, and
     * if it is this skill that shines, the right thing is on the screen.
     *
     * @param level which of the servant's cards
     * @param skill from 1
     * @return whether it was done. If not, nothing was taken
     */
    fun raiseSkill(servant: Int, level: Int, skill: Int, cost: GrowthCost): Boolean {
        checkCost(cost)
        if (!open(MenuMark.EntrySkills, MenuMark.TitleSkills, ListLayout.Skills, servant, level)) return false
        repeat(MAX_CHOICES) {
            if (chosenSkill() == skill) return pay(MenuMark.TitleSkills, cost)
            tap(skills[skill - 1])
        }

        throw ScreenLostException("Skill $skill was not chosen. Nothing more is tapped")
    }

    /** @return like that of [raiseSkill] */
    fun ascend(servant: Int, level: Int, cost: GrowthCost): Boolean {
        checkCost(cost)
        if (!open(MenuMark.EntryAscension, MenuMark.TitleAscension, ListLayout.Levels, servant, level)) return false

        return pay(MenuMark.TitleAscension, cost)
    }

    private fun checkCost(cost: GrowthCost) {
        require(LORE !in cost.items) { "Crystallized Lore is never used" }
    }

    private val skills = if (screen.stage.isWide) WIDE_SKILLS else SKILLS
    private val enhanceButton = if (screen.stage.isWide) WIDE_ENHANCE_BUTTON else ENHANCE_BUTTON

    /** Its icon has a blue edge. The game chooses the first one by itself. */
    private fun chosenSkill(): Int? {
        val picture = shot()

        return skills.indices.filter { i ->
            val x = screen.stage.x(skills[i])
            val y = skills[i].y
            val edges = listOf(-GLOW, GLOW).flatMap { picture.hsv(x + it..x + it, y - 60..y + 59) }
            edges.map { it.second }.average() >= MIN_GLOW
        }.singleOrNull()?.plus(1)
    }

    private fun pay(title: MenuMark, cost: GrowthCost): Boolean {
        steady { picture -> readers.items.neededQp(picture)?.takeIf { it == cost.qp } } ?: return false
        val before = qp()
        tap(enhanceButton)
        // Otherwise something is missing
        if (!isSoonAsked(buttons)) return false
        tap(RaiseButtons.OK)
        leaveResult(title, buttons)
        // The title stays in view above it
        if (buttons.isAsking(shot())) {
            tap(RaiseButtons.CANCEL)
            return false
        }

        return before - qp() == cost.qp
    }

    /** @return whether this card is on the screen that raises it now */
    private fun open(entry: MenuMark, title: MenuMark, layout: ListLayout, servant: Int, level: Int): Boolean {
        // Always through the menu: a list to choose from has the title of its screen
        toMenu(MenuMark.TitleEnhance, ENHANCE)
        openEntry(entry)
        openServants(title, layout)

        return choose(title, layout, servant, level)
    }

    private fun choose(title: MenuMark, layout: ListLayout, servant: Int, level: Int): Boolean {
        var isFound = false
        ListScroller(screen, readers.lists, layout, ::uncover).forEachPage { _, picture ->
            val card = readers.lists.read(picture, layout)
                .firstOrNull { it.card?.number == servant && !it.isMaterial && it.level == level }
            if (card != null) {
                screen.tap(
                    ((card.x + CARD_WIDTH / 2.0) * layout.zoom).round(),
                    ((card.y + CARD_HEIGHT / 2.0) * layout.zoom).round(),
                )
                isFound = true
            }

            !isFound
        }
        if (isFound) waitForServant(title, layout)

        return isFound
    }

    /** The screen behind the list, with a servant on it. Nothing may be tapped there before. */
    private fun waitForServant(title: MenuMark, layout: ListLayout) {
        repeat(LOOKS) {
            screen.wait(LOOK_WAIT)
            val picture = shot()
            if (
                picture.shows(title) &&
                !menus.isAt(picture, MenuWord.NoServant, screen.stage.x(NO_SERVANT), NO_SERVANT.y) &&
                readers.lists.findTiles(picture, layout).isEmpty()
            ) {
                return
            }
        }

        throw ScreenLostException("The servant was not chosen. Nothing more is tapped")
    }

    private companion object {
        const val CARD_WIDTH = 184
        const val CARD_HEIGHT = 201

        val ENHANCE_BUTTON = Point(1709, 1007)

        /** What is called wide here was measured at 2340x1080. */
        val WIDE_ENHANCE_BUTTON = Point(1751, 963, Side.Right)

        /** The recommended embers, OK in their dialog, Enhance, and OK in the question that follows */
        val BUTTONS = listOf(Point(1633, 255), Point(1260, 947), ENHANCE_BUTTON, Point(1265, 881))
        val WIDE_BUTTONS = listOf(Point(1633, 225), Point(1260, 947), WIDE_ENHANCE_BUTTON, Point(1265, 881))
        val AFTER_BUTTON = 1200.milliseconds

        val SKILLS = listOf(Point(706, 389), Point(1138, 389), Point(1570, 389))
        val WIDE_SKILLS = SKILLS.map { it.copy(y = 360) }
        const val MAX_CHOICES = 3

        /** From the middle of an icon to its edge, and the saturation there: 130 if it is chosen, others up to 22 */
        const val GLOW = 92
        const val MIN_GLOW = 80
    }
}
