package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.Images
import io.github.fate_grand_automata.scripts.ScriptLog
import io.github.fate_grand_automata.scripts.enums.CardAffinityEnum
import io.github.fate_grand_automata.scripts.enums.CardTypeEnum
import io.github.fate_grand_automata.scripts.models.CommandCard
import io.github.fate_grand_automata.scripts.models.EnemyTarget
import io.github.fate_grand_automata.scripts.models.FieldSlot
import io.github.fate_grand_automata.scripts.models.Skill
import io.github.fate_grand_automata.scripts.models.skills
import io.github.fate_grand_automata.scripts.modules.BattleHudReader
import io.github.lib_automata.Location
import io.github.lib_automata.Pattern
import io.github.lib_automata.Pixels
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The battle on the screen.
 *
 * Reads and taps the same as `BattleState` and `Executor` in `harness/` in FGAgent.
 */
@ScriptScope
class LiveBattleGame @Inject constructor(
    api: IFgoAutomataApi,
    private val hud: BattleHudReader,
    private val frontLine: FrontLine,
    private val caster: SkillCaster,
) : IFgoAutomataApi by api,
    BattleGame,
    AutoCloseable {
    private val icons by lazy {
        SkillIconReader(listOf(Images.SkillFrame, Images.SkillFrameLit).map { images[it].pixels() })
    }
    private val smallCards by lazy { SmallCardReader(images[Images.SupportSmall].pixels()) }

    private var lastScreen: Pixels? = null
    private var waveCounter: Pattern? = null

    /** It is a setting that the game keeps, so it is only looked at until the button was seen once. */
    private var isSpeedSet = false

    /** @param party names of the servants */
    fun start(party: List<String>) {
        close()
        frontLine.start(party)
    }

    override fun look(): BattleView {
        val screen = hud.screenshot()
        lastScreen = screen

        return BattleView(
            hud.read(screen),
            FieldSlot.list.map { slot -> List(3) { icons.read(screen, hud.layout.skillIcon(slot.index, it)) } },
        )
    }

    override fun members(): List<Int?> {
        frontLine.update()

        return frontLine.members.toList()
    }

    override fun isSameWave(): Boolean = useSameSnapIn {
        val region = locations.battle.master.stageCountRegion
        val isSame = waveCounter?.let { region.exists(it, similarity = prefs.stageCounterSimilarity) } ?: false
        if (!isSame) {
            waveCounter?.close()
            waveCounter = region.getPattern("Wave counter")
        }

        isSame
    }

    override fun smallHand(): SeenHand? {
        var unclear: SeenHand? = null
        repeat(SMALL_HAND_LOOKS) { i ->
            // The cards may still be moving, or something covers them
            if (i > 0) 300.milliseconds.wait()
            val screen = lastScreen.takeIf { i == 0 } ?: hud.screenshot()

            val seen = readSmallHand(screen)
            if (seen?.isComplete == true) return seen
            unclear = seen ?: unclear
        }
        val what = unclear?.let { "only partly clear: $it" } ?: "not clear"
        messages.log(ScriptLog.FgAgent("The small cards are $what. So the card screen is opened for a look"))

        return null
    }

    private fun readSmallHand(screen: Pixels): SeenHand? {
        val attack = hud.layout.attackButton
        val colors = smallCards.colors(screen, attack) ?: return null
        val faces = frontLine.faces().mapValues { (_, face) -> listOf(face.pixels()) }
        val owners = smallCards.owners(screen, attack, faces, supportSlot())

        return SeenHand(colors.zip(owners) { color, owner -> SeenHand.Card(color, owner) })
    }

    private fun supportSlot() = frontLine.support?.let { frontLine.members.indexOf(it) }?.takeIf { it >= 0 }

    override fun openCards(): SeenHand {
        // The first tap may only have closed a menu, for example after a master skill that failed
        val isOpen = (1..2).any {
            locations.battle.attackClick.click()
            locations.battle.screenCheckRegion.waitVanish(images[Images.BattleScreen], 5.seconds)
        }
        if (!isOpen) throw ScreenLostException("The Attack button did not open the card screen")

        return waitForCards().also { useSameSnapIn { speedUp() } }
    }

    /** The cards once they lie still, but no later than the player has set. */
    private fun waitForCards(): SeenHand {
        val start = TimeSource.Monotonic.markNow()
        var before: Pair<SeenHand, Set<CommandCard.NP>>? = null
        minOf(CARDS_FLY_IN, prefs.waitBeforeCards).wait()
        while (start.elapsedNow() < prefs.waitBeforeCards) {
            val now = useSameSnapIn { readCards() to readyNps() }
            if (now == before && now.first.isComplete) return now.first
            before = now
            CARDS_POLL.wait()
        }

        return useSameSnapIn { readCards() }
    }

    /** At the normal speed everything in a battle takes longer, and nobody is there to press the button. */
    private fun speedUp() {
        if (isSpeedSet) return
        val region = locations.attack.speedRegion
        if (images[Images.BattleSpeedDouble] !in region) {
            val button = region.find(images[Images.BattleSpeedNormal]) ?: return
            button.region.click()
            messages.log(ScriptLog.FgAgent("The battle speed was normal, now it is double"))
        }
        isSpeedSet = true
    }

    private fun readCards(): SeenHand {
        val support = supportSlot()
        val ofSupport = CommandCard.Face.list
            .filter { support != null && images[Images.Support] in locations.attack.supportCheckRegion(it) }

        // Buffs can hide the ribbon. If no card has one, the support has to be found by the face, too.
        val faces = frontLine.faces().filterKeys { ofSupport.isEmpty() || it != support }

        return SeenHand(
            CommandCard.Face.list.map { card ->
                val isStunned = isStunned(card)
                val type = if (isStunned) CardTypeEnum.Unknown else type(card)

                SeenHand.Card(
                    type = type,
                    slot = if (card in ofSupport) {
                        support
                    } else {
                        frontLine.whoIsIn(locations.attack.servantMatchRegion(card), faces, CARD_FACE_SIMILARITY)
                    },
                    affinity = if (type == CardTypeEnum.Unknown) CardAffinityEnum.Normal else affinity(card),
                    isStunned = isStunned,
                )
            },
        )
    }

    private fun type(card: CommandCard.Face): CardTypeEnum {
        val region = locations.attack.typeRegion(card)

        return when {
            images[Images.Buster] in region -> CardTypeEnum.Buster
            images[Images.Arts] in region -> CardTypeEnum.Arts
            images[Images.Quick] in region -> CardTypeEnum.Quick
            else -> CardTypeEnum.Unknown
        }
    }

    private fun isStunned(card: CommandCard.Face) = listOf(
        Images.Stun,
        Images.Immobilized,
        Images.StunBuster,
        Images.StunArts,
        Images.StunQuick,
    ).map { images[it] } in locations.attack.typeRegion(card).copy(y = 930, width = 248, height = 188)

    private fun affinity(card: CommandCard.Face): CardAffinityEnum {
        val region = locations.attack.affinityRegion(card)

        return when {
            images[Images.Weak] in region -> CardAffinityEnum.Weak
            images[Images.Resist] in region -> CardAffinityEnum.Resist
            else -> CardAffinityEnum.Normal
        }
    }

    override fun readyNps(): Set<CommandCard.NP> = useSameSnapIn {
        val faces = frontLine.faces()

        CommandCard.NP.list.filterIndexed { slot, np ->
            faces[slot]?.let {
                locations.attack.servantNPMatchRegion(np).exists(it, similarity = prefs.npCardDetectionSimilarity)
            } ?: false
        }.toSet()
    }

    override fun closeCards() {
        locations.attack.backClick.click()
        if (!caster.waitForBattle()) throw ScreenLostException("The card screen did not close")
        300.milliseconds.wait()
    }

    override fun attack(cards: List<CommandCard>) {
        for (card in cards) {
            locations.attack.clickLocation(card).click()
            if (card is CommandCard.NP) {
                250.milliseconds.wait()
                // Closes the notice that this NP can't be used
                (locations.battle.extraInfoWindowCloseClick - Location(0, 400)).click()
            }
            BETWEEN_CARDS.wait()
        }

        // One more card for each NP, in case the game didn't take it. These taps do nothing after three cards.
        val spare = CommandCard.Face.list - cards.toSet()
        for (card in spare.take(cards.count { it is CommandCard.NP })) {
            locations.attack.clickLocation(card).click()
            BETWEEN_CARDS.wait()
        }

        // A card that was tapped while it still moved may not be taken. Another tap on one that was takes it back, but by the
        // fifth card three of them are played in any case.
        for (card in CommandCard.Face.list) {
            if (hasAttackStarted()) return
            messages.log(ScriptLog.FgAgent("The card screen is still open, so one more card is played"))
            locations.attack.clickLocation(card).click()
        }
    }

    /** Only the card screen has the button for the speed. */
    private fun hasAttackStarted() =
        locations.attack.speedRegion.waitVanish(images[Images.BattleSpeedDouble], ATTACK_STARTS_WITHIN)

    override fun useSkill(slot: Int, skill: Int, target: Int?, choice: SkillChoice?): Boolean {
        val field = FieldSlot.list[slot]
        val isUsed = caster.useSkill(field.skills()[skill], target, choice)

        if (isUsed && choice?.kind == SkillChoice.Kind.transform) {
            frontLine.transformed(field)
            frontLine.update()
        }

        return isUsed
    }

    override fun useMasterSkill(skill: Int, target: Int?) = caster.useMasterSkill(Skill.Master.list[skill], target)

    override fun changeOrder(slot: Int, back: Int): Boolean {
        val field = FieldSlot.list[slot]
        val isSwapped = caster.changeOrder(field, back)
        if (isSwapped) frontLine.orderChanged(field, back)

        return isSwapped
    }

    override fun pickTarget(slot: Int) {
        locations.battle.locate(EnemyTarget.list[slot]).click()
        500.milliseconds.wait()
        // Exit any extra menu
        locations.battle.extraInfoWindowCloseClick.click()

        if (!caster.waitForBattle()) {
            throw ScreenLostException(
                "The battle screen did not come back after picking a target",
            )
        }
    }

    override fun close() {
        frontLine.close()
        waveCounter?.close()
        waveCounter = null
        lastScreen = null
    }

    private companion object {
        const val SMALL_HAND_LOOKS = 3
        const val CARD_FACE_SIMILARITY = 0.5
        val BETWEEN_CARDS = 350.milliseconds
        val CARDS_FLY_IN = 600.milliseconds
        val CARDS_POLL = 100.milliseconds
        val ATTACK_STARTS_WITHIN = 2.seconds
    }
}
