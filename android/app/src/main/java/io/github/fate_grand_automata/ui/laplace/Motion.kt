package io.github.fate_grand_automata.ui.laplace

import android.provider.Settings
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.ui.prefs.remember

/** Whether things move to their places. Otherwise they are there at once. */
val LocalMotion = compositionLocalOf { true }

/** The user can turn off all motion, here or for all of Android. */
@Composable
fun WithMotion(prefs: PrefsCore, content: @Composable () -> Unit) {
    val isOn by prefs.animations.remember()
    val resolver = LocalContext.current.contentResolver
    val isOnInAndroid = remember {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0
    }

    CompositionLocalProvider(LocalMotion provides (isOn && isOnInAndroid), content = content)
}

/** For all that moves on its own */
@Composable
fun <T> moving(millis: Int, easing: Easing = FastOutSlowInEasing): FiniteAnimationSpec<T> =
    if (LocalMotion.current) tween(millis, easing = easing) else snap()
