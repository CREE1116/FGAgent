package io.github.fate_grand_automata.scripts.locations

import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.lib_automata.Location
import io.github.lib_automata.Region

interface IScriptAreaTransforms {
    val scriptArea: Region
    val isWide: Boolean
    val gameServer: GameServer
    val canLongSwipe: Boolean

    /**
     * How far what belongs to the left or right end of the screen is away from there on a screen longer than 18:9, where the game
     * leaves room for a camera. Measured at 2340x1080. The same is `INSET` of `MenuStage`
     */
    val edge get() = if (isWide) 171 else 0
    fun Location.xFromCenter(): Location
    fun Region.xFromCenter(): Region
    fun Location.xFromRight(): Location
    fun Region.xFromRight(): Region
    fun Location.yFromBottom(): Location
    fun Region.yFromBottom(): Region
}
