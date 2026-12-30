package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.hud.BattleHudLayout
import io.github.lib_automata.Pixels

/**
 * Recognizes those in front on the battle screen: by the figure, and if that isn't certain, by the name below it.
 *
 * @param names `null` if the game has another language
 */
internal class BattleFigures(private val figures: FigureFinder, private val names: BattleNameReader?) {
    /**
     * @param name for [io.github.fate_grand_automata.scripts.ai.ServantTables.find], `null` if it isn't certain
     * @param closest whose face is the most similar, however little that is
     * @param isByName whether the figure alone didn't tell
     */
    class Seen(val name: String?, val closest: String, val isByName: Boolean = false)

    fun find(screen: Pixels, layout: BattleHudLayout, slot: Int): Seen {
        val (left, top) = layout.firstSkill(slot)
        val x = left * SCRIPT_TO_IMAGE
        val y = top * SCRIPT_TO_IMAGE
        val figure = figures.find(screen, x, y)
        if (figure.isSure) return Seen(figure.name, figure.name)

        val possible = names?.read(screen, layout.allyName(slot)).orEmpty()
        // Many names have several servants, like the ones of "알트리아"
        val named = figures.findAmong(screen, x, y, possible)?.takeIf { it.isSure }?.name
            // Without a picture of them
            ?: possible.singleOrNull()?.toString()

        return Seen(named, figure.name, isByName = named != null)
    }

    private companion object {
        const val SCRIPT_TO_IMAGE = 0.5
    }
}
