package io.github.fate_grand_automata.scripts.ai.laplace

import io.github.fate_grand_automata.scripts.ai.AiAction
import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.ai.AllyState
import io.github.fate_grand_automata.scripts.ai.EnemyState
import io.github.fate_grand_automata.scripts.ai.HandCard
import io.github.fate_grand_automata.scripts.ai.ServantTables
import io.github.fate_grand_automata.scripts.enums.CardTypeEnum
import io.github.fate_grand_automata.scripts.models.CommandCard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class ChaldeasV2PolicyTest {
    private val assetsDir = File("../app/src/main/assets")

    @Test
    fun runsBundledV2GdnOnnxAcrossTurns() {
        val tables = ServantTables.parse(File(assetsDir, "ai/fgo_android_tables.json").readText())
        val mash = tables.servants.first()
        val state = AiBattleState(
            front = listOf(
                AllyState(mash, hp = mash.hp, np = 100.0, cooldowns = listOf(0, 0, 0), buffs = emptyList()),
                null,
                null,
            ),
            reserve = emptyList(),
            enemies = listOf(
                EnemyState(className = "saber", hp = 25000, maxHp = 25000, charge = 1, maxCharge = 3),
            ),
            target = 0,
            hand = List(5) { idx ->
                HandCard(slot = 0, card = CardTypeEnum.entries[idx % 3], stars = 2)
            },
            turn = 1,
            wave = 1,
            waves = 3,
            mysticCode = tables.mysticCodes.values.firstOrNull(),
            masterCooldowns = listOf(0, 0, 0),
        )

        ChaldeasV2Policy.load { path -> File(assetsDir, path).inputStream() }.use { policy ->
            val skillLegal = listOf(
                AiAction.ServantSkill(0, 0, 0),
                AiAction.NoblePhantasm(0),
                AiAction.CommandCard(0),
                AiAction.CommandCard(1),
                AiAction.CommandCard(2),
            )
            val ans1 = policy.act(state, skillLegal)
            assertTrue(ans1.action in skillLegal)
            assertTrue(ans1.note.contains("GDN"))
            assertTrue(ans1.note.contains("win"))

            // Turn 2 stateful step (GDN memory persists)
            val cardState = state.copy(turn = 2, selected = listOf(CommandCard.NP.A))
            val cardLegal = listOf(AiAction.CommandCard(0), AiAction.CommandCard(1), AiAction.CommandCard(2))
            val ans2 = policy.act(cardState, cardLegal)
            assertTrue(ans2.action in cardLegal)
        }
    }
}
