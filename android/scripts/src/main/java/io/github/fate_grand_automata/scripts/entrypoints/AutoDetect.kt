package io.github.fate_grand_automata.scripts.entrypoints

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.Images
import io.github.fate_grand_automata.scripts.enums.ScriptModeEnum
import io.github.fate_grand_automata.scripts.fgagent.QuestStart
import io.github.fate_grand_automata.scripts.modules.AutoSkillSetup
import io.github.fate_grand_automata.scripts.modules.EnhancementScreen
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject

@ScriptScope
class AutoDetect @Inject constructor(
    api: IFgoAutomataApi,
    private val autoSkillSetup: AutoSkillSetup,
    private val enhancementScreen: EnhancementScreen,
    private val questStart: QuestStart,
    private val essences: AutoCraftEssence,
) : IFgoAutomataApi by api {
    fun get(): ScriptModeEnum {
        val seen = useSameSnapIn { detectMode() }
        // It has the same buttons as the one for servants
        val mayBeEssences = seen == ScriptModeEnum.ServantLevel || seen == ScriptModeEnum.Battle
        val mode = if (mayBeEssences && essences.isHere()) ScriptModeEnum.CraftEssence else seen

        if (mode == ScriptModeEnum.Skill) {
            autoSkillSetup.readSkillScreen()
        }

        return mode
    }

    private fun detectMode(): ScriptModeEnum {
        val emberSearchRegion = locations.scriptArea.let {
            it.copy(width = it.width / 3)
        }

        return when {
            images[Images.BattleScreen] in locations.battle.screenCheckRegion || questStart.isParty() ->
                ScriptModeEnum.AiBattle

            // In a story quest there may only be guests, who don't have the button below
            questStart.isSupportList() ->
                ScriptModeEnum.SupportImageMaker

            images[Images.FriendSummon] in locations.fp.summonCheck ||
                findImage(locations.fp.continueSummonRegion, Images.FPSummonContinue) ||
                images[Images.FriendSummon] in locations.fp.initialSummonCheck ->
                ScriptModeEnum.FP

            // The picture is only a 1. As sure as in the lottery itself, because letters of other screens reach 0.80
            listOf(locations.lottery.checkRegion, locations.lottery.finishedRegion)
                .any { it.exists(images[Images.LotteryBoxFinished], similarity = 0.85) } ->
                ScriptModeEnum.Lottery

            listOf(images[Images.GoldXP], images[Images.SilverXP], images[Images.Gold5StarXP]) in emberSearchRegion ->
                ScriptModeEnum.PresentBox

            locations.support.confirmSetupButtonRegion.exists(
                images[Images.SupportConfirmSetupButton],
                similarity = 0.75,
            ) ->
                ScriptModeEnum.SupportImageMaker

            enhancementScreen.isSkillEnhancementMenu() ->
                ScriptModeEnum.Skill

            mapOf(
                images[Images.ServantAutoSelect] to locations.servant.servantAutoSelectRegion,
                images[Images.ServantAutoSelectOff] to locations.servant.servantAutoSelectRegion,
                images[Images.ServantAscensionBanner] to locations.enhancementBannerRegion,
            ).exists() ->
                ScriptModeEnum.ServantLevel

            else -> ScriptModeEnum.Battle
        }
    }
}
