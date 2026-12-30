package io.github.fate_grand_automata.scripts.locations

import io.github.fate_grand_automata.scripts.enums.RefillResourceEnum
import io.github.fate_grand_automata.scripts.safety.SafetyRules
import io.github.lib_automata.Location
import io.github.lib_automata.Region
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject

@ScriptScope
class Locations @Inject constructor(
    scriptAreaTransforms: IScriptAreaTransforms,
    val fp: FPLocations,
    val lottery: LotteryLocations,
    val support: SupportScreenLocations,
    val attack: AttackScreenLocations,
    val battle: BattleScreenLocations,
    val servant: ServantLevelLocations,
    val skill: SkillLocations,
) : IScriptAreaTransforms by scriptAreaTransforms {

    val continueRegion = Region(120, 1000, 800, 300).xFromCenter()

    /** The Close button is on the same line as the Repeat button */
    fun continueCloseClick(repeat: Region) = Location(-394, repeat.center.y).xFromCenter()

    /** The only button of a notice over the Terminal, e.g. for a login bonus. Only measured on the Korean server. */
    val noticeCloseRegion = Region(-270, 1050, 540, 190).xFromCenter()

    /** The same button of a larger window, which says what a quest wants of the party */
    val rulesCloseRegion = Region(-270, 1110, 540, 230).xFromCenter()

    /** The black X of the news, which open by themselves once a day. Only measured on the Korean server. */
    val newsCloseRegion = Region(-520, 0, 500, 200).xFromRight()

    /** The X of an explanation, which most screens show the first time they are opened. Wide screens have it further inside. */
    val helpCloseRegion = Region(-460, 20, 450, 95).xFromRight()

    /**
     * Where the game asks whether to start a quest whose party is only chosen right before its battle, or one without a battle.
     * What it says about that is above, so the question can be higher or lower. Only measured on the Korean server, like its button.
     */
    val startQuestionRegion = Region(-460, 600, 920, 460).xFromCenter()
    val startYesRegion = Region(130, 1050, 540, 160).xFromCenter()

    /** Whether the game may put together a party for a quest that has rules for it. The button on the right does that. */
    val autoPartyRegion = Region(-360, 60, 720, 180).xFromCenter()
    val autoPartyClick = Location(573, 1205).xFromCenter()

    /** Whether to leave a quest after its first scene, before the battle */
    val stopQuestionRegion = Region(-560, 480, 1120, 200).xFromCenter()
    val stopYesClick = Location(400, 1096).xFromCenter()

    /** Where the game asks for a tap anywhere: on its title, and when a servant got something new in the story */
    val touchScreenRegion = Region(-200, 1270, 640, 150).xFromCenter()

    /** The word TIPS on the screen that is shown while the game loads */
    val loadingTipsRegion = Region(-200, 300, 416, 172).xFromCenter()

    /** Where the game says that it goes to its title, e.g. for new data. It has one button. Only measured on the Korean server */
    val toTitleRegion = Region(-700, 560, 1400, 300).xFromCenter()
    val toTitleClick = Location(0, 1127).xFromCenter()

    /** On the title, after the game was closed in a battle: whether to go on with it. The other button gives the AP back. */
    val continueBattleRegion = Region(-360, 170, 720, 160).xFromCenter()
    val continueBattleClick = Location(400, 1104).xFromCenter()

    /** The buttons on the title of the game, at its lower left end. A tap anywhere else starts the game. */
    val titleLinkRegion = Region(0, 1180, 900, 220)

    /** Closes a quest list and leaves a map. On the Terminal, it opens the news. */
    val menuBackClick = Location(184 + edge, 87)

    val inventoryFullRegion = Region(-280, 860, 560, 190).xFromCenter()

    val ordealCallConfirmPodUseRegion = Region(190, 1096, 420, 62).xFromCenter()

    val ordealCallOutOfPodsRegion = Region(-112, 1088, 219, 72).xFromCenter()

    val ordealCallOutOfPodsClick = Location(-2, 1124).xFromCenter()

    val interludeCloseClick = Location(-399, 1125).xFromCenter()
    val interludeEndScreenClose = Region(-515, 1080, 230, 90).xFromCenter()

    val menuScreenRegion = Region(-600, 1200, 600, 240).xFromRight()

    val menuSelectQuestClick = Location(-270 - edge, 440).xFromRight()

    /** For FGA's own scripts, which don't look for the button. What does should tap [startQuestRegion] where it found it */
    val menuStartQuestClick =
        (
            if (isWide) {
                Location(-350, -160)
            } else {
                Location(-160, -90)
            }
            )
            .xFromRight()
            .yFromBottom()

    /** The button is smaller for some quests */
    val startQuestRegion = Region(-900, 1140, 900, 300).xFromRight()

    val menuStorySkipYesClick = Location(320, 1100).xFromCenter()

    val retryRegion = Region(20, 1000, 700, 300).xFromCenter()

    val staminaScreenRegion = Region(-680, 200, 300, 300).xFromCenter()
    val staminaOkClick = Location(370, 1120).xFromCenter()
    val staminaCloseClick = Location(0, 1240).xFromCenter()

    val withdrawRegion = Region(-880, 540, 1800, 333).xFromCenter()
    val withdrawAcceptClick = Location(485, 720).xFromCenter()
    val withdrawCloseClick = Location(-10, 1140).xFromCenter()

    fun locate(refillResource: RefillResourceEnum): List<Location> {
        // scroll bar click location
        val scrollBarLoc = when (refillResource) {
            RefillResourceEnum.Copper -> 1040
            else -> 300
        }.let { y -> Location(750, y).xFromCenter() }

        val resourceLoc = when (refillResource) {
            RefillResourceEnum.Copper -> 980
            RefillResourceEnum.Bronze -> 1140
            RefillResourceEnum.Silver -> 922
            RefillResourceEnum.Gold -> 634
            RefillResourceEnum.SQ -> SafetyRules.forbidden("refilling AP with Saint Quartz")
        }.let { y -> Location(-530, y).xFromCenter() }
        return listOf(scrollBarLoc, resourceLoc)
    }

    val selectedPartyRegion = Region(-370, 62, 740, 72).xFromCenter()

    val partySelectionArray: List<Location> = (0..14).map {
        // Party 8 is on the center
        Location(((it - 7) * 50), 100).xFromCenter()
    }

    val menuStorySkipRegion = Region(960, 20, 300, 120).xFromCenter()
    val menuStorySkipClick = Location(1080, 80).xFromCenter()

    val resultFriendRequestRegion = Region(600, 150, 100, 94).xFromCenter()
    val resultFriendRequestRejectClick = Location(-680, 1200).xFromCenter()
    val resultMatRewardsRegion = Region(800, 1220, 280, 130).xFromCenter()
    val resultClick = Location(320, 1350).xFromCenter()
    val resultQuestRewardRegion = Region(350, 140, 370, 250).xFromCenter()
    val resultDropScrollbarRegion = Region(980, 167, 100, 88).xFromCenter()
    val resultDropScrollEndClick = Location(1030, 968).xFromCenter()
    val resultMasterExpRegion = Region(0, 350, 400, 110).xFromCenter()
    val resultMasterLvlUpRegion = Region(710, 160, 250, 270).xFromCenter()
    val resultScreenRegion = Region(-1180, 300, 700, 200).xFromCenter()
    val resultBondRegion = Region(720, 600, 120, 400).xFromCenter()

    val resultCeRewardRegion = Region(-230, 1216, 33, 28).xFromCenter()
    val resultCeRewardDetailsRegion = Region(edge, 512, 157, 115)
    val resultCeRewardCloseClick = Location(80 + edge, 60)

    val giftBoxSwipeStart = Location(120, if (canLongSwipe) 1200 else 1050).xFromCenter()
    val giftBoxSwipeEnd = Location(120, if (canLongSwipe) 350 else 575).xFromCenter()

    val emptyEnhanceRegion = Region(-1100, 600, 420, 400).xFromCenter()

    val npStartedRegion = Region(-400, 500, 800, 400).xFromCenter()

    val rankUpRegion = Region(270, 730, 220, 340).xFromCenter()

    val middleOfScreenClick = Location(0, 720).xFromCenter()

    /**
     * The following region are used for the various enhancement screen listed below:
     * Skill Upgrade, Ascension, Append Upgrade and Grail
     *
     * A longer screen has the whole window further up, so everything in it is looked for in both places.
     */
    val enhancementBannerRegion = Region(-413, 282, 242, 79).xFromCenter()

    /** Around the button that starts an enhancement. It swells and shrinks */
    val enhanceRegion = Region(-620, 1140, 620, 300).xFromRight()

    /** For the servers without a picture of that button */
    val enhancementClick = when (isWide) {
        false -> Location(-281, 1343).xFromRight()
        true -> Location(-396, 1284).xFromRight()
    }

    val tempServantEnhancementRegion = Region(176, 1080, 480, 104).xFromCenter()

    val enhancementSkipRapidClick = Location(0, 1400).xFromCenter()

    val tempServantEnhancementLocation = Location(402, 1124).xFromCenter()
}
