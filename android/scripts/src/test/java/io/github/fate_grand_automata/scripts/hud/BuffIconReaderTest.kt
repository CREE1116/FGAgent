package io.github.fate_grand_automata.scripts.hud

import io.github.lib_automata.Pixels
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.test.assertEquals

/** The icons of the app, drawn over noise like that of a battle */
class BuffIconReaderTest {
    private val names = BuffSamples.icons.keys.sorted()
    private val reader = BuffSamples.reader

    private fun screen(isWide: Boolean, vararg drawn: Pair<HudArea, String>) = BuffSamples.Canvas(isWide, 60..160).run {
        for ((area, name) in drawn) {
            icon(BuffSamples.icons.getValue(name), area.x / 2, area.y / 2, area.width / 2, brightness = 0.6)
        }
        screen
    }

    /** One that means the same may be taken for it. */
    @TestFactory
    fun `every icon of enemies and allies`() = names.withIndex().flatMap { (i, name) ->
        listOf(false, true).map { Triple(i, name, it) }
    }.map { (i, name, isWide) ->
        DynamicTest.dynamicTest("$name $isWide") {
            val layout = BuffSamples.layout(isWide)
            val (enemy, ally) = i % 3 to (i + 1) % 3
            val screen = screen(
                isWide,
                layout.enemyBuff(enemy, i % BattleHudLayout.ENEMY_BUFFS) to name,
                layout.allyBuff(ally, i % BattleHudLayout.ALLY_BUFFS) to name,
            )
            val kind = BuffSamples.buff(name).kind

            assertEquals(
                List(3) {
                    if (it ==
                        enemy
                    ) {
                        listOf(kind)
                    } else {
                        emptyList()
                    }
                },
                List(3) { slot -> reader.ofEnemy(screen, layout, slot).map { it.kind } },
            )
            assertEquals(
                List(3) {
                    if (it ==
                        ally
                    ) {
                        listOf(kind)
                    } else {
                        emptyList()
                    }
                },
                List(3) { slot -> reader.ofAlly(screen, layout, slot).map { it.kind } },
            )
        }
    }

    @Test
    fun `several side by side`() {
        val layout = BuffSamples.layout(isWide = false)
        val row = listOf("EVADE-305", "STUN-501", "GUTS-304", "EVADE-305")
        val screen = screen(false, *row.mapIndexed { i, name -> layout.enemyBuff(1, i) to name }.toTypedArray())

        assertEquals(row.map(BuffSamples::buff), reader.ofEnemy(screen, layout, 1))
    }

    @Test
    fun `more than fit into one row`() {
        val names = listOf("EVADE-305", "STUN-501", "GUTS-304")
        for (isWide in listOf(false, true)) {
            val layout = BuffSamples.layout(isWide)
            for (count in listOf(10, 12, 23)) {
                val all = List(count) { names[it % names.size] }
                val drawn = all.mapIndexed { i, name -> layout.enemyBuff(1, i) to name }

                assertEquals(
                    all.map(BuffSamples::buff),
                    reader.ofEnemy(screen(isWide, *drawn.toTypedArray()), layout, 1),
                )
            }
        }
    }

    /** What is behind the row may be as yellow as the icon of a golden cup. */
    @Test
    fun `a plain color is no icon`() {
        val layout = BuffSamples.layout(isWide = false)
        val screen = Pixels(
            1280,
            720,
            ByteArray(1280 * 720 * 3) { i -> (listOf(30, 95, 120)[i % 3] + i / 3 % 1280 % 7).toByte() },
        )

        assertEquals(
            emptyList(),
            (0..2).flatMap {
                reader.ofEnemy(screen, layout, it) +
                    reader.ofAlly(screen, layout, it)
            },
        )
    }

    /** Nobody saw icons there that decide a turn. Others can't be told without looking at every screen. */
    @TestFactory
    fun `no enemy of the saved battles dodges or is stunned`() = BattleSamples.all.map { sample ->
        DynamicTest.dynamicTest("$sample") {
            val found = (0..2).flatMap { reader.ofEnemy(sample.picture, sample.layout, it) }.map { it.kind.name }

            assertEquals(emptyList(), found.filter { it in DECISIVE })
        }
    }

    private companion object {
        val DECISIVE = setOf("EVADE", "INVULN", "SPECIAL_INVULN", "GUTS", "STUN", "CHARM", "SKILL_SEAL", "NP_SEAL")
    }
}
