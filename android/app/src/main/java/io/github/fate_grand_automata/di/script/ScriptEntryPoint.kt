package io.github.fate_grand_automata.di.script

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import io.github.fate_grand_automata.scripts.entrypoints.AutoBattle
import io.github.fate_grand_automata.scripts.entrypoints.AutoCraftEssence
import io.github.fate_grand_automata.scripts.entrypoints.AutoDetect
import io.github.fate_grand_automata.scripts.entrypoints.AutoFriendGacha
import io.github.fate_grand_automata.scripts.entrypoints.AutoGiftBox
import io.github.fate_grand_automata.scripts.entrypoints.AutoLottery
import io.github.fate_grand_automata.scripts.entrypoints.AutoServantLevel
import io.github.fate_grand_automata.scripts.entrypoints.AutoSkillUpgrade
import io.github.fate_grand_automata.scripts.entrypoints.SupportImageMaker
import io.github.fate_grand_automata.scripts.fgagent.AiBattle
import io.github.fate_grand_automata.scripts.fgagent.AiDaily
import io.github.fate_grand_automata.scripts.fgagent.AiFarm
import io.github.fate_grand_automata.scripts.fgagent.AiFreeQuests
import io.github.fate_grand_automata.scripts.fgagent.AiInterludes
import io.github.fate_grand_automata.scripts.fgagent.AiRaise
import io.github.fate_grand_automata.scripts.fgagent.AiStory
import io.github.fate_grand_automata.scripts.fgagent.LostScreen
import io.github.fate_grand_automata.scripts.fgagent.account.AiAccount
import io.github.fate_grand_automata.scripts.fgagent.party.AiParty
import io.github.fate_grand_automata.scripts.models.SkillUpgradeState
import io.github.lib_automata.OcrService
import io.github.lib_automata.ScreenshotManager

@EntryPoint
@InstallIn(ScriptComponent::class)
interface ScriptEntryPoint {
    fun battle(): AutoBattle
    fun aiBattle(): AiBattle
    fun aiFarm(): AiFarm
    fun aiStory(): AiStory
    fun aiFreeQuests(): AiFreeQuests
    fun aiRaise(): AiRaise
    fun aiInterludes(): AiInterludes
    fun aiDaily(): AiDaily
    fun aiAccount(): AiAccount
    fun aiParty(): AiParty
    fun fp(): AutoFriendGacha
    fun giftBox(): AutoGiftBox
    fun lottery(): AutoLottery
    fun supportImageMaker(): SupportImageMaker
    fun craftEssence(): AutoCraftEssence

    fun servantLevel(): AutoServantLevel

    fun skill(): AutoSkillUpgrade

    fun autoDetect(): AutoDetect

    fun lostScreen(): LostScreen

    /** Shared by auto-detection, the skill launcher and [AutoSkillUpgrade] within one run. */
    fun skillUpgradeState(): SkillUpgradeState

    /** Exposed so [ScriptComponent]'s OCR engine can be released when the run ends. */
    fun ocrService(): OcrService

    /** Exposed so [ScriptComponent]'s cached screenshot can be released when the run ends. */
    fun screenshotManager(): ScreenshotManager
}
