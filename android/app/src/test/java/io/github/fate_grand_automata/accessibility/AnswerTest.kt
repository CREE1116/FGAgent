package io.github.fate_grand_automata.accessibility

import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class AnswerTest {
    private fun await(send: (answer: (Boolean) -> Unit) -> Boolean) =
        runBlocking { awaitAnswer(300.milliseconds, send) }

    @Test
    fun `what Android says`() {
        for (isDone in listOf(true, false)) {
            val seen = runBlocking {
                awaitAnswer(5.seconds) { answer ->
                    thread {
                        Thread.sleep(20)
                        answer(isDone)
                    }
                    true
                }
            }

            assertTrue(seen == isDone)
        }
    }

    @Test
    fun `a gesture that is refused has no answer`() = assertFalse(await { false })

    /** The service was cut off during the gesture. The run stood still for good then. */
    @Test
    fun `an answer that never comes`() = assertFalse(await { true })

    @Test
    fun `an answer that comes too late does no harm`() {
        var late: ((Boolean) -> Unit)? = null

        assertFalse(
            await {
                late = it
                true
            },
        )
        late!!(true)
    }

    private val clock = TestTimeSource()
    private val refusals = Refusals(clock)

    private fun refuse(times: Int, each: Duration) = List(times) {
        refusals.add(isDone = false).also { clock += each }
    }

    /** That cancels all of our taps that come in this moment. */
    @Test
    fun `the player touches the screen`() = assertFalse(refuse(times = 25, each = 100.milliseconds).any { it })

    @Test
    fun `a phone that takes no touches`() =
        assertEquals(listOf(false, false, false, false, false, true), refuse(times = 6, each = 3.seconds))

    @Test
    fun `one that is done starts it anew`() {
        refuse(times = 5, each = 5.seconds)
        refusals.add(isDone = true)

        assertFalse(refuse(times = 5, each = 5.seconds).any { it })
    }
}
