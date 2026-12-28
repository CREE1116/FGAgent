package io.github.fate_grand_automata.accessibility

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Sends a gesture and waits until Android says what became of it. That answer never comes if the service was cut off in the
 * meantime, and the run would stand still for good.
 *
 * @param send gets what takes the answer. It returns `false` if Android refuses the gesture, and then there is no answer either
 * @return whether the gesture was done
 */
internal suspend fun awaitAnswer(limit: Duration, send: (answer: (Boolean) -> Unit) -> Boolean): Boolean =
    withTimeoutOrNull(limit) {
        suspendCancellableCoroutine { waiting ->
            if (!send { waiting.resume(it) }) waiting.resume(false)
        }
    } ?: false

/**
 * Tells a phone that takes none of our touches from a player who touches the screen: that cancels ours too, and many of them in a
 * moment if there are several taps in a row.
 */
internal class Refusals(private val clock: TimeSource = TimeSource.Monotonic) {
    private var since: TimeMark? = null

    /** In a row */
    var count = 0
        private set

    /** @return whether there is no hope left */
    fun add(isDone: Boolean): Boolean {
        if (isDone) {
            count = 0
            since = null
            return false
        }
        count++
        val first = since ?: clock.markNow().also { since = it }

        return count >= MIN_COUNT && first.elapsedNow() >= MIN_TIME
    }

    private companion object {
        const val MIN_COUNT = 6
        val MIN_TIME = 15.seconds
    }
}
