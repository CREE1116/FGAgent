package io.github.fate_grand_automata.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.fate_grand_automata.scripts.prefs.IGesturesPreferences
import io.github.fate_grand_automata.util.KnownException
import io.github.fate_grand_automata.util.RunLog
import io.github.lib_automata.GestureService
import io.github.lib_automata.Location
import io.github.lib_automata.Waiter
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Class to perform gestures using Android's [AccessibilityService].
 */
class AccessibilityGestures @Inject constructor(
    private val gesturePrefs: IGesturesPreferences,
    private val wait: Waiter,
) : GestureService {
    fun Path.moveTo(location: Location) = apply {
        moveTo(location.x.toFloat(), location.y.toFloat())
    }

    fun Path.lineTo(location: Location) = apply {
        lineTo(location.x.toFloat(), location.y.toFloat())
    }

    /**
     * On Android 7, swipe is like a flick.
     * If the swipe distance is too long, FGO won't detect it correctly and have occasional weird behaviour like sudden jumps
     */
    suspend fun swipe7(start: Location, end: Location) {
        val swipePath = Path()
            .moveTo(start)
            .lineTo(end)

        val swipeStroke = GestureDescription.StrokeDescription(
            swipePath,
            0,
            gesturePrefs.swipeDuration.inWholeMilliseconds,
        )
        performGesture(swipeStroke)

        wait(gesturePrefs.swipeWaitTime)
    }

    /**
     * Android 8+ swipe is precise due to use of continued gestures.
     *
     * Instead of swiping the whole distance as a single gesture,
     * it is split into multiple small swipes, which is similar to how events are sent if a real human is doing it.
     * There is a finger down delay, followed by multiple small swipe events, followed by a finger lift delay.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun swipe8(start: Location, end: Location) {
        val xDiff = (end.x - start.x).toFloat()
        val yDiff = (end.y - start.y).toFloat()
        val direction = atan2(xDiff, yDiff)
        var distanceLeft = sqrt(xDiff.pow(2) + yDiff.pow(2))

        val swipeDelay = 1L
        val swipeDuration = 1L

        val timesToSwipe = gesturePrefs.swipeDuration.inWholeMilliseconds / (swipeDelay + swipeDuration)
        val thresholdDistance = distanceLeft / timesToSwipe

        var from = start
        val mouseDownPath = Path().moveTo(start)

        var lastStroke = GestureDescription.StrokeDescription(
            mouseDownPath,
            0,
            200L,
            true,
        )
        // Without its first part, the rest has nothing to go on from
        if (!performGesture(lastStroke)) return

        while (distanceLeft > 0) {
            val distanceToScroll = minOf(thresholdDistance, distanceLeft)

            val x = (from.x + distanceToScroll * sin(direction)).roundToInt()
            val y = (from.y + distanceToScroll * cos(direction)).roundToInt()
            val to = Location(x, y)

            val swipePath = Path()
                .moveTo(from)
                .lineTo(to)

            lastStroke = lastStroke.continueStroke(
                swipePath,
                swipeDelay,
                swipeDuration,
                true,
            )
            if (!performGesture(lastStroke)) return

            from = to
            distanceLeft -= distanceToScroll
        }

        val mouseUpPath = Path().moveTo(from)

        lastStroke.continueStroke(
            mouseUpPath,
            1,
            400L,
            false,
        ).also {
            performGesture(it)
        }
    }

    override fun swipe(start: Location, end: Location) = runBlocking {
        Timber.d("swipe $start, $end")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            swipe8(start, end)
        } else {
            swipe7(start, end)
        }
    }

    override fun click(location: Location, times: Int) = runBlocking {
        val swipePath = Path().moveTo(location)

        val stroke = GestureDescription.StrokeDescription(
            swipePath,
            gesturePrefs.clickDelay.inWholeMilliseconds,
            gesturePrefs.clickDuration.inWholeMilliseconds,
        )

        Timber.d("click $location x$times")

        repeat(times) {
            performGesture(stroke)
        }

        wait(gesturePrefs.clickWaitTime)
    }

    /** @return whether it was done. It isn't tried again, as the game may have seen a part of it. */
    private suspend fun performGesture(stroke: GestureDescription.StrokeDescription): Boolean {
        val service = service()
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        return awaitAnswer((stroke.startTime + stroke.duration).milliseconds + ANSWER_WITHIN) { answer ->
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = answer(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = answer(false)
            }

            service.dispatchGesture(gesture, callback, null)
        }.also(::count)
    }

    private val refusals = Refusals()
    private var hasWorked = false

    /** One can fail, e.g. if the player touches the screen at the same time. */
    private fun count(isDone: Boolean) {
        val isHopeless = refusals.add(isDone)
        if (isDone) {
            if (!hasWorked) note("Android did the first touch of this run")
            hasWorked = true
            return
        }
        note("Android did not do a touch (${refusals.count} in a row)")
        if (isHopeless) throw KnownException(KnownException.Reason.TouchesRefused)
    }

    /** The player can read it in the settings. */
    private fun note(text: String) {
        Timber.w(text)
        RunLog.add(text)
    }

    /** Android may cut it off for a moment, e.g. after an update of the app. */
    private fun service(): TapperService {
        repeat(SERVICE_LOOKS) { i ->
            TapperService.instance?.let { return it }
            if (i == 0) note("The accessibility service is off or was cut off. Waiting for it")
            wait(SERVICE_WAIT, applyMultiplier = false)
        }

        throw KnownException(KnownException.Reason.AccessibilityStopped)
    }

    override fun close() {}

    private companion object {
        /** After the end of a gesture */
        val ANSWER_WITHIN = 3.seconds

        // Ten seconds
        const val SERVICE_LOOKS = 40
        val SERVICE_WAIT = 250.milliseconds
    }
}
