package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.MatchTemplate
import io.github.fate_grand_automata.scripts.hud.findTops
import io.github.fate_grand_automata.scripts.hud.round
import io.github.lib_automata.Pixels

/**
 * Reads the details of a servant, which a tap on a card in the Spirit Origin List opens.
 *
 * All places are measured from words beside them, as in [EnhancePlaces].
 *
 * @param label "SKILL" in front of the number of a skill
 * @param digits "0" to "9" and "slash" of the applied Fous, and "skill_1" to "skill_3" behind [label]
 */
class DetailReader(private val menus: MenuFinder, label: Pixels, digits: Map<String, Pixels>) {
    private val label = GrayImage.of(label)
    private val glyphs = (List(10) { "$it" } + "slash").map { MatchTemplate(GrayImage.of(digits.getValue(it))) }
    private val numbers = (1..3).map { MatchTemplate(GrayImage.of(digits.getValue("skill_$it"))) }

    /**
     * The box at the top.
     *
     * @param doneNp how many Rank Up quests for the Noble Phantasm were cleared
     * @param doneSkills the same for all skills together
     */
    data class Head(val fouHp: Int, val fouAtk: Int, val doneNp: Int, val doneSkills: Int)

    /** `null` if it isn't in view, or not all of it can be read */
    fun head(picture: MenuPicture): Head? {
        val np = menus.find(picture, MenuWord.DetailNp, HEAD_ROWS, picture.stage.width / 2..picture.stage.width)
            ?: return null

        return Head(
            fou(picture, np.x + FOU_HP_X, np.y + FOU_Y) ?: return null,
            fou(picture, np.x + FOU_ATK_X, np.y + FOU_Y) ?: return null,
            done(picture, np.x + NP_QUEST_X, np.y, MOST_NP_QUESTS),
            done(picture, np.x + SKILL_QUEST_X, np.y, MOST_QUESTS),
        )
    }

    /** A quest that was cleared is a coin of gold. One that is still to do is gray, and without a quest there is nothing. */
    private fun done(picture: MenuPicture, first: Int, y: Int, most: Int) = (0 until most).count {
        val x = first + (it * QUEST_PITCH).round()
        val (blue, _, red) = picture.color(x - 8..x + 8, y - 8..y + 8)

        red - blue > MIN_GOLD
    }

    /** The number in front of the slash in "1,380/2,000". @param x the middle of its first digit */
    private fun fou(picture: MenuPicture, x: Double, y: Double): Int? {
        var middle = x
        val seen = mutableListOf<Int?>()
        // Only a number of four digits has a comma, so its places are different from the second one on
        for (hasComma in listOf(false, true)) {
            middle = x
            seen.clear()
            while (seen.size <= 4) {
                val glyph = glyphAt(picture, middle, y) ?: break
                if (glyph == SLASH) {
                    return seen.takeIf { it.isNotEmpty() && (it.size == 4) == hasComma }
                        ?.joinToString("")?.toInt()?.takeIf { it <= MOST_FOUS }
                }
                seen += glyph
                middle += DIGIT_PITCH + if (hasComma && seen.size == 1) COMMA else 0.0
            }
        }

        return null
    }

    private fun glyphAt(picture: MenuPicture, x: Double, y: Double): Int? {
        val (width, height) = glyphs[0].width to glyphs[0].height
        val area = picture.crop(
            (x - (width - 1) / 2.0).round() - SLACK,
            (y - (height - 1) / 2.0).round() - SLACK,
            width + 2 * SLACK,
            height + 2 * SLACK,
        )

        return best(glyphs, area)
    }

    /** Which of [templates] is in [area], if that is certain */
    private fun best(templates: List<MatchTemplate>, area: GrayImage): Int? {
        val (first, second) = templates.map {
            it.findIn(area)?.score ?: 0.0
        }.withIndex().sortedByDescending { it.value }

        return first.index.takeIf { first.value >= MIN_GLYPH && first.value - second.value >= MIN_LEAD }
    }

    /**
     * The skills whose names are in view: their number, from 1 -> how many Rank Up quests have upgraded them. For each there
     * is a red triangle behind the name. Those in the text below it say which effects are new.
     */
    fun skills(picture: MenuPicture): Map<Int, Int> {
        val left = LABEL_X.first + picture.stage.shift(Side.Right)
        val column = picture.crop(left, VIEW.first, LABEL_X.count(), VIEW.count())
        val template = MatchTemplate(label)

        return column.findTops(label, MIN_LABEL, LABEL_GAP).mapNotNull { top ->
            val x = left + (template.findIn(column, tops = top..top) ?: return@mapNotNull null).x
            val y = VIEW.first + top
            val area = picture.crop(
                x + NUMBER_X - SLACK,
                y - SLACK,
                numbers[0].width + 2 * SLACK,
                numbers[0].height + 2 * SLACK,
            )
            val number = best(numbers, area) ?: return@mapNotNull null
            val middle = y + label.height / 2

            number + 1 to triangles(picture, x + NAME_X.first..x + NAME_X.last, middle)
        }.toMap()
    }

    /** They stand side by side, and halfway up there is a gap between them. */
    private fun triangles(picture: MenuPicture, xs: IntRange, middle: Int): Int {
        var count = 0
        var width = 0
        for (x in xs step 2) {
            val column = picture.hsv(x..x + 1, middle - NAME_HEIGHT..middle + NAME_HEIGHT)
            val red = column.count { (hue, saturation, value) -> hue in RED && saturation > 110 && value > 200 }
            width = if (red >= MIN_RED * column.size) width + 2 else 0
            if (width == TRIANGLE_WIDTH) count++
        }

        return count
    }

    private companion object {
        /** It scrolls, so the word is only there while the box at the top is */
        val HEAD_ROWS = 540..620

        // From the middle of "보구"
        const val FOU_HP_X = 48.75
        const val FOU_ATK_X = 342.0
        const val FOU_Y = -49.6
        const val NP_QUEST_X = 72
        const val SKILL_QUEST_X = 375
        const val QUEST_PITCH = 52.5

        /** Where a fifth one of the Noble Phantasm would be is the word in front of those of the skills, which is yellow too */
        const val MOST_NP_QUESTS = 4
        const val MOST_QUESTS = 5

        /** Gold had 128 or more, gray and nothing up to 5 */
        const val MIN_GOLD = 60

        const val DIGIT_PITCH = 21.15
        const val COMMA = 6.6
        const val SLASH = 10
        const val MOST_FOUS = 2000
        const val SLACK = 3

        // Right ones scored 0.93 or more, others at least 0.15 less
        const val MIN_GLYPH = 0.85
        const val MIN_LEAD = 0.08

        /** What scrolls */
        val VIEW = 275..1070

        /** Where the labels are, on a screen of 16:9. The box goes with its right end. */
        val LABEL_X = 730..940

        // Those of the three skills scored 0.95 or more, those of class skills 0.85
        const val MIN_LABEL = 0.90
        const val LABEL_GAP = 120

        // From the left upper corner of a label
        const val NUMBER_X = 84
        val NAME_X = 340..1050

        /** Of a name, up and down from its middle. The text below begins further down. */
        const val NAME_HEIGHT = 9
        val RED = 0..32

        /** The share of a column that is red inside a triangle, and at least so many columns. It is about 25 wide there. */
        const val MIN_RED = 0.4
        const val TRIANGLE_WIDTH = 10
    }
}
