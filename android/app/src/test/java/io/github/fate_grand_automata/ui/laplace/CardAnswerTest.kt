package io.github.fate_grand_automata.ui.laplace

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountPart
import io.github.fate_grand_automata.scripts.fgagent.account.AccountValue
import io.github.fate_grand_automata.scripts.fgagent.account.CardInfo
import io.github.fate_grand_automata.scripts.fgagent.account.Catalog
import io.github.fate_grand_automata.scripts.fgagent.account.OwnedCraftEssence
import io.github.fate_grand_automata.scripts.fgagent.account.OwnedServant
import io.github.fate_grand_automata.scripts.fgagent.account.UnclearCard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test

/** What the pages ask about cards that the scan could not read, and what they send back. */
class CardAnswerTest {
    private val catalog = Catalog(
        servants = mapOf(2 to CardInfo(2, "알트리아", 5, "saber", "f_1002"), 3 to CardInfo(3, "알트리아 얼터", 4, "saber")),
        craftEssences = mapOf(34 to CardInfo(34, "컬라이더스코프", 5, picture = "f_ce34")),
        materials = emptyList(),
        items = emptyMap(),
    )
    private val servant = UnclearCard(AccountPart.Servants, 2, level = 90, maxLevel = 100, picture = "servants-2-7")
    private val essence = UnclearCard(AccountPart.CraftEssences, 34, isKnown = true, limitBreaks = 4)
    private val account = Account(unclear = listOf(servant, essence))

    private fun answer(card: UnclearCard, text: String) =
        CardAnswer(catalog, Json.parseToJsonElement(text).jsonObject).about(account, card)

    private fun levels(number: Int, level: Int = 90, np: Int = 2, skills: String = "[10, 6, 0]") =
        """{"number": $number, "level": $level, "max_level": 100, "np_level": $np, "skill_levels": $skills,
            "append_skills": [0, 10, 0, 0, 0]}"""

    @Test
    fun whatThePagesGet() {
        val (first, second) = AccountPage(catalog).toJson(account).getValue("unclear").jsonArray

        assertThat(first).isEqualTo(
            Json.parseToJsonElement(
                """{"part": "servants", "guess": 2, "collection_no": 2, "name": "알트리아", "rarity": 5, "face": "f_1002.webp",
                "class": "saber", "known": false, "look": "servants-2-7.bmp", "cards": 1, "level": 90, "max_level": 100,
                "np_level": null, "limit_breaks": null}""",
            ),
        )
        assertThat(second.jsonObject["look"]).isEqualTo(Json.parseToJsonElement("null"))
        assertThat(AccountPage(catalog).everyCard(AccountPart.Servants).getValue("cards").jsonArray.size).isEqualTo(2)
    }

    @Test
    fun aServant() {
        val after = answer(servant, levels(3))

        assertThat(after.servants).isEqualTo(
            listOf(OwnedServant(3, 90, 100, 2, listOf(10, 6, 1), listOf(3), listOf(0, 10, 0, 0, 0))),
        )
        assertThat(after.unclear).isEqualTo(listOf(essence))
        assertThat(after.answers).isEqualTo(mapOf(AccountPart.Servants to mapOf(2 to 3)))
    }

    @Test
    fun aServantWithoutWhatTheBuildLeavesOut() {
        val values = AccountValue.allBut("appendSkills,skills")
        val said = Json.parseToJsonElement("""{"number": 3, "level": 90, "max_level": 100, "np_level": 2}""").jsonObject
        val after = CardAnswer(catalog, said, values).about(account, servant)

        assertThat(after.servants)
            .isEqualTo(
                listOf(OwnedServant(3, 90, 100, 2, unread = setOf(AccountValue.Skills, AccountValue.AppendSkills))),
            )
        val page = AccountPage(catalog, values).toJson(after)
        val names = Json.parseToJsonElement("""["skill_levels", "append_skills"]""")
        assertThat(page["left_out"]).isEqualTo(names)
        assertThat(page.getValue("servants").jsonArray[0].jsonObject["unread"]).isEqualTo(names)
    }

    @Test
    fun aCraftEssence() {
        val after = answer(essence, """{"number": 34, "limit_breaks": 4, "level": 100}""")

        assertThat(after.craftEssences).isEqualTo(listOf(OwnedCraftEssence(34, 1, 4, 100, 1)))
        assertThat(after.unclear).isEqualTo(listOf(servant))
    }

    @Test
    fun noneThatCounts() {
        val after = answer(servant, """{"number": null}""")

        assertThat(after.servants).isEmpty()
        assertThat(after.unclear).isEqualTo(listOf(essence))
        assertThat(after.answers).isEqualTo(emptyMap())
    }

    @Test
    fun whatCanNotBe() {
        for (text in listOf(
            levels(99),
            levels(3, level = 101),
            levels(3, np = 6),
            levels(3, skills = "[10, 6]"),
            levels(3, skills = "[10, 6, 11]"),
            """{"number": 3}""",
        )) {
            assertFailure { answer(servant, text) }.isInstanceOf(LaplaceException::class)
        }
        assertFailure { answer(essence, """{"number": 34, "limit_breaks": 0, "level": 21}""") }
            .isInstanceOf(LaplaceException::class)
    }
}
