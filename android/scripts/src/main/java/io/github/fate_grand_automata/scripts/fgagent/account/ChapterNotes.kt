package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.resizeArea
import io.github.fate_grand_automata.scripts.hud.round
import kotlin.math.sqrt

/**
 * The chapters that were gone through to the end, in this run or an earlier one. The number that stays on such a chapter is for
 * something else than free quests. As long as it is the same, there is no need to look at the chapter again.
 */
interface ChapterNotes {
    /** What was [saved][save] for a chapter, or `null` */
    operator fun get(chapter: String): String?

    /** @param number the [NumberLook.code] of the number that is left on it */
    fun save(chapter: String, number: String)
}

/**
 * What the white number on an orange disc looks like, to compare it with one that was seen in another run. Which number it is can't be
 * told.
 *
 * @param x and [y] the middle of the disc
 */
class NumberLook(picture: MenuPicture, x: Int, y: Int) {
    private val area = picture
        .crop(x - WIDTH / 2 - OFF, y - HEIGHT / 2 - OFF, WIDTH + 2 * OFF, HEIGHT + 2 * OFF).white()

    /** The brightness of its pixels, one letter for each */
    val code: String by lazy {
        area.small(OFF, OFF).joinToString("") { (it * LEVELS).round().toString(LEVELS + 1) }
    }

    /** Whether it is the same number as the one with this [code] */
    fun isLike(code: String): Boolean {
        if (code.length != WIDTH * HEIGHT / 4) return false
        val other = code.map { (Character.digit(it, LEVELS + 1).coerceAtLeast(0)).toDouble() / LEVELS }

        return (0..2 * OFF).any { top ->
            (0..2 * OFF).any { left ->
                similarity(area.small(left, top), other) >=
                    MIN_SCORE
            }
        }
    }

    /** Only the number itself: the disc moves between dark and bright, and the banner shines through it. */
    private fun GrayImage.white(): GrayImage {
        if (values.isEmpty()) return this
        val sorted = values.sortedArray()
        val (disc, white) = sorted[sorted.size / 2] to sorted[(sorted.size - 1) * 97 / 100]
        val least = disc + DISC * (white - disc)
        val range = maxOf(white - least, 1f)

        return GrayImage(
            width,
            height,
            FloatArray(values.size) {
                ((values[it] - least) / range).coerceIn(0f, 1f) * 255
            },
        )
    }

    private fun GrayImage.small(left: Int, top: Int) = part(left, top, WIDTH, HEIGHT)
        .resizeArea(WIDTH / 2, HEIGHT / 2).values.map { it / 255.0 }

    private fun similarity(a: List<Double>, b: List<Double>): Double {
        if (a.size != b.size) return 0.0
        val (meanA, meanB) = a.average() to b.average()
        val both = a.indices.sumOf { (a[it] - meanA) * (b[it] - meanB) }
        val length = sqrt(a.sumOf { (it - meanA) * (it - meanA) } * b.sumOf { (it - meanB) * (it - meanB) })

        return if (length == 0.0) 0.0 else both / length
    }

    private companion object {
        /** Of the part inside the disc, which has a radius of 29 pixels */
        const val WIDTH = 44
        const val HEIGHT = 28

        /** How far off the middle may be */
        const val OFF = 3

        /** Steps of brightness, so that each is one letter */
        const val LEVELS = 15

        /** How much brighter than the disc still belongs to it */
        const val DISC = 0.15f

        /** The same number had 0.97 or more, and others up to 0.76. Similar ones of another font reached 0.84. */
        const val MIN_SCORE = 0.92
    }
}
