package io.github.fate_grand_automata.util

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.fate_grand_automata.scripts.fgagent.ScreenAlbum
import io.github.lib_automata.Pattern
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The screens at which the last runs got stuck, in `Android/data/<app>/cache/unknown_screens`. What is in there is in no backup of
 * Android, as it shows the account.
 */
@Singleton
class KeptScreens internal constructor(private val folder: File, private val now: () -> Date) : ScreenAlbum {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(File(context.externalCacheDir ?: context.cacheDir, "unknown_screens"), ::Date)

    override fun keep(picture: Pattern, run: String): String {
        folder.mkdirs()
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now())
        val file = File(folder, "$MARK${time}_$run.png")
        file.outputStream().use(picture::save)
        folder.listFiles {
            it.name.startsWith(MARK)
        }.orEmpty().sortedBy { it.name }.dropLast(COUNT).forEach(File::delete)

        return file.name
    }

    companion object {
        const val COUNT = 10
        private const val MARK = "unknown_"
    }
}
