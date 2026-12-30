package io.github.fate_grand_automata.scripts.hud

import io.github.lib_automata.Location
import io.github.lib_automata.Pixels
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random

/** The pictures of the app that have to do with buffs, and screens to draw them on */
internal object BuffSamples {
    val icons = pictures("buffs")
    val words = pictures("buff_window", channels = 1)
    val reader = BuffIconReader(icons)
    val window = BuffWindowReader(reader, words)

    private fun pictures(name: String, channels: Int = 3) = File("../app/src/main/assets/Kr/$name").listFiles()!!
        .associate { it.nameWithoutExtension to BattleSamples.load(it, channels) }

    fun buff(name: String) = reader.named(name)

    private fun BuffIconReader.named(name: String) = name.split('-').let { (kinds, number) ->
        BuffIcon(number.toInt(), kinds.split('+').map { enumValueOf(it) })
    }

    fun layout(isWide: Boolean) = BattleHudLayout(
        isWide,
        listOf(148, 784, 1418).map { Location(it + if (isWide) 108 else 0, if (isWide) 1117 else 1158) },
        Location(2300, 1200),
        stageCountX = 1754,
    )

    /** @param noise what is behind everything */
    class Canvas(isWide: Boolean, noise: IntRange) {
        val width = if (isWide) 1560 else 1280
        private val data = Random(1).let { random ->
            ByteArray(width * 720 * 3) { random.nextInt(noise.first, noise.last).toByte() }
        }
        val screen get() = Pixels(width, 720, data)

        /** @param brightness skills dim the whole screen */
        fun icon(picture: Pixels, left: Double, top: Double, size: Double, brightness: Double = 1.0) {
            val step = picture.width / size
            for (y in ceil(top).toInt()..floor(top + size - 1).toInt()) {
                for (x in ceil(left).toInt()..floor(left + size - 1).toInt()) {
                    // The middle of the pixel. The icon is as blurred as on the screen already
                    val seen = STEPS.flatMap { dy ->
                        STEPS.map { dx ->
                            val (u, v) = ((x + dx - left) * step).toInt() to ((y + dy - top) * step).toInt()
                            List(3) { if (u < picture.width && v < picture.height) picture[u, v, it] else 0 }
                        }
                    }
                    if (seen.any { it.sum() == 0 }) continue
                    val i = (y * width + x) * 3
                    for (c in 0..2) data[i + c] = (seen.sumOf { it[c] } / seen.size * brightness).toInt().toByte()
                }
            }
        }

        fun word(name: String, left: Int, top: Int) {
            val picture = words.getValue(name)
            for (y in 0 until picture.height) {
                for (x in 0 until picture.width) {
                    data.fill(picture[x, y].toByte(), at(left + x, top + y), at(left + x + 1, top + y))
                }
            }
        }

        fun bright(xs: IntRange, ys: IntRange) = ys.forEach { data.fill(-1, at(xs.first, it), at(xs.last + 1, it)) }

        private fun at(x: Int, y: Int) = (y * width + x) * 3

        private companion object {
            val STEPS = listOf(0.375, 0.625)
        }
    }
}
