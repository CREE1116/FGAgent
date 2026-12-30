package io.github.fate_grand_automata.scripts.hud

import io.github.fate_grand_automata.scripts.fgagent.RunActivity
import io.github.fate_grand_automata.scripts.fgagent.RunLine
import io.github.lib_automata.Location
import io.github.lib_automata.Pixels
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pictures of battles with what FGAgent reads from them (`python -m harness.port_samples`).
 *
 * Set the environment variable `BATTLE_HUD_SAMPLES` to a folder to use other samples than the ones in the folder of the tests.
 */
object BattleSamples {
    /** One line of `expected.tsv` */
    class Sample(line: String) {
        private val columns = line.split('\t')
        val file = columns[0]
        val layout = parseLayout(columns[1])
        val hud = columns[2]
        val skills = columns[3]
        val cards = columns[4]
        val owners = columns[5]
        val isSameWave = columns[6] == "same"
        val battle = columns[7]

        private val uncovered by lazy { load(folder.resolve(file)) }
        val picture get() = uncovered.covered(RunActivity.Battle)

        override fun toString() = file
    }

    val folder = File(System.getenv("BATTLE_HUD_SAMPLES") ?: "src/test/resources/battle-hud")

    val all by lazy { local(folder.resolve("expected.tsv")).readLines().map { Sample(it) } }

    val numbers = NumberReader { char ->
        val name = mapOf(',' to "comma", '%' to "percent", '/' to "slash", '(' to "open", ')' to "close")[char]
        asset("Kr/battle_digits/${name ?: char}.png")
    }

    /** An image of the app, in gray */
    fun asset(path: String): Pixels {
        val file = File("../app/src/main/assets/$path")
        if (ImageIO.read(file).raster.numBands < 3) return load(file, channels = 1)
        val gray = GrayImage.of(load(file))

        return Pixels(gray.width, gray.height, ByteArray(gray.values.size) { gray.values[it].toInt().toByte() })
    }

    /**
     * Crops of screenshots show a real account. So they are not in git, and a test
     * that needs them is skipped where their folder is missing.
     */
    fun local(file: File): File {
        assumeTrue(file.parentFile.isDirectory) { "${file.parentFile} is not on this PC" }

        return file
    }

    /** The shape of our line over the game on the pictures of whole screens, which show none without it */
    var cover: ((during: RunActivity) -> RunLine.Shape)? = null

    /** @param during when a run sees such a screen */
    fun screen(file: File, during: RunActivity) = load(file).covered(during)

    private fun Pixels.covered(during: RunActivity): Pixels {
        val shape = cover?.invoke(during) ?: return this
        val unit = height.toFloat() / RunLine.UNITS
        val edge = (RunLine.LIGHT * unit).roundToInt()
        val line = RunLine(width / unit)
        val center = line.center(shape)
        val columns = line.left(shape)..line.right(shape, hasWins = true)
        val data = data.copyOf()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (right, down) = x / unit to y / unit
                val isButton = shape.isRound && abs(right - center) <= RunLine.RADIUS &&
                    down <= RunLine.MIDDLE + RunLine.RADIUS
                val isLine = isButton || (right in columns && down <= shape.height)
                if (!isLine) {
                    val isLit = minOf(x, y, minOf(width - 1 - x, height - 1 - y)) < edge
                    if (isLit) {
                        for (alpha in lights(x, y, edge)) {
                            for (c in 0..2) {
                                val i = (y * width + x) * 3 + c
                                val old = data[i].toInt() and 0xFF
                                data[i] = (old + (LIGHT[c] - old) * alpha).toInt().toByte()
                            }
                        }
                    }
                    continue
                }
                // As much like letters as anything can be
                val color = if (x / 3 % 2 == 0 && y in 8..24) 255 else 20
                for (c in 0..2) data[(y * width + x) * 3 + c] = color.toByte()
            }
        }

        return Pixels(width, height, data)
    }

    /** Blue first */
    private val LIGHT = intArrayOf(255, 215, 122)

    /** The windows at two edges lie over each other in the corners. */
    private fun Pixels.lights(x: Int, y: Int, edge: Int) =
        listOf(x, y, width - 1 - x, height - 1 - y).filter { it < edge }.map {
            RunLine.LIGHT_ALPHA * (edge - it - .5f) /
                edge
        }

    fun load(file: File, channels: Int = 3): Pixels {
        val raster = ImageIO.read(file).raster

        return Pixels(
            raster.width,
            raster.height,
            ByteArray(raster.width * raster.height * channels) { i ->
                // ImageIO has red first
                val band = channels - 1 - i % channels
                raster.getSample(i / channels % raster.width, i / channels / raster.width, band).toByte()
            },
        )
    }

    private fun parseLayout(text: String): BattleHudLayout {
        val values = text.split(' ').map { it.toInt() }
        val points = values.subList(1, 9).chunked(2) { (x, y) -> Location(x, y) }

        return BattleHudLayout(
            isWide = values[0] == 1,
            firstSkills = points.take(3),
            attack = points[3],
            stageCountX = values[9],
        )
    }
}
