package io.github.lib_automata

import javax.inject.Inject

interface Clicker {
    operator fun invoke(location: Location, times: Int = 1)
}

/** Does not wait while the script is paused. Whoever uses it does that first, and then looks at the screen again. */
class RealClicker @Inject constructor(
    private val gestureService: GestureService,
    private val transform: Transformer,
) : Clicker {
    override fun invoke(location: Location, times: Int) {
        gestureService.click(transform.toScreen(location), times)
    }
}
