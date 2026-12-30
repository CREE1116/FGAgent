package io.github.fate_grand_automata.util

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.github.lib_automata.Pattern
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Date
import java.util.GregorianCalendar
import kotlin.test.AfterTest
import kotlin.test.Test

/** Pictures of the screens at which a run got stuck */
class KeptScreensTest {
    private val root = Files.createTempDirectory("screens").toFile()
    private val folder = File(root, "unknown_screens")
    private val start = GregorianCalendar(2026, 11, 29, 19, 5, 7).time
    private var seconds = 0
    private val screens = KeptScreens(folder) { Date(start.time + 1000L * seconds++) }

    /** Can only be saved */
    private val picture =
        Proxy.newProxyInstance(Pattern::class.java.classLoader, arrayOf(Pattern::class.java)) { _, method, arguments ->
            check(method.name == "save")
            (arguments[0] as OutputStream).write(7)
        } as Pattern

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun theNameSaysWhenAndInWhichRun() {
        assertThat(screens.keep(picture, "AiStory")).isEqualTo("unknown_20261229_190507_AiStory.png")
        assertThat(
            File(folder, "unknown_20261229_190507_AiStory.png").readBytes().map {
                it.toInt()
            },
        ).containsExactly(7)
    }

    @Test
    fun onlyTheNewestOnesAreKept() {
        folder.mkdirs()
        File(folder, "other.txt").writeText("")
        val names = List(KeptScreens.COUNT + 3) { screens.keep(picture, "AiStory") }

        assertThat(
            folder.list()!!.sorted(),
        ).containsExactly("other.txt", *names.takeLast(KeptScreens.COUNT).toTypedArray())
    }
}
