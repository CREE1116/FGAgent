package io.github.fate_grand_automata.scripts.hud

import io.github.fate_grand_automata.scripts.ai.BuffKind
import io.github.lib_automata.Pixels
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * What an icon says about a buff.
 *
 * @param number the game's own
 * @param kinds what it can stand for, the most frequent first
 */
data class BuffIcon(val number: Int, val kinds: List<BuffKind>) {
    val kind get() = kinds.first()

    override fun toString() = if (kind == BuffKind.OTHER) "$number" else "$kind"
}

/**
 * Tells which buffs the icons on the battle screen stand for: those under the HP bar of an enemy, those over the skills of an
 * ally, and those in the windows that list them.
 *
 * @param icons made by `harness/port_buffs.py`: the kinds with "+" between them, "-" and the number of the icon -> the picture.
 * What is black in them is not part of the icon.
 */
class BuffIconReader(icons: Map<String, Pixels>) {
    private class Icon(val buff: BuffIcon, val picture: Pixels) {
        /** By its left upper corner: whether four pixels belong to the icon, so that something between them does, too */
        private val isInside = BooleanArray(picture.width * picture.height) { i ->
            val (x, y) = i % picture.width to i / picture.width

            x + 1 < picture.width && y + 1 < picture.height && (0..1).all { dx ->
                (0..1).all { dy -> (0 until picture.channels).any { picture[x + dx, y + dy, it] > 0 } }
            }
        }

        fun covers(u: Double, v: Double): Boolean {
            if (u < 0 || v < 0 || u >= picture.width || v >= picture.height) return false

            return isInside[v.toInt() * picture.width + u.toInt()]
        }

        /** Some points all over the icon, for a first look */
        val points = (0 until LOOKS * LOOKS)
            .map { (it % LOOKS + 0.5) * picture.width / LOOKS to (it / LOOKS + 0.5) * picture.height / LOOKS }
            .filter { (u, v) -> covers(u - 0.5, v - 0.5) }
    }

    private val icons = icons.map { (name, picture) ->
        val (kinds, number) = name.split('-')

        Icon(BuffIcon(number.toInt(), kinds.split('+').map(BuffKind::valueOf)), picture)
    }

    /** All kinds that have an icon. Nobody can see whether a buff of another kind is there. */
    val visible = this.icons.flatMap { it.buff.kinds }.toSet() - BuffKind.OTHER

    /** @param screen the game area at 720p, in color */
    fun ofEnemy(screen: Pixels, layout: BattleHudLayout, slot: Int): List<BuffIcon> = buildList {
        var row = 0
        do {
            val icons = List(BattleHudLayout.ENEMY_BUFFS) {
                at(screen, layout.enemyBuff(slot, row * BattleHudLayout.ENEMY_BUFFS + it))
            }
            addAll(icons.filterNotNull())
            row++
        } while (icons.last() != null)
    }

    /** @param screen as for [ofEnemy] */
    fun ofAlly(screen: Pixels, layout: BattleHudLayout, slot: Int): List<BuffIcon> =
        (0 until BattleHudLayout.ALLY_BUFFS).mapNotNull { at(screen, layout.allyBuff(slot, it)) }

    private fun at(screen: Pixels, area: HudArea) =
        at(screen, area.x * SCRIPT_TO_IMAGE, area.y * SCRIPT_TO_IMAGE, area.width * SCRIPT_TO_IMAGE)

    /** `null` if there is no icon, or none that is known. All sizes are in pixels of [screen], less than one off. */
    fun at(screen: Pixels, left: Double, top: Double, size: Double): BuffIcon? {
        val found = icons
            .filter { firstLook(screen, left, top, size, it) >= MAYBE }
            .mapNotNull { icon ->
                SHIFTS.flatMap { dy -> SHIFTS.map { dx -> Placed(icon, left + dx, top + dy, size) } }
                    .map { it to correlation(screen, it) }
                    .filter { (_, likeness) -> likeness.shape >= MIN_SHAPE && likeness.all >= MIN_SCORE }
                    .maxByOrNull { (_, likeness) -> likeness.all }?.first
            }

        return (found.singleOrNull() ?: found.minByOrNull { unexplained(screen, it, found) })?.icon?.buff
    }

    private class Placed(val icon: Icon, val left: Double, val top: Double, size: Double) {
        private val scale = icon.picture.width / size
        val columns = ceil(left).toInt()..floor(left + size - 1).toInt()
        val rows = ceil(top).toInt()..floor(top + size - 1).toInt()

        /** Where the middle of a pixel of the screen is in the picture */
        fun u(x: Int) = (x + 0.5 - left) * scale - 0.5
        fun v(y: Int) = (y + 0.5 - top) * scale - 0.5
        fun covers(x: Int, y: Int) = icon.covers(u(x), v(y))

        /** Also next to the icon, where a pixel shows some of its edge and some of what is behind it */
        fun touches(x: Int, y: Int) = (-1..1).any { dy -> (-1..1).any { dx -> covers(x + dx, y + dy) } }
    }

    /**
     * How alike two pictures are, no matter how bright. 1 = the same.
     *
     * @param all with all colors together
     * @param shape without what the whole picture has in common, or something plain and yellow would look like a golden cup
     */
    private class Likeness(val all: Double, val shape: Double)

    /** Only at a few points, so it is fast. It costs the right icon up to 0.3. */
    private fun firstLook(screen: Pixels, left: Double, top: Double, size: Double, icon: Icon): Double {
        val scale = size / icon.picture.width
        val sums = Sums()
        for (point in icon.points) {
            val (x, y) = (left + point.first * scale).toInt() to (top + point.second * scale).toInt()
            if (x !in 0 until screen.width || y !in 0 until screen.height) return 0.0
            val (u, v) = (x + 0.5 - left) / scale - 0.5 to (y + 0.5 - top) / scale - 0.5
            if (!icon.covers(u, v)) continue
            for (channel in 0 until icon.picture.channels) {
                sums.add(screen[x, y, channel].toDouble(), icon.picture.between(u, v, channel))
            }
        }

        return ratio(sums.together, sums.first, sums.second)
    }

    /** Only what belongs to the icon counts. */
    private fun correlation(screen: Pixels, placed: Placed): Likeness {
        if (placed.columns.first < 0 || placed.columns.last >= screen.width) return NOTHING
        if (placed.rows.first < 0 || placed.rows.last >= screen.height) return NOTHING
        val sums = compare(screen, placed)
        val all = Sums().apply { sums.forEach(::add) }

        return Likeness(
            ratio(all.together, all.first, all.second),
            ratio(sums.sumOf { it.together }, sums.sumOf { it.first }, sums.sumOf { it.second }),
        )
    }

    /** By channel: the screen and the icon where that is */
    private fun compare(screen: Pixels, placed: Placed): List<Sums> {
        val picture = placed.icon.picture
        val sums = List(picture.channels) { Sums() }
        for (y in placed.rows) {
            for (x in placed.columns) {
                if (!placed.covers(x, y)) continue
                for (channel in 0 until picture.channels) {
                    sums[channel].add(
                        screen[x, y, channel].toDouble(),
                        picture.between(placed.u(x), placed.v(y), channel),
                    )
                }
            }
        }

        return sums
    }

    /**
     * How much of what varies on the screen is left over if the icon is there. Some icons are another one with something around
     * it, and each of the two looks right where it is itself. But the smaller one says nothing about what is around it.
     *
     * @param all that could be there. Where only others of them are, a plain color is expected.
     */
    private fun unexplained(screen: Pixels, placed: Placed, all: List<Placed>): Double {
        val icon = Sums().apply { compare(screen, placed).forEach(::add) }
        val around = List(screen.channels) { Sums() }
        for (y in all.minOf { it.rows.first }..all.maxOf { it.rows.last }) {
            for (x in all.minOf { it.columns.first }..all.maxOf { it.columns.last }) {
                if (placed.touches(x, y) || all.none { it.covers(x, y) }) continue
                around.forEachIndexed { channel, sums -> sums.add(screen[x, y, channel].toDouble(), 0.0) }
            }
        }

        return icon.first - icon.together * icon.together / icon.second + around.sumOf { it.first }
    }

    private fun ratio(together: Double, first: Double, second: Double) =
        if (first * second <= 1.0) 0.0 else together / sqrt(first * second)

    /** Of pairs of values */
    private class Sums {
        private var n = 0
        private var a = 0.0
        private var b = 0.0
        private var aa = 0.0
        private var bb = 0.0
        private var ab = 0.0

        /** How much each of them varies, and both at once */
        val first get() = if (n == 0) 0.0 else aa - a * a / n
        val second get() = if (n == 0) 0.0 else bb - b * b / n
        val together get() = if (n == 0) 0.0 else ab - a * b / n

        fun add(a: Double, b: Double) {
            n++
            this.a += a
            this.b += b
            aa += a * a
            bb += b * b
            ab += a * b
        }

        fun add(other: Sums) {
            n += other.n
            a += other.a
            b += other.b
            aa += other.aa
            bb += other.bb
            ab += other.ab
        }
    }

    private fun Pixels.between(u: Double, v: Double, channel: Int): Double {
        val (left, top) = floor(u).toInt() to floor(v).toInt()
        val (right, down) = u - left to v - top
        val upper = this[left, top, channel] * (1 - right) + this[left + 1, top, channel] * right
        val lower = this[left, top + 1, channel] * (1 - right) + this[left + 1, top + 1, channel] * right

        return upper * (1 - down) + lower * down
    }

    private companion object {
        val NOTHING = Likeness(0.0, 0.0)
        const val SCRIPT_TO_IMAGE = 0.5
        val SHIFTS = listOf(0.0, -0.5, 0.5)

        /** The right icon has 0.93 to 0.99 on the screen. That of another kind gets up to 0.85, if it doesn't mean the same. */
        const val MIN_SCORE = 0.9

        /** The right icon has 0.9 or more, a plain background with the same color up to 0.78 */
        const val MIN_SHAPE = 0.85

        /** For the first look. The background seldom gets that far. */
        const val MAYBE = 0.6
        const val LOOKS = 14
    }
}
