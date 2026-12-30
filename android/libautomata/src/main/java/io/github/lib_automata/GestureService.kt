package io.github.lib_automata

import kotlin.time.Duration.Companion.milliseconds

/**
 * Interface for classes which can perform gestures.
 */
interface GestureService : AutoCloseable {
    /**
     * Swipes from one [Location] to another [Location].
     *
     * @param start the [Location] where the swipe should start
     * @param end the [Location] where the swipe should end
     */
    fun swipe(start: Location, end: Location)

    /** The same without stopping at both ends, for something that stays where it is let go, like the handle of a scroll bar */
    fun slide(start: Location, end: Location) = swipe(start, end)

    /** Keeps the finger on [location] until the game takes it for a long touch, which it does somewhere from 0.7 to 0.9 seconds */
    fun hold(location: Location)

    /**
     * Clicks on a given [location].
     *
     * @param location the location to click on
     * @param times the number of times to click
     */
    fun click(location: Location, times: Int = 1)

    companion object {
        val LONG_TOUCH = 1200.milliseconds
    }
}
