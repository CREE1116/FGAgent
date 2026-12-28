package io.github.fate_grand_automata.accessibility

import io.github.lib_automata.Location
import kotlin.math.roundToInt

/**
 * Where the finger goes on its way from [start] to [end], in up to [times] steps.
 *
 * Every step moves it by a pixel or more. Android cancels one that goes nowhere, and what comes after it is never done either:
 * the finger stays on the screen, and a list that was swiped at its end hangs there, pulled out of the screen.
 */
internal fun swipeSteps(start: Location, end: Location, times: Int): List<Location> {
    val steps = (1..times.coerceAtLeast(1)).map {
        val share = it.toDouble() / times.coerceAtLeast(1)

        Location(
            (start.x + (end.x - start.x) * share).roundToInt(),
            (start.y + (end.y - start.y) * share).roundToInt(),
        )
    }

    return (listOf(start) + steps).zipWithNext().filter { (from, to) -> from != to }.map { it.second }
}
