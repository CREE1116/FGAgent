package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException

/**
 * Raises the Craft Essence that the player has chosen on the screen for that, again and again, with the ones that the game
 * recommends. Which these may be is set in a dialog of the game. The game never takes a locked one.
 *
 * It uses up what the account has, so nobody may call it unless the player has asked for that.
 */
class EssenceWalk(screen: MenuScreen, menus: MenuFinder, private val buttons: RaiseButtons) : MenuWalk(screen, menus) {
    /** Why it ended */
    enum class End {
        NothingChosen,
        HighestLevel,

        /** Or not enough QP */
        NothingLeft,

        /** The dialog of the game allows ones with four or five stars, or all of them because nothing is chosen in it. */
        TooRare,
    }

    private enum class Look { NothingChosen, Ready, HighestLevel }

    /** How often it was raised */
    var times = 0
        private set

    fun raise(): End {
        while (true) {
            when (steady(::look) ?: throw ScreenLostException("This is not the screen to raise a Craft Essence")) {
                Look.HighestLevel -> return End.HighestLevel

                // The game puts it back once there is nothing more to raise
                Look.NothingChosen -> return if (times > 0) End.HighestLevel else End.NothingChosen

                Look.Ready -> raiseOnce()?.let { return it }
            }
        }
    }

    private fun raiseOnce(): End? {
        // The player or the game may have put some there already
        if (canEnhance(shot())) tap(at(CLEAR, WIDE_UP))
        tap(at(RECOMMEND, WIDE_UP))
        val stars = steady { picture -> picture.takeIf { it.shows(MenuMark.EssenceDialog) }?.let(::chosenStars) }
            ?: throw ScreenLostException("The dialog for the recommended Craft Essences did not open")
        if (stars.isEmpty() || stars.any { it >= RARE }) {
            tap(CLOSE_DIALOG)
            return End.TooRare
        }
        tap(EXECUTE)
        if (waitFor(listOf(MenuMark.TitleEssences, MenuMark.CloseNotice)) == MenuMark.CloseNotice) {
            // It says that there are none
            tap(CLOSE_NOTICE)
            tap(CLOSE_DIALOG)
            return End.NothingLeft
        }
        val isFilled = steady { picture -> canEnhance(picture).takeIf { look(picture) == Look.Ready } }
        if (isFilled != true) return End.NothingLeft
        tap(if (screen.stage.isWide) WIDE_ENHANCE else ENHANCE_ONE)
        if (!isSoonAsked(buttons)) return End.NothingLeft
        tap(RaiseButtons.OK)
        leaveResult(MenuMark.TitleEssences, buttons)
        times++

        return null
    }

    /** `null` if it is another screen, such as the list to choose one from */
    private fun look(picture: MenuPicture): Look? {
        if (!picture.shows(MenuMark.TitleEssences)) return null
        if (menus.isAt(picture, MenuWord.NoServant, picture.stage.x(NOTHING_CHOSEN), NOTHING_CHOSEN.y)) {
            return Look.NothingChosen
        }
        val button = at(RECOMMEND, WIDE_UP)
        val x = picture.stage.x(button)
        val colors = picture.hsv(x - 75..x - 51, button.y - 3..button.y + 8)

        return when {
            colors.map { it.second }.average() < MIN_BLUE -> null
            colors.map { it.third }.average() >= MIN_LIT -> Look.Ready
            else -> Look.HighestLevel
        }
    }

    /** The button is white only if there is something to raise it with. */
    private fun canEnhance(picture: MenuPicture): Boolean {
        val button = if (picture.stage.isWide) WIDE_ENHANCE else ENHANCE_ONE
        val x = picture.stage.x(button)

        return picture.whiteness(x - 140..x - 101, button.y - 12..button.y + 11) >= MIN_WHITE
    }

    /** Which rarities may be used, from 1. Their buttons are white then, and blue otherwise. */
    private fun chosenStars(picture: MenuPicture) = STARS.indices.filter { i ->
        val x = picture.stage.x(STARS[i])
        picture.whiteness(x - 80..x - 51, STARS[i].y - 13..STARS[i].y + 12) >= MIN_CHOSEN
    }.map { it + 1 }

    private fun at(point: Point, up: Int) = if (screen.stage.isWide) point.copy(y = point.y - up) else point

    internal companion object {
        val NOTHING_CHOSEN = Point(296, 610)
        val RECOMMEND = Point(1633, 255)
        val CLEAR = Point(1823, 255)

        /** How much higher these two are on a long screen */
        const val WIDE_UP = 30
        val ENHANCE_ONE = Point(1709, 1007)
        val WIDE_ENHANCE = Point(1751, 963, Side.Right)

        // In the dialog
        val STARS = listOf(534, 797, 1060, 1323, 1586).map { Point(it, 543) }
        val EXECUTE = Point(1580, 954)
        val CLOSE_DIALOG = Point(1230, 954)
        const val RARE = 4

        /** The saturation of the button for the recommended ones is 243, and its brightness 227 or 114 */
        const val MIN_BLUE = 225
        const val MIN_LIT = 170

        /** 213 or 107 */
        const val MIN_WHITE = 165

        /** 214 or 62 */
        const val MIN_CHOSEN = 140
    }
}
