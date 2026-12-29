package io.github.fate_grand_automata.ui.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.fate_grand_automata.R
import io.github.fate_grand_automata.ui.laplace.LaplaceLook
import io.github.fate_grand_automata.ui.laplace.gem
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

// What stands on the plate of the [LaplaceSheet]

@Composable
internal fun About(text: String) =
    Text(text, color = LaplaceLook.ink, style = BODY, modifier = Modifier.padding(bottom = 7.dp))

@Composable
internal fun Note(text: String) =
    Text(text, color = LaplaceLook.muted, style = SMALL, modifier = Modifier.padding(vertical = 5.dp))

@Composable
internal fun Problem(text: String) =
    Text(text, color = LaplaceLook.bad, style = SMALL, modifier = Modifier.padding(vertical = 5.dp))

/** Something to know beside the run. @param button what can be done about it, or `null` */
@Composable
internal fun Notice(text: String, button: String? = null, onClick: () -> Unit = {}) = Row(
    verticalAlignment = Alignment.CenterVertically,
    modifier = Modifier
        .fillMaxWidth()
        .padding(bottom = 6.dp)
        .background(LaplaceLook.ice, RoundedCornerShape(4.dp))
        .heightIn(min = 36.dp)
        .padding(start = 10.dp),
) {
    Text(text, color = LaplaceLook.ink, style = SMALL, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
    if (button != null) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 44.dp)
                .padding(horizontal = 14.dp),
        ) {
            Text(button, color = LaplaceLook.blue, fontFamily = LaplaceLook.serif(), style = SMALL)
        }
    }
}

/** One line of what is set */
@Composable
internal fun Fact(name: String, value: String) {
    Rule()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(horizontal = 1.dp, vertical = 2.dp),
    ) {
        Text(name, color = LaplaceLook.muted, style = SMALL)
        Text(
            value,
            color = LaplaceLook.ink,
            fontFamily = LaplaceLook.serif(),
            style = SMALL,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

/** One of several, of which only one goes */
@Composable
internal fun Choice(text: String, isPicked: Boolean, onPick: () -> Unit) {
    Rule()
    Mark(text, isPicked, Modifier.selectable(isPicked, role = Role.RadioButton, onClick = onPick))
}

/** Something that is on or off */
@Composable
internal fun Toggle(text: String, isOn: Boolean, onChange: (Boolean) -> Unit) {
    Rule()
    Mark(text, isOn, Modifier.toggleable(isOn, role = Role.Checkbox, onValueChange = onChange))
}

@Composable
private fun Mark(text: String, isOn: Boolean, modifier: Modifier) = Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
    modifier = Modifier.fillMaxWidth().then(modifier).heightIn(min = 44.dp).padding(vertical = 3.dp),
) {
    Box(
        Modifier.size(20.dp).drawBehind {
            if (isOn) {
                gem(LaplaceLook.gold, LaplaceLook.button)
            } else {
                gem(LaplaceLook.silver, LaplaceLook.ice, LaplaceLook.innerEdge)
            }
        },
    )
    Text(text, color = LaplaceLook.ink, style = SMALL)
}

/** A number between two buttons. Holding one of them goes on, faster and faster. */
@Composable
internal fun Counter(
    name: String,
    value: Int,
    range: IntRange,
    text: @Composable (Int) -> String = { "$it" },
    onChange: (Int) -> Unit,
) {
    Rule()
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(name, color = LaplaceLook.muted, style = SMALL, modifier = Modifier.weight(1f))
        Step("−", stringResource(R.string.laplace_fewer, name), value > range.first) { onChange(value - 1) }
        Text(
            text(value),
            color = LaplaceLook.ink,
            fontFamily = LaplaceLook.serif(),
            style = BODY,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.widthIn(min = 32.dp),
        )
        Step("+", stringResource(R.string.laplace_more, name), value < range.last) { onChange(value + 1) }
    }
}

@Composable
private fun Step(sign: String, description: String, isEnabled: Boolean, onStep: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val isPressed by touches.collectIsPressedAsState()
    var isHeld by remember { mutableStateOf(false) }
    val step by rememberUpdatedState(onStep)

    LaunchedEffect(isHeld, isPressed, isEnabled) {
        if (!isPressed) isHeld = false
        var pause = SLOWEST
        while (isHeld && isEnabled) {
            step()
            delay(pause)
            pause = (pause * .95).coerceAtLeast(FASTEST)
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .combinedClickable(
                touches,
                ripple(),
                enabled = isEnabled,
                role = Role.Button,
                onLongClick = { isHeld = true },
                onClick = onStep,
            )
            .semantics { contentDescription = description }
            .size(44.dp, 38.dp),
    ) {
        Text(
            sign,
            color = if (isEnabled) LaplaceLook.blue else LaplaceLook.rule,
            fontSize = 22.sp,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

@Composable
private fun Rule() = HorizontalDivider(color = LaplaceLook.rule, thickness = 1.dp)

private val SLOWEST = 120.milliseconds
private val FASTEST = 20.milliseconds

internal val BODY = TextStyle(
    fontSize = 14.sp,
    lineHeight = 21.sp,
    lineBreak = LineBreak.Paragraph.copy(wordBreak = LineBreak.WordBreak.Phrase),
)
internal val SMALL = BODY.copy(fontSize = 13.sp, lineHeight = 18.sp)
