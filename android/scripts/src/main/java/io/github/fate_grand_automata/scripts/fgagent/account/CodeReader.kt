package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.lib_automata.Pixels
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Reads the command codes on the five cards in the details of a servant, by their icons.
 *
 * shortcut: a code that is newer than [icons] looks like no code at all, until `python -m harness.port_codes` adds it.
 *
 * @param icons by collection number, in colour, as large as on the cards. What is transparent is black
 */
class CodeReader(private val menus: MenuFinder, icons: Map<String, Pixels>) {
    /** Of the colours in what is visible of an icon, only every [step]th pixel */
    private class Template(icon: Pixels, step: Int) {
        private val places = (0 until icon.width * icon.height).map { it % icon.width to it / icon.width }
            .filter { (x, y) -> (0..2).any { icon[x, y, it] > 0 } }
            .filterIndexed { i, _ -> i % step == 0 }
        private val xs = places.map { it.first }.toIntArray()
        private val ys = places.map { it.second }.toIntArray()
        private val kernels: List<FloatArray>

        init {
            val centered = (0..2).map { c ->
                val values = places.map { (x, y) -> icon[x, y, c] }
                val mean = values.average()
                values.map { it - mean }
            }
            val norm = sqrt(centered.sumOf { color -> color.sumOf { it * it } })
            kernels = centered.map { color -> FloatArray(color.size) { (color[it] / norm).toFloat() } }
        }

        /** Of the best place in [card], as OpenCV's `TM_CCOEFF_NORMED` has it */
        fun score(card: List<GrayImage>): Double {
            var best = 0.0
            for (top in 0..2 * SLACK) for (left in 0..2 * SLACK) best = maxOf(best, scoreAt(card, left, top))

            return best
        }

        private fun scoreAt(card: List<GrayImage>, left: Int, top: Int): Double {
            var product = 0f
            var variance = 0.0
            for (c in kernels.indices) {
                val kernel = kernels[c]
                val image = card[c]
                var sum = 0f
                var squares = 0f
                for (i in kernel.indices) {
                    val value = image[left + xs[i], top + ys[i]]
                    product += value * kernel[i]
                    sum += value
                    squares += value * value
                }
                variance += squares - sum.toDouble() * sum / kernel.size
            }

            return if (variance > 1) product / sqrt(variance) else 0.0
        }
    }

    private class Icon(val number: Int, picture: Pixels) {
        val coarse = Template(picture, COARSE)
        val exact by lazy { Template(picture, 1) }
    }

    private val icons = icons.map { (number, picture) -> Icon(number.toInt(), picture) }

    /** Where the cards are, `null` if they aren't all in view */
    fun find(picture: MenuPicture) =
        menus.find(picture, MenuWord.DetailCards, ROWS, picture.stage.width / 3..picture.stage.width)

    /** The collection numbers of the codes on the five cards, 0 = none. @param title what [find] has found */
    fun read(picture: MenuPicture, title: Point): List<Int> = List(CARDS) { i ->
        val card = picture.colors(
            title.x + (LAST_X - CARD_PITCH * (CARDS - 1 - i)).roundToInt() - SIZE / 2 - SLACK,
            title.y + CODE_Y - SIZE / 2 - SLACK,
            SIZE + 2 * SLACK,
        )

        icons.map { it to it.coarse.score(card) }
            .sortedByDescending { it.second }
            .take(CLOSER_LOOKS)
            .map { (icon, _) -> icon.number to icon.exact.score(card) }
            .maxByOrNull { it.second }
            ?.takeIf { (_, score) -> score >= MIN_CODE }?.first ?: 0
    }

    private companion object {
        const val CARDS = 5
        const val SIZE = 56
        const val SLACK = 4

        /** The cards are below their title, so they are in view as well */
        val ROWS = 280..1000

        // From the middle of "커맨드 카드" to that of the code on the last card
        const val LAST_X = 912.5
        const val CARD_PITCH = 207.0
        const val CODE_Y = 67

        /** Only so many of the pixels say which icons to look at in detail */
        const val COARSE = 7
        const val CLOSER_LOOKS = 5

        // Right ones scored 0.89 or more, and other ones up to 0.47, also where there is no code
        const val MIN_CODE = 0.70
    }
}
