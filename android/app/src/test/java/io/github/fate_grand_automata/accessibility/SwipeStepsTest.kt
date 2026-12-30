package io.github.fate_grand_automata.accessibility

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import io.github.lib_automata.Location
import kotlin.test.Test

class SwipeStepsTest {
    /** Real swipes on 3840x2160 that Android has cancelled at their end */
    private val ways = listOf(
        Location(3618, 1964) to Location(3618, 1160),
        Location(2420, 2000) to Location(2420, 1068),
        Location(1809, 982) to Location(1809, 580),
        Location(100, 200) to Location(173, 211),
    )

    @Test
    fun `no step goes nowhere`() {
        for ((start, end) in ways) {
            val path = listOf(start) + swipeSteps(start, end, 150)

            assertThat(path.zipWithNext().filter { (from, to) -> from == to }).isEmpty()
        }
    }

    @Test
    fun `the last step ends exactly where the swipe should`() {
        for ((start, end) in ways) assertThat(swipeSteps(start, end, 150).last()).isEqualTo(end)
    }

    @Test
    fun `a short way has only as many steps as pixels`() {
        assertThat(swipeSteps(Location(5, 5), Location(5, 2), 150))
            .containsExactly(Location(5, 4), Location(5, 3), Location(5, 2))
    }

    @Test
    fun `no way is no step`() {
        assertThat(swipeSteps(Location(5, 5), Location(5, 5), 150)).isEmpty()
    }
}
