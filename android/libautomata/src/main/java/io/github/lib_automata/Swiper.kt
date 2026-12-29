package io.github.lib_automata

import javax.inject.Inject

interface Swiper {
    /**
     * Swipes from one [Location] to another [Location].
     *
     * @param start the [Location] where the swipe should start
     * @param end the [Location] where the swipe should end
     */
    operator fun invoke(start: Location, end: Location)
}

class RealSwiper @Inject constructor(
    private val gestureService: GestureService,
    private val platformImpl: PlatformImpl,
    private val transform: Transformer,
) : Swiper {
    /** Where a swipe to [end] really stops */
    fun endOf(start: Location, end: Location): Location {
        val endX = lerp(
            start.x,
            end.x,
            platformImpl.prefs.swipeMultiplier,
        ).coerceAtLeast(0)

        val endY = lerp(
            start.y,
            end.y,
            platformImpl.prefs.swipeMultiplier,
        ).coerceAtLeast(0)

        return Location(endX, endY)
    }

    override fun invoke(start: Location, end: Location) {
        gestureService.swipe(
            transform.toScreen(start),
            transform.toScreen(endOf(start, end)),
        )
    }

    /**
     * linear interpolation
     */
    private fun lerp(start: Int, end: Int, fraction: Double) = (start + (end - start) * fraction).toInt()
}
