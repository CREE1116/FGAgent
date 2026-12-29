package io.github.fate_grand_automata.ui.laplace

import io.github.fate_grand_automata.scripts.fgagent.MysticCodeBook
import io.github.fate_grand_automata.scripts.fgagent.account.Account
import io.github.fate_grand_automata.scripts.fgagent.account.AccountPart
import io.github.fate_grand_automata.scripts.fgagent.account.CardInfo
import io.github.fate_grand_automata.scripts.fgagent.account.Catalog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The account as the pages show it. The names are those of `App.account` in `harness/app.py`. */
class AccountPage(private val catalog: Catalog) {
    fun toJson(account: Account): JsonObject = buildJsonObject {
        put("exists", account.readAt.isNotEmpty())
        putJsonArray("servants") {
            for (servant in account.servants) {
                addJsonObject {
                    putInfo(servant.number, catalog.servants[servant.number])
                    put("level", servant.level)
                    put("max_level", servant.maxLevel)
                    put("np_level", servant.np)
                    putNumbers("skill_levels", servant.skills)
                    putNumbers("locked_skills", servant.lockedSkills)
                    putNumbers("append_skills", servant.appends)
                    put("cards", servant.cards)
                    servant.details?.let {
                        put("fou_hp", it.fouHp)
                        put("fou_atk", it.fouAtk)
                        putNumbers("skill_upgrades", it.skillUpgrades)
                        put("np_upgrades", it.npUpgrades)
                        putJsonArray("command_codes") {
                            it.codes.forEach { code ->
                                add(JsonPrimitive(if (code == 0) "" else catalog.commandCodes[code] ?: "No.$code"))
                            }
                        }
                    }
                }
            }
        }
        putJsonArray("ces") {
            for (ce in account.craftEssences) {
                addJsonObject {
                    putCard(ce.number, catalog.craftEssences[ce.number])
                    put("copies", ce.copies)
                    put("limit_breaks", ce.limitBreaks)
                    put("level", ce.level)
                    put("mlb_copies", ce.fullCopies)
                }
            }
        }
        putJsonArray("items") {
            for (item in account.items) {
                addJsonObject {
                    put("key", item.key)
                    put("name", catalog.items[item.key].orEmpty())
                    put("count", item.count)
                }
            }
        }
        putJsonObject("materials") {
            putCounts("embers", account.materials.embers)
            putCounts("fous", account.materials.fous)
            putCounts("np_up", account.materials.npUp)
            putCounts("ce_exp", account.materials.ceExp)
        }
        putJsonObject("resources") { account.qp?.let { put("qp", it) } }
        putJsonArray("mystic_codes") {
            MysticCodeBook.PRIORITY.filter {
                it in account.mysticCodes
            }.forEach { add(MysticCodeBook.NAMES.getValue(it)) }
        }
        putJsonArray("unclear") {
            for (card in account.unclear) {
                addJsonObject {
                    put("part", PARTS.entries.first { it.value == card.part }.key)
                    put("guess", card.guess)
                    putInfo(card.guess, catalog.cards(card.part)[card.guess])
                    put("known", card.isKnown)
                    put("look", card.picture.takeIf { it.isNotEmpty() }?.let { "$it.bmp" })
                    put("cards", card.cards)
                    put("level", card.level)
                    put("max_level", card.maxLevel)
                    put("np_level", card.np)
                    card.skills?.let { putNumbers("skill_levels", it) }
                    card.appends?.let { putNumbers("append_skills", it) }
                    put("limit_breaks", card.limitBreaks)
                }
            }
        }
        put("updatable", account.isComplete)
        put("updated", account.readAt.values.maxOrNull())
    }

    /** All that a card can be, for the user to choose from */
    fun everyCard(part: AccountPart) = buildJsonObject {
        putJsonArray("cards") {
            catalog.cards(part).forEach { (number, card) -> addJsonObject { putInfo(number, card) } }
        }
    }

    private fun JsonObjectBuilder.putCounts(name: String, counts: Map<*, Int>) = putJsonObject(name) {
        counts.forEach { (what, count) -> put(what.toString(), count) }
    }
}

internal fun JsonObjectBuilder.putNumbers(name: String, numbers: List<Int>) = putJsonArray(name) {
    numbers.forEach { add(JsonPrimitive(it)) }
}

/** Name, stars and portrait. A card can be newer than the [catalog][Catalog]. */
private fun JsonObjectBuilder.putCard(number: Int, card: CardInfo?) {
    put("collection_no", number)
    put("name", card?.name ?: "No.$number")
    put("rarity", card?.rarity)
    put("face", card?.face)
}

/** The same with the class of a servant */
private fun JsonObjectBuilder.putInfo(number: Int, card: CardInfo?) {
    putCard(number, card)
    put("class", card?.className.orEmpty())
}

/** What the pages ask for behind `api/face/` */
internal val CardInfo.face get() = picture.takeIf { it.isNotEmpty() }?.let { "$it.webp" }
