package io.github.fate_grand_automata.scripts.fgagent

import io.github.lib_automata.Pixels
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where a picture is, and how large, as on the party screens that were seen */
class FigureFinderTest {
    private val faces = FaceBook(File("../app/src/main/assets/faces/faces.bin").readBytes())
    private val finder = FigureFinder(faces, FigureFinder.CARD)

    /**
     * A card with what the [FaceBook] has of a servant.
     *
     * @param left of the whole portrait, from the left end of the card
     * @param top of the whole portrait, from where the picture of the servant starts
     */
    private fun card(servant: Int, scale: Double, left: Int, top: Int, isUpsideDown: Boolean = false): Pixels {
        val face = faces.numbers.indexOf(servant)
        val data = ByteArray(WIDTH * HEIGHT * 3) { i ->
            val x = i / 3 % WIDTH
            val y = i / 3 / WIDTH
            // It has a part of the portrait, at half of its size
            val column = floor(((x - X - left) / scale - 24) / 2).toInt()
            val row = floor(((y - Y - top) / scale - 34) / 2).toInt()
            when {
                column !in 0 until faces.columns || row !in 0 until faces.rows -> 40
                isUpsideDown -> faces.value(face, ((faces.rows - 1 - row) * faces.columns + column) * 3 + i % 3).toInt()
                else -> faces.value(face, (row * faces.columns + column) * 3 + i % 3).toInt()
            }.toByte()
        }

        return Pixels(WIDTH, HEIGHT, data)
    }

    private fun FigureFinder.find(card: Pixels) = find(card, X.toDouble(), Y.toDouble())

    @TestFactory
    fun `a servant is found wherever the picture is`() = listOf(
        Place(254, 1.5, -5, 30),
        Place(214, 1.4, -17, 20),
        Place(348, 1.6, 11, 45),
        // Asterios is much larger than all others
        Place(53, 2.0, -24, 44),
    ).map { (servant, scale, left, top) ->
        dynamicTest("$servant at $scale") {
            val seen = finder.find(card(servant, scale, left, top))

            assertEquals("$servant", seen.name)
            assertTrue(seen.isSure, "${seen.score}, ${seen.lead}")
        }
    }

    @Test
    fun `a picture that nobody has is nobody`() {
        assertFalse(finder.find(card(53, 2.0, -24, 44, isUpsideDown = true)).isSure)
        assertFalse(finder.find(card(254, 1.5, -5, 30, isUpsideDown = true)).isSure)
    }

    @Test
    fun `one of a few`() {
        val card = card(20, 1.5, -5, 30)
        val seen = finder.findAmong(card, X.toDouble(), Y.toDouble(), setOf(17, 20, 38))

        assertEquals("20", seen?.name)
        assertTrue(seen!!.isSure)
        assertEquals("17", finder.findAmong(card, X.toDouble(), Y.toDouble(), setOf(17))?.name)
        // Nobody knows how they look
        assertNull(finder.findAmong(card, X.toDouble(), Y.toDouble(), setOf(9999)))
        assertNull(finder.findAmong(card, X.toDouble(), Y.toDouble(), emptySet()))
    }

    private data class Place(val servant: Int, val scale: Double, val left: Int, val top: Int)

    private companion object {
        const val WIDTH = 420
        const val HEIGHT = 420
        const val X = 100
        const val Y = 60
    }
}
