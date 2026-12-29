package io.github.fate_grand_automata.scripts.fgagent.account

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

class ScanMemoryTest {
    private var time = 0L
    private val memory = ScanMemory { time }
    private val cards: Cards = emptyMap()

    private fun minutes(count: Int) {
        time += count * 60_000L
    }

    @Test
    fun `a stopped scan goes on with the same account`() {
        memory.open(Account())
        memory.add("levels", cards)
        minutes(5)
        memory.open(Account())
        assertNotNull(memory.list("levels"))

        val account = Account(qp = 5)
        memory.add(AccountPart.Servants, account)
        memory.open(account)
        assertTrue(memory.has(AccountPart.Servants))
        assertFalse(memory.has(AccountPart.Items))
        // These are in the account now
        assertNull(memory.list("levels"))
    }

    @Test
    fun `another account or one that has changed is read from the beginning`() {
        memory.open(Account())
        memory.add(AccountPart.Servants, Account(qp = 5))
        memory.open(Account(qp = 6))
        assertFalse(memory.has(AccountPart.Servants))
    }

    @Test
    fun `it is forgotten after a while`() {
        memory.open(Account())
        memory.add("levels", cards)
        minutes(16)
        memory.open(Account())
        assertNull(memory.list("levels"))
    }

    /** A tap or a swipe would be an error. */
    @Test
    fun `lists that were read are not opened again`() {
        for (name in listOf("서번트 레벨, 재료", "서번트 보구 단계", "서번트 스킬", "서번트 어펜드 스킬")) memory.add(name, cards)
        val said = mutableListOf<String>()
        val pictures = AccountSamples.pictures("account")
        val screen = object : MenuScreen {
            override val stage = MenuStage(1920)
            private val picture = Drawing(intArrayOf(60, 30, 10), stage).run {
                paste(pictures.getValue("title_enhance"), MenuMark.TitleEnhance.at!!)

                toPicture()
            }

            override fun look() = picture
            override fun tap(x: Int, y: Int) = error("A tap")
            override fun swipe(x: Int, fromY: Int, toY: Int) = error("A swipe")
            override fun wait(duration: Duration) = Unit
        }

        AccountWalk(screen, AccountSamples.readers, Account(), ScanReport(6, said::add), memory).servants()

        assertEquals(4, said.size)
        assertEquals("4/6 서번트 어펜드 스킬: 조금 전에 읽었습니다", said.last())
    }
}
