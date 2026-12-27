package io.github.fate_grand_automata.scripts.hud

import io.github.lib_automata.Location

/**
 * Where the numbers and gauges of the battle screen are, in script coordinates. Measured on Korean 1080p screenshots.
 *
 * Each number is placed next to something that has known coordinates on wide screens too. What differs there comes
 * from the only wide Korean screenshot in `docs/reference-images`, and reads the same at 2340x1080. [NumberReader]
 * expects exactly the sizes given here.
 *
 * @param firstSkills where a tap uses the first skill of each ally
 * @param attack where a tap hits the Attack button
 * @param stageCountX left end of the wave counter
 */
class BattleHudLayout(
    private val isWide: Boolean,
    private val firstSkills: List<Location>,
    attack: Location,
    private val stageCountX: Int,
) {
    /**
     * The part of the Attack button that a tap hits on a 16:9 screen. On wide ones it hits another part, so everything that is
     * measured from the button has to use this instead.
     */
    val attackButton = attack + if (isWide) Location(30, -10) else Location()

    /** The part of the icon of the first skill that a tap hits on a 16:9 screen, like [attackButton] */
    fun firstSkill(slot: Int): Pair<Double, Double> {
        val (x, y) = firstSkills[slot]

        return if (isWide) Pair(x - 8.0, y - 2.5) else Pair(x.toDouble(), y.toDouble())
    }

    /** The whole icon with its frame, and a little more on each side */
    fun skillIcon(slot: Int, skill: Int) = status(slot, 176.0 * skill - 73, -72.0, 146.0, 146.0)

    /** Six digits, right-aligned */
    fun allyHp(slot: Int) = status(slot, 263.6, 82.7, 180.0, 52.0)

    /** Three digits and the "%", right-aligned */
    fun allyNp(slot: Int) = status(slot, 308.3, 154.7, 126.0, 44.0)

    /** Eight digits, right-aligned over the end of the HP bar */
    fun enemyHp(slot: Int) = enemy(slot, 204.8, 78.6, 242.0, 57.2)

    /** Square around the class icon; its diamond-shaped outline glows on the targeted enemy */
    fun enemyIcon(slot: Int) = enemy(slot, 8.0, 6.0, 160.0, 160.0)

    /** Left end of the HP bar, the last part to empty */
    fun enemyHpBar(slot: Int) = enemy(slot, 174.0, 78.0, 20.0, 8.0)

    /** Strip under the HP bar that holds one diamond per remaining break */
    fun enemyBreaks(slot: Int) = enemy(slot, 150.0, 106.0, 170.0, 38.0)

    /** Inside of one arrow of the charge gauge; the gauge grows to the right */
    fun enemyChargePip(slot: Int, pip: Int) = enemy(slot, 342 + 33.2 * pip, 148.0, 12.0, 16.0)

    /** The number in brackets above "TOTAL", centered */
    val stars = HudArea(attackButton.x - 169.7, attackButton.y + if (isWide) 117.1 else 157.1, 74.7, 35.2)

    /** The "1/3" next to "BATTLE", centered on the slash */
    val wave = HudArea(stageCountX + (if (isWide) 1.1 else 8.1), 22.5, 102.4, 52.8)

    private fun status(slot: Int, x: Double, y: Double, width: Double, height: Double): HudArea {
        val (left, top) = firstSkill(slot)

        return HudArea(left + x, top + y, width, height)
    }

    private fun enemy(slot: Int, x: Double, y: Double, width: Double, height: Double) =
        HudArea(500 * slot + (if (isWide) 156 else 0) + x, y, width, height)
}
