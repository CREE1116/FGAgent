package io.github.fate_grand_automata.util

import timber.log.Timber
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the model did in the last runs, for the log in the settings. All of it is in a [LogFile] too, once that is open. */
object RunLog {
    private const val SIZE = 120
    private const val DATE = "yyyy-MM-dd "
    private val kept = ArrayDeque<String>()
    private var file: LogFile? = null

    val lines @Synchronized get() = kept.toList()

    /** Goes on with what the last runs have left there. */
    @Synchronized
    fun open(file: LogFile) {
        this.file = file
        kept.addAll(0, file.last(SIZE - kept.size).map { it.drop(DATE.length) })
    }

    @Synchronized
    fun add(text: String) {
        val line = "${SimpleDateFormat("${DATE}HH:mm:ss", Locale.ROOT).format(Date())} $text"
        if (kept.size == SIZE) kept.removeFirst()
        kept += line.drop(DATE.length)
        file?.add(line)
    }
}

/**
 * A log that is still there after the app was closed: `run.log` in [folder], and `run-before.log` with what was written before that
 * one began. They are for `python -m harness.checks log`.
 *
 * @param limit how large each of them may get, in bytes
 */
class LogFile(private val folder: File, private val limit: Long = 1_000_000) {
    private val now = File(folder, "run.log")
    private val before = File(folder, "run-before.log")

    /** A full disk must not end a run. */
    fun add(line: String) = try {
        folder.mkdirs()
        if (now.length() >= limit) {
            before.delete()
            now.renameTo(before)
        }
        // Every entry is one line there
        now.appendText(line.replace("\n", " / ") + "\n")
    } catch (e: IOException) {
        Timber.w(e, "The log can't be written")
    }

    fun last(count: Int): List<String> = try {
        listOf(before, now).filter { it.isFile }.flatMap { it.readLines() }.takeLast(count)
    } catch (e: IOException) {
        Timber.w(e, "The log can't be read")
        emptyList()
    }
}
