package io.github.fate_grand_automata.runner

import android.app.Service
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.GradientDrawable.Orientation
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import dagger.hilt.android.scopes.ServiceScoped
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.scripts.fgagent.RunLine
import io.github.fate_grand_automata.ui.laplace.LaplaceLook
import io.github.fate_grand_automata.util.DisplayHelper
import io.github.fate_grand_automata.util.overlayType
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * A thin light at the four edges of the screen for as long as the run uses the game. It goes out while the run is paused.
 *
 * It only shows that. These are four narrow windows that let touches through, as Android doesn't pass on touches below a window
 * over the whole screen that covers too much.
 */
@ServiceScoped
class EdgeLight @Inject constructor(
    private val service: Service,
    private val windowManager: WindowManager,
    private val display: DisplayHelper,
    private val prefsCore: PrefsCore,
) {
    private enum class Edge(val gravity: Int, val inwards: Orientation) {
        Top(Gravity.TOP, Orientation.TOP_BOTTOM),
        Bottom(Gravity.BOTTOM, Orientation.BOTTOM_TOP),
        Left(Gravity.START, Orientation.LEFT_RIGHT),
        Right(Gravity.END, Orientation.RIGHT_LEFT),
    }

    private var views = emptyList<View>()

    fun show() {
        if (views.isNotEmpty() || !Settings.canDrawOverlays(service)) return

        val width = display.metrics.let { minOf(it.widthPixels, it.heightPixels) } * RunLine.LIGHT / RunLine.UNITS
        val lit = LaplaceLook.lit.toArgb()
        try {
            for (edge in Edge.entries) {
                val view = View(service).apply {
                    background =
                        GradientDrawable(edge.inwards, intArrayOf(lit, Color.TRANSPARENT))
                }
                windowManager.addView(view, window(edge, width.roundToInt()))
                views += view
            }
        } catch (e: Exception) {
            // Like the button, but nobody needs the light
            Timber.w(e, "Failed to add the light at the edges")
            hide()
            return
        }
        if (moves()) views.first().post(::breathe)
    }

    fun hide() {
        val shown = views
        views = emptyList()
        for (view in shown) {
            runCatching { windowManager.removeView(view) }
                .onFailure { Timber.w(it, "Failed to remove the light at the edges") }
        }
    }

    /** The same as for everything else that moves, see `WithMotion` */
    private fun moves() = prefsCore.animations.get() &&
        Settings.Global.getFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0

    /** In few steps, so that the screen isn't drawn more often than the game needs it */
    private fun breathe() {
        val first = views.firstOrNull() ?: return
        val turn = SystemClock.uptimeMillis() % BREATH_MS * 2 * PI / BREATH_MS
        val light = (MIN_LIGHT + (1 - MIN_LIGHT) * (1 + cos(turn)) / 2).toFloat()
        for (view in views) view.alpha = light

        first.postDelayed(::breathe, STEP_MS)
    }

    private fun window(edge: Edge, thickness: Int) = WindowManager.LayoutParams().apply {
        val isFlat = edge == Edge.Top || edge == Edge.Bottom
        type = overlayType
        format = PixelFormat.TRANSLUCENT
        flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        width = if (isFlat) WindowManager.LayoutParams.MATCH_PARENT else thickness
        height = if (isFlat) thickness else WindowManager.LayoutParams.MATCH_PARENT
        gravity = edge.gravity
        alpha = RunLine.LIGHT_ALPHA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
        }
    }

    private companion object {
        const val BREATH_MS = 4_000L
        const val STEP_MS = 80L
        const val MIN_LIGHT = 0.45
    }
}
