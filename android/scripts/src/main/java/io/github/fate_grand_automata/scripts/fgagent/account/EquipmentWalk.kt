package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.fgagent.account.MenuMark.CancelChanges
import io.github.fate_grand_automata.scripts.fgagent.account.MenuMark.TitleEquipment
import io.github.fate_grand_automata.scripts.fgagent.account.MenuMark.TitleFormation
import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.MatchTemplate
import io.github.fate_grand_automata.scripts.hud.resizeArea
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/**
 * Looks at the Mystic Codes on the screen of the Master Equipment, and changes the one of a party. That screen shows one of them,
 * and dragging it brings the next one. The one that is there when the screen is closed is worn: there is no button for it.
 *
 * This is a port of `EquipmentWalk` in `harness/equipment_walk.py` in FGAgent.
 *
 * @param button the middle of the button of the party screen that opens it. `null` if it isn't there
 */
class EquipmentWalk(
    private val map: MapScreen,
    menus: MenuFinder,
    private val book: MysticCodeBook,
    private val button: (MenuPicture) -> Point?,
) : MenuWalk(map, menus) {
    /** @param key `null` if nobody knows it, e.g. as it is new */
    private class Code(val key: String?, private val look: GrayImage) {
        fun isSame(other: Code) = isSame(look, other.look)
    }

    /** The party screen before a battle has no title that is known. */
    override fun isKnown(picture: MenuPicture) = super.isKnown(picture) || button(picture) != null

    /** Opens the party screen from any screen that is known here, and changes nothing. @return the keys, also of unknown ones */
    fun owned(): List<String> {
        toMenu(TitleFormation, FORMATION)
        tap(PARTY)

        return visit { false }
    }

    /**
     * Changes that of the party on the party screen that is open. If there is no such one, the one of before stays.
     *
     * @return all that were seen on the way. Without [key], that is all there are
     */
    fun wear(key: String) = visit { it.key == key }

    private fun visit(isWanted: (Code) -> Boolean): List<String> {
        open()
        val codes = try {
            tour(isWanted).also { codes ->
                // Every party has its own, and this one may be in use
                if (codes.none(isWanted) && !codes[0].isSame(current()) &&
                    tour(codes[0]::isSame).none(codes[0]::isSame)
                ) {
                    throw ScreenLostException("The Mystic Code of before does not come back")
                }
            }
        } finally {
            close()
        }

        return codes.mapNotNull { it.key }.distinct()
    }

    private fun open() {
        follow({
            tapFound(seen("The button for the Master Equipment") { picture -> button(picture) })
        }) { appears(listOf(TitleEquipment)) } ?: throw ScreenLostException("The Master Equipment did not open")
    }

    private fun close() {
        follow({
            waitFor(TitleEquipment)
            tap(CLOSE)
        }) {
            look { picture ->
                picture.takeIf {
                    !it.shows(TitleEquipment) &&
                        (button(it) != null || it.shows(CancelChanges))
                }
            }
        } ?: throw ScreenLostException("The party screen did not come back from the Master Equipment")
    }

    /**
     * From the one that is there to the right until there are no more, and then to the left.
     *
     * @return all that were there, the one from before first. It ends with the first one that [isWanted], which is then on the screen
     */
    private fun tour(isWanted: (Code) -> Boolean): List<Code> {
        val codes = mutableListOf(current())
        if (isWanted(codes[0])) return codes
        for (way in listOf(-SWIPE, SWIPE)) {
            var here = current()
            // The way back goes over those that are known already
            for (count in 1..MAX_CODES) {
                val next = next(here, way) ?: break
                if (isWanted(next)) return codes.apply { if (none(next::isSame)) add(next) }
                // It may go round
                if (codes.none(next::isSame)) {
                    codes += next
                } else if (way < 0) {
                    return codes
                }
                here = next
            }
        }

        return codes
    }

    /** `null` if there is nothing more this way. The game ignores a swipe now and then, so it tries again. */
    private fun next(from: Code, way: Int): Code? {
        repeat(TRIES) {
            val x = screen.stage.x(FROM)
            map.drag(x - way / 2, FROM.y, x + way / 2, FROM.y)
            screen.wait(1.seconds)
            current().takeUnless(from::isSame)?.let { return it }
        }

        return null
    }

    /** Once it stands still */
    private fun current(): Code {
        waitFor(TitleEquipment)
        var before: GrayImage? = null
        repeat(LOOKS) {
            val picture = shot()
            val now = if (picture.shows(TitleEquipment)) icon(picture) else null
            if (now != null && before?.let { isSame(it, now) } == true) return Code(book.which(now), now)
            before = now
            screen.wait(LOOK_WAIT)
        }

        throw ScreenLostException("The Master Equipment does not stand still")
    }

    /** As large as on the party screen at 720p */
    private fun icon(picture: MenuPicture): GrayImage {
        val area = picture.crop(screen.stage.x(ICON), ICON.y, ICON_SIZE, ICON_SIZE)
        val size = (ICON_SIZE * MysticCodeBook.SIZE / ICON_WIDTH).roundToInt()

        return area.resizeArea(size, size)
    }

    private companion object {
        /** Entry of the Formation menu */
        val PARTY = Point(1430, 260, Side.Right)

        // The icon is 225 wide, and this is a little more
        val ICON = Point(870, 217)
        const val ICON_SIZE = 273
        const val ICON_WIDTH = 225.0

        /** Between the text and the skills, where nothing can be tapped */
        val FROM = Point(1323, 450)
        const val SWIPE = 474
        const val TRIES = 2

        /** There are 27 now. */
        const val MAX_CODES = 60

        // The two most alike have 0.77
        const val MIN_SAME = 0.93
        const val EDGE = 3

        /** The word on the upper right corner, which only the one has that is worn */
        const val BADGE = 12

        fun isSame(a: GrayImage, b: GrayImage) =
            MatchTemplate(a.part(EDGE, BADGE, a.width - 2 * EDGE, a.height - BADGE - EDGE)).findIn(b)!!.score >=
                MIN_SAME
    }
}
