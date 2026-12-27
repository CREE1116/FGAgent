package io.github.fate_grand_automata.util

import android.app.Dialog
import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

val overlayType: Int
    get() {
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

fun Context.dayNightThemed() = ContextThemeWrapper(this, androidx.appcompat.R.style.Theme_AppCompat_DayNight_Dialog)

fun showOverlayDialog(context: Context, builder: AlertDialog.Builder.() -> Unit): AlertDialog {
    val alertDialog = AlertDialog.Builder(context.dayNightThemed())
        .apply(builder)
        .create()

    alertDialog.window?.setType(overlayType)
    alertDialog.show()

    return alertDialog
}

/** A window over the whole game that shows nothing but the [view]. The game around it gets darker. */
fun showOverlaySheet(context: Context, view: View, onDismiss: () -> Unit): Dialog {
    val sheet = Dialog(context, android.R.style.Theme_Translucent_NoTitleBar)
    sheet.setContentView(view)
    sheet.setOnDismissListener { onDismiss() }
    sheet.window?.run {
        setType(overlayType)
        setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(.6f)
        // The game hides them too, and they would come back with a window that doesn't
        WindowCompat.getInsetsController(this, decorView).run {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
    sheet.show()

    return sheet
}

/**
 * Used with MediaProjection so that we only get landscape images,
 * since the frame size can't be changed during a projection.
 */
fun DisplayMetrics.makeLandscape() = apply {
    // Retrieve images in Landscape
    if (heightPixels > widthPixels) {
        val temp = widthPixels
        widthPixels = heightPixels
        heightPixels = temp
    }
}
