package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.HudArea
import io.github.fate_grand_automata.scripts.hud.MatchTemplate
import io.github.fate_grand_automata.scripts.hud.resizeArea
import io.github.fate_grand_automata.scripts.hud.round
import io.github.lib_automata.Pixels
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The short names of all servants in a battle, from `python -m harness.battle_names` in FGAgent.
 *
 * @param json every name with the collection numbers of those who have it. Several forms of somebody can share one
 * @param letters of the names, each on black and below that on white, with [THIRDS] rows for one of the screen
 * @throws IllegalArgumentException if one of the files is something else
 */
class BattleNames(json: String, internal val letters: QuestLetters) {
    internal val numbers = Json.decodeFromString<Map<String, Set<Int>>>(json).filterKeys(letters::hasAll)

    /**
     * A letter as it looks on the screen, at height 720
     *
     * @param ground how bright it is behind the letter, from 0 to 1
     * @param third how far down the letter begins in a pixel, in thirds
     */
    internal fun picture(char: Char, ground: Float, third: Int, share: Double): GrayImage {
        val both = letters[char].picture
        val rows = both.height / 2
        val height = rows - THIRDS
        val first = (THIRDS - third) * both.width
        val picture = GrayImage(
            both.width,
            height,
            FloatArray(both.width * height) { i ->
                val onBlack = both.values[first + i]
                val onWhite = both.values[first + i + both.width * rows]
                onBlack + (onWhite - onBlack) * ground
            },
        )

        return picture.resizeArea(max((both.width * share).round(), 3), (height * share / THIRDS).round())
    }

    internal companion object {
        /** A pixel at 1920x1080 is 2/3 of one at height 720, so a name begins at one of three places in a pixel */
        const val THIRDS = 3
    }
}

/**
 * Reads the name below a servant on the battle screen. Some costumes look different in a battle than on every card, but their
 * name says who it is.
 *
 * As for the quests, this doesn't read letters: it asks for each name how well it fits, letter by letter. The battlefield
 * shines through behind the names, so there is no colour that only the letters have. Their dark edge is what tells them from a
 * bright one.
 */
class BattleNameReader(private val names: BattleNames) {
    /** @param worst how well the letter fits that fits the least */
    internal class Fit(val name: String, val score: Double, val worst: Double)

    private val letters get() = names.letters
    private val widths = names.numbers.keys.associateWith(::naturalWidth)

    /**
     * The collection numbers of those who can stand there. Several if they share the name, or if two names look too much alike.
     *
     * @param area of [io.github.fate_grand_automata.scripts.hud.BattleHudLayout.allyName]
     * @return nobody if no name fits well
     */
    fun read(screen: Pixels, area: HudArea): Set<Int> {
        val line = line(screen, area) ?: return emptySet()
        val fits = fits(line)
        val best = fits.firstOrNull()?.takeIf { isClear(it, ground(line)) } ?: return emptySet()

        return fits.filter { it.score > best.score - MIN_LEAD }.flatMap { names.numbers.getValue(it.name) }.toSet()
    }

    /** How well each name fits that is about as long as the one on the screen, the best first */
    internal fun fits(screen: Pixels, area: HudArea) = line(screen, area)?.let(::fits).orEmpty()

    /** The letters are white, so the darkest channel of a colourful battlefield is the furthest from them. */
    private fun line(screen: Pixels, area: HudArea): GrayImage? {
        val left = (area.x * SCRIPT_TO_IMAGE).round()
        val top = (area.y * SCRIPT_TO_IMAGE).round()
        val width = (area.width * SCRIPT_TO_IMAGE).round()
        val height = (area.height * SCRIPT_TO_IMAGE).round()
        if (left < 0 || top < 0 || left + width > screen.width || top + height > screen.height) return null

        return GrayImage(
            width,
            height,
            FloatArray(width * height) { i ->
                (0..2).minOf { screen[left + i % width, top + i / width, it] }.toFloat()
            },
        )
    }

    private fun ground(line: GrayImage): Double {
        val values = ROWS.flatMap { y -> (START until START + ROOM).map { line[it, y] } }.sorted()

        return values[values.size / 2].toDouble()
    }

    /** `null` if nothing is written there */
    private fun writtenWidth(line: GrayImage): Int? {
        // Every column of a letter has white in it, or its dark edge, and the ground above and below. What shines through
        // changes less from top to bottom
        val contrast = (0 until START + ROOM).map { x ->
            ROWS_AROUND.maxOf { line[x, it] } -
                ROWS_AROUND.minOf { line[x, it] }
        }
        val ofLetters = contrast.subList(START, START + FIRST_LETTER).max()

        return (contrast.indexOfLast { it >= ofLetters * MIN_CONTRAST } + 1 - START).takeIf { ofLetters > 0 && it > 0 }
    }

    private fun fits(line: GrayImage): List<Fit> {
        val written = writtenWidth(line) ?: return emptyList()
        val looks = List(BattleNames.THIRDS) { Look(line, it) }

        return widths.filterValues { abs(min(it, ROOM.toDouble()) - written) <= WIDTH_OFF }
            .map { (name, width) ->
                val share = min(MAX_WIDTH / width, 1.0)
                looks.map { it.fit(name, share) }.maxBy { it.score }
            }
            .sortedByDescending { it.score }
    }

    /** The darker it is, the less is there of the edges, and the better do wrong letters fit. */
    private fun isClear(best: Fit, ground: Double): Boolean {
        val bright = ((ground - DARK) / (BRIGHT - DARK)).coerceIn(0.0, 1.0)

        return best.score >= DARK_SCORE + (BRIGHT_SCORE - DARK_SCORE) * bright &&
            best.worst >= DARK_WORST + (BRIGHT_WORST - DARK_WORST) * bright
    }

    /** Of the ink, in pixels */
    private fun naturalWidth(name: String): Double {
        val first = letters[name.first()]
        val last = letters[name.last()]
        val advance = name.sumOf { if (it == ' ') SPACE else letters[it].advance }

        return (advance - first.left - (last.advance - last.left - last.ink)) * NameLine.SIZE
    }

    /**
     * One name on the screen, which is compared with many
     *
     * @param third where in a pixel all letters begin, as in [BattleNames.picture]
     */
    private inner class Look(private val line: GrayImage, private val third: Int) {
        private val ground = (ground(line) / 255).toFloat()
        private val pictures = HashMap<Pair<Char, Int>, MatchTemplate>()
        private val fits = HashMap<Triple<Char, Int, Int>, Double>()

        /** @param share of their usual size that the letters have. Names that are too long get smaller ones */
        fun fit(name: String, share: Double): Fit {
            var x = START - letters[name.first()].left * NameLine.SIZE * share
            var best = DoubleArray(2 * SLACK + 1)
            var total = 0.0
            var worst = 1.0
            for (char in name) {
                if (char == ' ') {
                    x += SPACE * NameLine.SIZE * share
                    continue
                }
                val letter = letters[char]
                val at = (x + (letter.left * NameLine.SIZE - EDGE) * share).round()
                val here = DoubleArray(best.size) { fit(char, share, at + it - SLACK) }
                val before = best
                best = DoubleArray(before.size) { i ->
                    (max(i - 1, 0)..min(i + 1, before.size - 1)).maxOf(before::get) + here[i] * letter.ink
                }
                worst = min(worst, here.max())
                total += letter.ink
                x += letter.advance * NameLine.SIZE * share
            }

            return Fit(name, best.max() / total, worst)
        }

        /** How well a letter fits at [x], at any height */
        private fun fit(char: Char, share: Double, x: Int): Double {
            val step = (share / STEP).round()
            val picture = pictures.getOrPut(char to step) {
                MatchTemplate(names.picture(char, ground, third, step * STEP))
            }
            if (x !in 0..line.width - picture.width) return -1.0

            return fits.getOrPut(Triple(char, step, x)) { picture.findIn(line, x..x)?.score ?: 0.0 }
        }
    }

    private companion object {
        const val SCRIPT_TO_IMAGE = 0.5

        // Pixels at height 720, measured on 60 names in 20 screenshots

        /** Where the ink of a name begins, and how wide it can be. Longer ones get smaller letters */
        const val START = 8
        const val MAX_WIDTH = 141.0

        /** From there to the end of the panel. The longest names reach a little further, where the battlefield is not darkened */
        const val ROOM = 133

        /** Of a space, in parts of the size of the letters */
        const val SPACE = 0.36

        /** Around the ink of a letter */
        const val EDGE = 3

        /** With the letters, and with some of the ground above and below, but not the frame of the gauge */
        val ROWS = 8 until 26
        val ROWS_AROUND = 5 until 26

        /** The first letter is at least this wide. The last one had 0.72 of its contrast or more */
        const val FIRST_LETTER = 16
        const val MIN_CONTRAST = 0.45

        /** The names were at most 3 pixels longer or shorter than their letters */
        const val WIDTH_OFF = 5.0

        /** How far a letter may be off. One more or less than the letter before */
        const val SLACK = 3
        const val STEP = 0.02

        /**
         * On dark ground the right name had 0.76 or more, and its worst letter 0.65. On a bright beach it was 0.64 and 0.44, where
         * the best wrong one had 0.54 and 0.41. A name that isn't in the list, of somebody who is new in the game, can be taken for
         * another one: with drawn names, that were 15% on dark ground and 9% on bright one.
         */
        const val DARK = 40.0
        const val BRIGHT = 100.0
        const val DARK_SCORE = 0.75
        const val DARK_WORST = 0.60
        const val BRIGHT_SCORE = 0.60
        const val BRIGHT_WORST = 0.42

        /** Of all 397 names, those that differ in one letter are 0.04 or more apart */
        const val MIN_LEAD = 0.04
    }
}
