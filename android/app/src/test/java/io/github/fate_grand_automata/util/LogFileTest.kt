package io.github.fate_grand_automata.util

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test

/** What is left of the log after the app was closed */
class LogFileTest {
    private val root = Files.createTempDirectory("log").toFile()
    private val folder = File(root, "log")

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun theNextStartGoesOnWithIt() {
        LogFile(folder).apply {
            add("one")
            add("two\nlines")
        }
        LogFile(folder).add("three")

        assertThat(LogFile(folder).last(2)).containsExactly("two / lines", "three")
        assertThat(File(folder, "run.log").readText()).isEqualTo("one\ntwo / lines\nthree\n")
    }

    @Test
    fun itDoesNotGrowForever() {
        val log = LogFile(folder, limit = 30)
        for (i in 1..20) log.add("line $i")

        assertThat(folder.list()!!.sorted()).containsExactly("run-before.log", "run.log")
        assertThat(folder.listFiles()!!.all { it.length() < 40 }).isEqualTo(true)
        // The older file comes first
        assertThat(log.last(6)).containsExactly(*(15..20).map { "line $it" }.toTypedArray())
    }

    @Test
    fun aRunGoesOnWithoutIt() {
        folder.writeText("There is a file where the folder should be")
        val log = LogFile(folder)
        log.add("one")

        assertThat(log.last(5)).isEmpty()
    }
}
