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

    @Test
    fun `lists that were read are not opened again`() {
        val said = read(listOf("서번트 레벨, 재료", "서번트 보구 단계", "서번트 스킬", "서번트 어펜드 스킬"))

        assertEquals(4, said.size)
        assertEquals("4/6 서번트 어펜드 스킬: 조금 전에 읽었습니다", said.last())
    }

    @Test
    fun `lists that the build leaves out are not opened at all`() {
        val levels = "서번트 레벨, 재료"

        assertEquals(3, read(listOf(levels, "서번트 보구 단계", "서번트 스킬"), AccountValue.allBut("appendSkills")).size)
        // The newest cards are needed anyway
        assertEquals(2, read(listOf(levels, "새로 생긴 서번트"), AccountValue.allBut("appendSkills,skills,npLevels")).size)
        assertEquals(4, AccountWalk.servantLists(AccountValue.ALL))
        assertEquals(2, AccountWalk.servantLists(AccountValue.allBut("appendSkills,skills,npLevels")))
    }

    /** A tap or a swipe would be an error. @return what was said about all servants, if these lists were read before */
    private fun read(lists: List<String>, values: Set<AccountValue> = AccountValue.ALL): List<String> {
        val memory = ScanMemory().apply { lists.forEach { add(it, cards) } }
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

        AccountWalk(screen, AccountSamples.readers, Account(), ScanReport(6, said::add), memory, values).servants()

        return said
    }
}
