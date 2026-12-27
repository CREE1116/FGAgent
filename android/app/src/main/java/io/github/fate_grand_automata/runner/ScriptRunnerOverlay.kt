package io.github.fate_grand_automata.runner

import android.annotation.SuppressLint
import android.app.Service
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.ComposeView
import dagger.hilt.android.scopes.ServiceScoped
import io.github.fate_grand_automata.di.script.ScriptComponentBuilder
import io.github.fate_grand_automata.prefs.core.CompletedRunsHolder
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.scripts.fgagent.RunLine
import io.github.fate_grand_automata.ui.highlight.HighlightManager
import io.github.fate_grand_automata.ui.runner.RunLineState
import io.github.fate_grand_automata.ui.runner.ScriptRunnerUI
import io.github.fate_grand_automata.ui.runner.ScriptRunnerUIAction
import io.github.fate_grand_automata.ui.runner.ScriptRunnerUIState
import io.github.fate_grand_automata.ui.runner.ScriptRunnerUIStateHolder
import io.github.fate_grand_automata.util.DisplayHelper
import io.github.fate_grand_automata.util.FakedComposeView
import io.github.fate_grand_automata.util.ScriptState
import io.github.fate_grand_automata.util.overlayType
import io.github.lib_automata.Location
import io.github.lib_automata.Region
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.roundToInt

@ServiceScoped
class ScriptRunnerOverlay @Inject constructor(
    private val service: Service,
    private val display: DisplayHelper,
    private val windowManager: WindowManager,
    private val highlightManager: HighlightManager,
    private val prefsCore: PrefsCore,
    private val completedRunsHolder: CompletedRunsHolder,
    private val uiStateHolder: ScriptRunnerUIStateHolder,
    private val scriptManager: ScriptManager,
    private val screenshotServiceHolder: ScreenshotServiceHolder,
    private val scriptComponentBuilder: ScriptComponentBuilder,
    private val button: OverlayButton,
    private val light: EdgeLight,
) {
    private val layout: ComposeView

    private val scriptCtrlBtnLayoutParams = WindowManager.LayoutParams().apply {
        type = overlayType
        format = PixelFormat.TRANSLUCENT
        flags =
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        width = WindowManager.LayoutParams.WRAP_CONTENT
        height = WindowManager.LayoutParams.WRAP_CONTENT
        @SuppressLint("RtlHardcoded")
        gravity = Gravity.LEFT or Gravity.TOP
        x = 0
        y = 0
        windowAnimations = android.R.style.Animation_Toast
    }

    private val usualInsets =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) scriptCtrlBtnLayoutParams.fitInsetsTypes else 0

    init {
        require(service is ScriptRunnerService)

        layout = FakedComposeView(service) {
            val state = uiStateHolder.uiState
            val line = button.status?.takeIf { state != ScriptRunnerUIState.Idle }
                ?.let { RunLineState(runLine, it, button.scan, state) }
            // In the same frame, so that nobody sees the line at the place of the button
            SideEffect {
                if (line != null) hang(line) else stepBack()
                if (line != null && state == ScriptRunnerUIState.Running) light.show() else light.hide()
            }

            ScriptRunnerUI(
                state = state,
                prefsCore = prefsCore,
                completedRuns = completedRunsHolder.completedRuns,
                updateState = { act(it) },
                isRecording = uiStateHolder.isRecording,
                enabled = uiStateHolder.isPlayButtonEnabled,
                onDrag = { x, y -> onDrag(x, y) },
                line = line,
                unit = unit,
            )
        }.view

        // By default put the button on bottom-left corner
        val m = display.metrics
        scriptCtrlBtnLayoutParams.y = maxOf(m.widthPixels, m.heightPixels)
    }

    private fun setPlayBtnLocation(x: Int, y: Int) {
        val dragMaxLoc = getMaxBtnCoordinates()

        scriptCtrlBtnLayoutParams.x = x.coerceIn(0, dragMaxLoc.x)
        scriptCtrlBtnLayoutParams.y = y.coerceIn(0, dragMaxLoc.y)
    }

    private fun onDrag(x: Float, y: Float) {
        val targetX = scriptCtrlBtnLayoutParams.x + x.roundToInt()
        val targetY = scriptCtrlBtnLayoutParams.y + y.roundToInt()

        setPlayBtnLocation(targetX, targetY)

        windowManager.updateViewLayout(layout, scriptCtrlBtnLayoutParams)
    }

    /** Where the user had the button before [hang] */
    private var home: Location? = null

    /** In pixels, see [RunLine] */
    private val unit get() = display.metrics.let { minOf(it.widthPixels, it.heightPixels) } / RunLine.UNITS.toFloat()
    private val screenWidth get() = display.metrics.let { maxOf(it.widthPixels, it.heightPixels) }
    private val runLine get() = RunLine(screenWidth / unit)

    /**
     * What the run reads from the screen would be covered at the usual place, and the game has a button there. So during a run of
     * the model everything is on one line at the upper edge. Its right end is what stays when it changes its length.
     *
     * The window gets the size of the line, because Android gives those that wrap their content no more than 320 dp at first, and
     * Compose takes that.
     */
    private fun hang(line: RunLineState) {
        val x = (screenWidth - line.right * unit).roundToInt()
        val width = ((line.right - line.left) * unit).roundToInt()
        val height = (line.height * unit).roundToInt()
        val isThere = scriptCtrlBtnLayoutParams.let { it.x == x && it.width == width && it.height == height }
        if (home != null && isThere) return

        home = home ?: Location(scriptCtrlBtnLayoutParams.x, scriptCtrlBtnLayoutParams.y)
        scriptCtrlBtnLayoutParams.run {
            this.width = width
            this.height = height
            @SuppressLint("RtlHardcoded")
            gravity = Gravity.RIGHT or Gravity.TOP
            this.x = x
            y = 0
            flags = flags or WHOLE_SCREEN
        }
        fitInsets(false)
        if (shown) windowManager.updateViewLayout(layout, scriptCtrlBtnLayoutParams)
    }

    private fun stepBack() {
        val home = home ?: return
        this.home = null

        scriptCtrlBtnLayoutParams.run {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            @SuppressLint("RtlHardcoded")
            gravity = Gravity.LEFT or Gravity.TOP
            x = home.x
            y = home.y
            flags = flags and WHOLE_SCREEN.inv()
        }
        fitInsets(true)
        if (shown) windowManager.updateViewLayout(layout, scriptCtrlBtnLayoutParams)
    }

    /** The line has a place on the picture of the screen, which also shows what is behind a camera or a bar of the system. */
    private fun fitInsets(isOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            scriptCtrlBtnLayoutParams.layoutInDisplayCutoutMode = if (isOn) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scriptCtrlBtnLayoutParams.fitInsetsTypes = if (isOn) usualInsets else 0
        }
    }

    private fun restorePlayButtonLocation() {
        prefsCore.playBtnLocation.get().let { location ->
            // top-left corner is fallback value. ignore
            if (location != Location()) {
                setPlayBtnLocation(location.x, location.y)
            }
        }
    }

    private fun savePlayButtonLocation() {
        prefsCore.playBtnLocation.set(home ?: Location(scriptCtrlBtnLayoutParams.x, scriptCtrlBtnLayoutParams.y))
    }

    private var shown = false

    private val window = object : OverlayButton.Window {
        override val area
            get(): Region {
                val (x, y) = IntArray(2).also(layout::getLocationOnScreen)

                return Region(x, y, layout.width.coerceAtLeast(1), layout.height.coerceAtLeast(1))
            }

        override fun letTouchesThrough(isOn: Boolean) {
            layout.post {
                scriptCtrlBtnLayoutParams.run {
                    alpha = if (isOn) 0f else 1f
                    flags = if (isOn) {
                        flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    } else {
                        flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    }
                }
                if (shown) windowManager.updateViewLayout(layout, scriptCtrlBtnLayoutParams)
            }
        }
    }

    fun show() {
        if (!shown && Settings.canDrawOverlays(service)) {
            restorePlayButtonLocation()

            highlightManager.show()

            try {
                windowManager.addView(layout, scriptCtrlBtnLayoutParams)
            } catch (e: Exception) {
                // The overlay permission can be revoked between the check above and this call,
                // and some ROMs reject the window for their own reasons. Either way it isn't
                // worth taking the service down over.
                Timber.e(e, "Failed to add the play button overlay")
                highlightManager.hide()
                return
            }

            shown = true
            button.window = window
        }
    }

    fun hide() {
        if (shown) {
            savePlayButtonLocation()

            // Don't gate this on canDrawOverlays: if the user revokes the permission while
            // the overlay is up, we still have to take the views down or they leak.
            runCatching { windowManager.removeView(layout) }
                .onFailure { Timber.w(it, "Failed to remove the play button overlay") }
            light.hide()
            highlightManager.hide()

            shown = false
            button.window = null
        }
    }

    /**
     * Returns the maximum values of (X, Y) coordinates the [layout] can take.
     */
    private fun getMaxBtnCoordinates(): Location {
        val m = display.metrics

        val x = m.widthPixels - layout.measuredWidth
        val y = m.heightPixels - layout.measuredHeight

        return Location(x, y)
    }

    private fun act(action: ScriptRunnerUIAction) {
        when (action) {
            ScriptRunnerUIAction.Pause, ScriptRunnerUIAction.Resume -> {
                scriptManager.pause(ScriptManager.PauseAction.Toggle)
            }

            ScriptRunnerUIAction.Start -> {
                if (scriptManager.scriptState is ScriptState.Stopped) {
                    screenshotServiceHolder.screenshotService?.let {
                        scriptManager.startScript(service, it, scriptComponentBuilder)
                    }
                }
            }

            ScriptRunnerUIAction.Stop -> {
                if (scriptManager.scriptState is ScriptState.Started) {
                    scriptManager.stopScript()
                }
            }

            is ScriptRunnerUIAction.Status -> {
                scriptManager.showStatus(action.status)
            }
        }
    }

    private companion object {
        const val WHOLE_SCREEN =
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }
}
