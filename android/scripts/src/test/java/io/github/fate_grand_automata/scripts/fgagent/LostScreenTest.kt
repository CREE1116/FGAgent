package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.fgagent.AiScript.ExitReason
import io.github.fate_grand_automata.scripts.safety.ForbiddenTapException
import io.github.lib_automata.Pattern
import io.github.lib_automata.ScreenshotService
import io.github.lib_automata.ScriptAbortException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class LostScreenTest {
    private val screens = FakeScreens()
    private val copy = mockk<Pattern>(relaxUnitFun = true)
    private val screenshots = mockk<ScreenshotService> { every { takeScreenshot().copy() } returns copy }
    private val kept = mutableListOf<Pattern>()
    private var full = false
    private val lost = LostScreen(
        screens,
        screenshots,
        object : ScreenAlbum {
            override fun keep(picture: Pattern, run: String): String {
                if (full) throw IOException("No space left")
                kept += picture

                return "unknown.png"
            }
        },
    )

    private fun end(reason: ExitReason) = AiScript.ExitException(reason, 0, 0, 0, null, AiScript.Comebacks())

    @Test
    fun `a picture of the screen where the run was lost`() {
        lost.keep(end(ExitReason.ScreenLost(ScreenLostException("No known screen for 2m"))))

        assertEquals(listOf(copy), kept)
        assertContains(screens.log[0], "No known screen for 2m")
        // Where it happened
        assertContains(screens.log[0], "LostScreenTest.kt:")
        assertContains(screens.log[1], "unknown.png")
        verify(exactly = 1) { copy.close() }
    }

    @Test
    fun `mistakes of ours and forbidden taps are kept too`() {
        val ends = listOf(
            end(ExitReason.Unexpected(IllegalStateException())),
            end(ExitReason.NoSupport),
            ForbiddenTapException("Only the withdrawal"),
            IllegalStateException(),
        )
        ends.forEach(lost::keep)

        assertEquals(ends.size, kept.size)
    }

    @Test
    fun `a run that has ended as it should leaves no picture`() {
        for (e in listOf(
            ScriptAbortException(),
            end(ExitReason.Abort),
            end(ExitReason.Won),
            end(ExitReason.Defeated),
            end(ExitReason.OutOfAp),
            end(ExitReason.Repeated(3)),
            end(ExitReason.NotReady(IllegalStateException())),
        )) {
            lost.keep(e)
        }

        assertEquals(emptyList(), kept)
        assertEquals(emptyList(), screens.log)
    }

    @Test
    fun `it never hides why the run has ended`() {
        full = true
        lost.keep(end(ExitReason.NoSupport))
        verify(exactly = 1) { copy.close() }

        every { screenshots.takeScreenshot() } throws IllegalStateException("The recording was stopped")
        lost.keep(end(ExitReason.NoSupport))

        assertContains(screens.log[1], "No space left")
        assertContains(screens.log[3], "The recording was stopped")
    }
}
