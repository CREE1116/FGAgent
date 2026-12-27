package io.github.fate_grand_automata.runner

import android.app.Dialog
import android.app.Service
import android.content.ClipboardManager
import dagger.hilt.android.scopes.ServiceScoped
import io.github.fate_grand_automata.prefs.core.PrefsCore
import io.github.fate_grand_automata.ui.laplace.WithMotion
import io.github.fate_grand_automata.ui.launcher.MessageSheet
import io.github.fate_grand_automata.util.FakedComposeView
import io.github.fate_grand_automata.util.set
import io.github.fate_grand_automata.util.showOverlaySheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.coroutines.resume

@ServiceScoped
class ScriptRunnerMessageBox @Inject constructor(
    private val service: Service,
    private val clipboardManager: ClipboardManager,
    private val notification: ScriptRunnerNotification,
    private val prefsCore: PrefsCore,
) {
    suspend fun show(title: String, message: String, error: Exception? = null) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                var dialog: Dialog? = null
                val sheet = FakedComposeView(service) {
                    WithMotion(prefsCore) {
                        MessageSheet(
                            title,
                            message,
                            onClose = { dialog?.dismiss() },
                            onCopy = error?.let {
                                {
                                    clipboardManager.set(service, it, about = "$title\n$message")
                                    dialog?.dismiss()
                                }
                            },
                        )
                    }
                }
                dialog = showOverlaySheet(service, sheet.view) {
                    sheet.close()
                    notification.hideMessage()
                    continuation.resume(true)
                }
            }
        }
    }
}
