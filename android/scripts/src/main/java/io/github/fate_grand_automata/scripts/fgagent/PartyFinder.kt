package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.Images
import io.github.fate_grand_automata.scripts.ScriptLog
import io.github.fate_grand_automata.scripts.fgagent.account.MenuPicture
import io.github.fate_grand_automata.scripts.models.FieldSlot
import io.github.fate_grand_automata.scripts.modules.BattleHudReader
import io.github.lib_automata.Pattern
import io.github.lib_automata.Pixels
import io.github.lib_automata.dagger.ScriptScope
import java.util.Locale
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

/** Finds out from the screen who fights, so that nobody has to say so. */
@ScriptScope
class PartyFinder @Inject constructor(
    api: IFgoAutomataApi,
    private val files: AiFiles,
    private val hud: BattleHudReader,
) : IFgoAutomataApi by api {
    private val marks by lazy { pictures("marks") }
    private val places by lazy { PartyPlaces(marks.getValue("party_cost"), marks.getValue("party_mystic_code")) }

    /** To recognise Mystic Codes */
    val mysticCodes by lazy { MysticCodeBook(pictures("mystic_codes")) }
    private val cards by lazy {
        PartyCardReader(
            faces = files.faces,
            craftEssences = pictures("ces"),
            mysticCodes,
            limitBreak = marks.getValue("limit_break"),
            places,
        )
    }

    /** Reads the places and levels on the party screen */
    val partyScreen by lazy { PartyScreenReader(pictures("party_digits"), places) }
    private val figures by lazy { FigureFinder(files.faces, FigureFinder.BATTLE) }

    private fun pictures(folder: String) =
        images.loadPictures(folder).mapValues { (_, picture) -> picture.use(Pattern::pixels) }

    /** What the log said last about those who weren't recognised. The same party is read several times in a row. */
    private var lastUnsure = emptyList<String>()

    /** @param places those with a servant on the party [screen] */
    fun onPartyScreen(screen: Pixels, places: List<Int>): PartyCards {
        val unsure = mutableListOf<String>()
        val party = cards.read(screen, locations.scriptArea.center.x, places) { place, figure ->
            val name = files.tables.find(figure.name)?.name ?: figure.name
            unsure += "Place ${place + 1} is nobody who is known. The most similar is $name with " +
                "${figure.score.toText()}, ${figure.lead.toText()} ahead of the next"
        }
        if (unsure != lastUnsure) unsure.forEach(::log)
        lastUnsure = unsure

        return party
    }

    /** The middle of the button for the Master Equipment on a party screen. `null` if there is none, as while a party is changed */
    fun equipmentButton(picture: MenuPicture) = places.equipmentButton(picture)

    /** The one of the party on the party [screen]. `null` if it isn't certain, or the model doesn't know it */
    fun mysticCode(screen: Pixels) = cards.mysticCode(screen)

    private fun Double.toText() = String.format(Locale.ROOT, "%.2f", this)

    /**
     * For a battle that was already going on: the party that was last seen on the party screen, or the one in
     * [AiFiles.setup], with the servants in front who are there now. If it was another one, nobody knows who is in the back.
     *
     * @param isNewSupport whether a support was chosen since, but no party screen came
     */
    fun inBattle(isNewSupport: Boolean = false): BattleSetup {
        val front = front()
        val known = listOfNotNull(files.lastParty(), files.setup())
        val party = known.firstNotNullOfOrNull { it.withFront(front, files.tables) }
            ?: files.lastParty()?.takeIf { isNewSupport }?.withNewSupport(front, files.tables)
        fun names(servants: List<String?>) = servants.joinToString {
            it?.let(files.tables::find)?.name ?: it
                ?: BattlePlan.UNKNOWN
        }
        log(
            "In front: ${names(front)}. " +
                if (party == null) "This is no party that was seen before" else "The party is ${names(party.party)}",
        )

        return party ?: BattleSetup(
            party =
            front.map {
                it ?: BattlePlan.UNKNOWN
            } + List(BattlePlan.PARTY_SIZE - front.size) { BattlePlan.UNKNOWN },
        )
    }

    /** At the start of a battle the figures come up a moment after the rest of the screen, so it may look again. */
    private fun front(): List<String?> {
        var front = emptyList<String?>()
        for (look in 1..LOOKS) {
            val screen = hud.screenshot()
            val present = FieldSlot.list.map(::isPresent)
            front = FieldSlot.list.zip(present) { slot, isPresent -> if (isPresent) whoIsIn(screen, slot) else null }
            if (present.any { it } && front.zip(present).all { (name, isPresent) -> name != null || !isPresent }) break
            if (look < LOOKS) LOOK_WAIT.wait()
        }

        return front
    }

    private fun isPresent(slot: FieldSlot) = locations.battle.servantPresentRegion(slot)
        .exists(images[Images.ServantExist], similarity = PRESENT_SIMILARITY)

    private fun whoIsIn(screen: Pixels, slot: FieldSlot): String? {
        val (x, y) = hud.layout.firstSkill(slot.index)
        val figure = figures.find(screen, x * SCRIPT_TO_IMAGE, y * SCRIPT_TO_IMAGE)

        return figure.name.takeIf { figure.isSure }
    }

    private fun log(text: String) = messages.log(ScriptLog.FgAgent(text))

    private companion object {
        const val SCRIPT_TO_IMAGE = 0.5
        const val PRESENT_SIMILARITY = 0.70
        const val LOOKS = 4
        val LOOK_WAIT = 700.milliseconds
    }
}
