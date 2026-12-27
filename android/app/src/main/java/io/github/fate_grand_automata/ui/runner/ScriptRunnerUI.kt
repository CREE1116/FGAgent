package io.github.fate_grand_automata.ui.runner

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.scripts.enums.ScriptModeEnum
import io.github.fate_grand_automata.ui.PreventRtl
import io.github.fate_grand_automata.ui.laplace.LaplaceIcons
import io.github.fate_grand_automata.ui.laplace.LaplaceLook
import io.github.fate_grand_automata.ui.laplace.WithMotion
import io.github.fate_grand_automata.ui.laplace.gem
import io.github.fate_grand_automata.ui.prefs.remember
import kotlinx.coroutines.flow.StateFlow

/**
 * What lies over the game: a button that can be moved, or the [line] during a run of the model.
 *
 * @param unit see [RunLineView]
 */
@Composable
fun ScriptRunnerUI(
    state: ScriptRunnerUIState,
    prefsCore: PrefsCore,
    completedRuns: StateFlow<Int>,
    updateState: (ScriptRunnerUIAction) -> Unit,
    onDrag: (Float, Float) -> Unit,
    enabled: Boolean,
    isRecording: Boolean,
    line: RunLineState? = null,
    unit: Float = 1f,
) {
    val hidePlayButton by prefsCore.hidePlayButton.remember()
    val script by prefsCore.scriptMode.remember()
    val completedRunsCount by completedRuns.collectAsState()

    PreventRtl {
        if (line != null) {
            WithMotion(prefsCore) { RunLineView(line, unit, enabled, isRecording, updateState) }
        } else {
            RunnerButtons(
                state = state,
                runs = completedRunsCount.takeIf {
                    script == ScriptModeEnum.Battle &&
                        state == ScriptRunnerUIState.Running
                },
                updateState = updateState,
                onDrag = onDrag,
                enabled = enabled,
                isRecording = isRecording,
                isHidden = hidePlayButton && script == ScriptModeEnum.Battle && state == ScriptRunnerUIState.Running,
            )
        }
    }
}

/**
 * @param runs how many were completed, or `null` if there is nothing to say about them
 * @param isHidden it can still be touched
 */
@Composable
fun RunnerButtons(
    state: ScriptRunnerUIState,
    runs: Int?,
    updateState: (ScriptRunnerUIAction) -> Unit,
    onDrag: (Float, Float) -> Unit,
    enabled: Boolean = true,
    isRecording: Boolean = false,
    isHidden: Boolean = false,
) = Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
    val dragModifier = Modifier.pointerInput(Unit) {
        detectDragGestures { change, dragAmount ->
            change.consume()
            onDrag(dragAmount.x, dragAmount.y)
        }
    }
    val isRunning = state == ScriptRunnerUIState.Running

    GemButton(
        icon = if (isRunning) LaplaceIcons.pause else LaplaceIcons.play,
        description = when (state) {
            ScriptRunnerUIState.Idle -> "start"
            is ScriptRunnerUIState.Paused -> "resume"
            ScriptRunnerUIState.Running -> "pause"
        },
        onClick = {
            updateState(
                when (state) {
                    ScriptRunnerUIState.Idle -> ScriptRunnerUIAction.Start
                    is ScriptRunnerUIState.Paused -> ScriptRunnerUIAction.Resume
                    ScriptRunnerUIState.Running -> ScriptRunnerUIAction.Pause
                },
            )
        },
        enabled = enabled,
        tint = if (isRunning && isRecording) RECORDING else Color.White,
        // The game can be seen through it
        alpha = if (isHidden) {
            0f
        } else if (isRunning) {
            .55f
        } else {
            1f
        },
        modifier = dragModifier.zIndex(1f).size(56.dp),
    ) {
        gem(LaplaceLook.gold, LaplaceLook.navy, LaplaceLook.lit)
        globe()
    }

    if (runs != null && !isHidden) {
        Text(
            "$runs",
            color = Color.White,
            fontFamily = LaplaceLook.serif(),
            fontSize = 14.sp,
            style = TextStyle(shadow = Shadow(LaplaceLook.night, Offset(0f, 1f), blurRadius = 6f)),
            modifier = Modifier.align(Alignment.Top).offset(x = (-14).dp),
        )
    }

    AnimatedVisibility(
        state is ScriptRunnerUIState.Paused,
        enter = fadeIn() + slideInHorizontally(),
        exit = fadeOut() + slideOutHorizontally(),
    ) {
        Row(Modifier.offset(x = (-6).dp)) {
            GemButton(
                LaplaceIcons.stop,
                "stop",
                onClick = { updateState(ScriptRunnerUIAction.Stop) },
                modifier = dragModifier.size(48.dp),
            ) { gem(LaplaceLook.silver, STOP, Color(0xFFF0C4CC)) }

            (state as? ScriptRunnerUIState.Paused)?.pausedStatus?.let {
                GemButton(
                    LaplaceIcons.log,
                    "status",
                    onClick = { updateState(ScriptRunnerUIAction.Status(it)) },
                    modifier = dragModifier.offset(x = (-4).dp).size(48.dp),
                ) { gem(LaplaceLook.silver, LaplaceLook.navy) }
            }
        }
    }
}

@Composable
private fun GemButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Color.White,
    alpha: Float = 1f,
    ground: DrawScope.() -> Unit,
) {
    val touches = remember { MutableInteractionSource() }
    val isPressed by touches.collectIsPressedAsState()

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .graphicsLayer {
                this.alpha = alpha
                scaleX = if (isPressed) .95f else 1f
                scaleY = scaleX
            }
            .clickable(touches, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Canvas(Modifier.fillMaxSize()) { ground() }
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(20.dp))
    }
}

/** A small one with its ring, behind the symbol */
private fun DrawScope.globe() {
    val radius = size.minDimension * .2f
    val sphere = Brush.radialGradient(
        listOf(Color(0xFF3C86CE), Color(0xFF0F3F7C), Color(0xFF071A36)),
        center - Offset(radius * .3f, radius * .45f),
        radius * 1.7f,
    )
    val ring = Size(radius * 3.1f, radius * 1.1f)
    val at = center - Offset(ring.width / 2, ring.height / 2)
    val line = Stroke(1.dp.toPx())

    rotate(-24f) { drawArc(LaplaceLook.lit, 180f, 180f, false, at, ring, alpha = .45f, style = line) }
    drawCircle(sphere, radius)
    drawCircle(LaplaceLook.lit, radius, alpha = .8f, style = Stroke(.8.dp.toPx()))
    rotate(-24f) { drawArc(LaplaceLook.onNightMuted, 0f, 180f, false, at, ring, style = line) }
}

private val RECORDING = Color(0xFFFFB4AB)
private val STOP = Brush.verticalGradient(listOf(Color(0xFFB8485C), Color(0xFF7E2437)))
