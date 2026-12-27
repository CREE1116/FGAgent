package io.github.fate_grand_automata.scripts.fgagent.party

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.IScriptMessages
import io.github.fate_grand_automata.scripts.ScriptLog
import io.github.fate_grand_automata.scripts.ai.ServantTables
import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.fate_grand_automata.scripts.enums.SupportClass
import io.github.fate_grand_automata.scripts.fgagent.AiFiles
import io.github.fate_grand_automata.scripts.fgagent.BattleSetup
import io.github.fate_grand_automata.scripts.fgagent.FarmQuest
import io.github.fate_grand_automata.scripts.fgagent.FriendChooser
import io.github.fate_grand_automata.scripts.fgagent.QuestAtlas
import io.github.fate_grand_automata.scripts.fgagent.QuestLetters
import io.github.fate_grand_automata.scripts.fgagent.QuestNotes
import io.github.fate_grand_automata.scripts.fgagent.SupporterChooser
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountFiles
import io.github.fate_grand_automata.scripts.fgagent.account.AccountSamples
import io.github.fate_grand_automata.scripts.fgagent.account.DailyQuest
import io.github.fate_grand_automata.scripts.fgagent.account.OwnedServant
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckFiles
import io.github.fate_grand_automata.scripts.fgagent.decks.Decks
import io.github.fate_grand_automata.scripts.fgagent.decks.StoryFriend
import io.github.fate_grand_automata.scripts.prefs.IPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who is chosen for quests outside the story. Only the game itself is missing. */
class StoryPartiesTest {
    private val log = mutableListOf<String>()
    private var account =
        Account(listOf(MASH, ARASH, 64, 17, 26, 12).map { OwnedServant(it, 50) } + OwnedServant(ARCUEID, 90))
    private var isOn = true
    private var lastParty: BattleSetup? = null

    private val api = mockk<IFgoAutomataApi> {
        every { prefs } returns mockk<IPreferences> {
            every { storyParties } answers { isOn }
            every { gameServer } returns GameServer.Kr
        }
        every { messages } returns mockk<IScriptMessages> {
            every { log(any()) } answers
                { this@StoryPartiesTest.log += (firstArg<ScriptLog>() as ScriptLog.FgAgent).text }
        }
    }
    private val accounts = mockk<AccountFiles> {
        every { account() } answers { account }
        every { catalog } returns AccountSamples.catalog
    }
    private val files = mockk<AiFiles> {
        every { tables } returns TABLES
        every { questLetters } returns LETTERS
        every { lastParty() } answers { lastParty }
    }
    private val decks = mockk<DeckFiles> {
        every { deckBook } returns Decks.book
        every { sideQuests } returns Decks.sideQuests
        every { deckStories } returns Decks.stories
        every { openDeckNet() } answers { Decks.newNet() }
    }
    private val parties = StoryParties(
        api,
        hud = mockk(),
        screen = mockk(),
        accounts,
        files,
        decks,
        scanner = mockk(),
        finder = mockk(),
        shown = mockk(),
    )
    private val notes = QuestNotes(files, decks, parties)

    private fun daily(level: Int) = notes.daily(DailyQuest(DailyQuest.Kind.Qp, level, 200), row = null)

    /** Artoria, Koyanskaya of Light, Oberon and Emiya */
    private val friends = listOf(2, KOYANSKAYA, 316, 11).map { StoryFriend(it, 90) }

    @Test
    fun `the party model chooses for a daily quest`() {
        daily(40)
        val chooser = assertNotNull(parties.chooser())

        assertEquals(SupportClass.All, chooser.tabs(emptyList()).first())
        assertEquals(3, chooser.tabs(emptyList()).size)
        assertTrue(chooser.choose(friends) in friends)
        assertTrue(log.any { "보물창고의 문을 열어라《초월급》" in it }, "$log")
        assertTrue(log.any { it.startsWith("프렌드:") }, "$log")
    }

    /** The weekly missions know which quest it is. Of its battles, it gets ready for the hardest. */
    @Test
    fun `the hardest battle of a free quest`() {
        val quest = Decks.sideQuests.quests.first { it.name == "예술의 도시" }
        val id = quest.battles.first().key.substringBefore('/').toInt()
        notes.free(FarmQuest.Free(100, mockk(), QuestAtlas.Quest(id, quest.name, 13, 30, emptyMap(), emptyMap())))
        val hardest = quest.battles.maxBy { battle -> Decks.sideQuests.quest(battle).enemies.sumOf { it.totalHp } }

        assertNotNull(parties.chooser())
        assertTrue(log.any { hardest.key in it }, "$log")
    }

    @Test
    fun `quests with rules are left to the game`() {
        lastParty = BattleSetup(listOf("$ARCUEID", "$MASH", "2"))
        parties.note(listOf(Decks.sideQuests.quests.flatMap { it.battles }.first { it.restricted }))

        assertNull(parties.chooser())
        assertTrue(log.any { "only allows certain servants" in it })
    }

    @Test
    fun `a supporter for a strong servant if the enemies are not known`() {
        lastParty = BattleSetup(listOf("$MASH", "$ARCUEID", "2", "$ARASH"))
        for (isKnown in listOf(true, false)) {
            // The choice of parties can be switched off, too
            isOn = !isKnown
            if (isKnown) daily(40) else parties.note(emptyList())
            val chooser: FriendChooser? = parties.chooser()

            assertIs<SupporterChooser>(chooser)
            assertEquals(StoryFriend(KOYANSKAYA, 90), chooser.chooseAtOnce(friends.take(2)))
        }
        assertTrue(log.any { "BUSTER" in it }, "$log")
    }

    @Test
    fun `an early account takes the strongest friend`() {
        account = Account(servants = listOf(ARCUEID, MASH).map { OwnedServant(it, level = 50) })
        lastParty = BattleSetup(listOf("$ARCUEID", "$MASH", "2"))
        parties.note(emptyList())
        assertNull(parties.chooser())

        // A strong one who is not in the front line does not help
        account = Account(servants = listOf(OwnedServant(ARCUEID, level = 90)))
        lastParty = BattleSetup(listOf("$MASH", "2", "$ARASH", "$ARCUEID"))
        assertNull(parties.chooser())
        // The one whom the friend was: the account does not have her
        account = Account(servants = listOf(OwnedServant(MASH, level = 90)))
        lastParty = BattleSetup(listOf("$MASH", "$ARASH", "$ARCUEID"))
        assertNull(parties.chooser())
    }

    /** Nobody knows which party the game takes then, as none was put in. */
    @Test
    fun `the same quest again`() {
        daily(40)
        notes.again()
        assertNull(parties.chooser())
        assertTrue(log.any { "The account does not have the servants of this party" in it }, "$log")
    }

    private companion object {
        const val MASH = 1
        const val ARASH = 16
        const val ARCUEID = 351
        const val KOYANSKAYA = 314
        val TABLES = ServantTables.parse(File("../app/src/main/assets/ai/fgo_android_tables.json").readText())
        val LETTERS = QuestLetters(File("../app/src/main/assets/quests/letters.bin").readBytes())
    }
}
