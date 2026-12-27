package io.github.fate_grand_automata.ui.launcher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.fate_grand_automata.R
import io.github.fate_grand_automata.scripts.enums.ScriptModeEnum
import io.github.fate_grand_automata.scripts.models.SkillUpgradeState
import io.github.fate_grand_automata.scripts.modules.SkillLevel
import io.github.fate_grand_automata.scripts.prefs.IPreferences
import io.github.fate_grand_automata.scripts.safety.SafetyRules

/** One of the scripts that FGA has for a certain screen of the game, with what can be set for it on the [LaplaceSheet] */
sealed class ScreenTool(val run: LaplaceRun) {
    /** `null` if it can't start like this */
    abstract val response: ScriptLauncherResponse?

    @Composable
    abstract fun Settings()

    class Summon(prefs: IPreferences) : ScreenTool(LaplaceRun.Summon) {
        private var isLimited by mutableStateOf(prefs.shouldLimitFP)
        private var limit by mutableIntStateOf(prefs.limitFP)

        override val response get() = ScriptLauncherResponse.FP(limit.takeIf { isLimited })

        @Composable
        override fun Settings() {
            Toggle(stringResource(R.string.p_roll_limit), isLimited) { isLimited = it }
            if (isLimited) Counter(stringResource(R.string.laplace_summon_times), limit, 1..999) { limit = it }
            Note(stringResource(R.string.laplace_summon_note))
        }
    }

    class Presents(prefs: IPreferences) : ScreenTool(LaplaceRun.Presents) {
        private var stack by mutableIntStateOf(prefs.maxGoldEmberStackSize)
        private var total by mutableIntStateOf(prefs.maxGoldEmberTotalCount)

        override val response get() = ScriptLauncherResponse.GiftBox(stack, total)

        @Composable
        override fun Settings() {
            Counter(stringResource(R.string.p_max_gold_ember_set_size), stack, 0..100) { stack = it }
            Counter(stringResource(R.string.p_max_gold_ember_total_count), total, 1..600) { total = it }
        }
    }

    class Lottery(prefs: IPreferences) : ScreenTool(LaplaceRun.Lottery) {
        private var hasPresents by mutableStateOf(prefs.receiveEmbersWhenGiftBoxFull)
        private val presents = Presents(prefs)

        override val response get() = ScriptLauncherResponse.Lottery(presents.response.takeIf { hasPresents })

        @Composable
        override fun Settings() {
            Toggle(stringResource(R.string.p_receive_embers), hasPresents) { hasPresents = it }
            if (hasPresents) presents.Settings()
        }
    }

    class Levels(prefs: IPreferences) : ScreenTool(LaplaceRun.Levels) {
        private var ascends by mutableStateOf(prefs.servant.shouldPerformAscension)

        override val response get() = ScriptLauncherResponse.ServantLevel(ascends)

        @Composable
        override fun Settings() {
            Toggle(stringResource(R.string.laplace_levels_ascend), ascends) { ascends = it }
            Note(stringResource(R.string.laplace_levels_note))
        }
    }

    /** @param state the levels on the screen. It starts with these as targets, so that nothing is raised unless chosen. */
    class Skills(private val state: SkillUpgradeState) : ScreenTool(LaplaceRun.Skills) {
        private val levels = state.currentLevels.map { (it as? SkillLevel.Known)?.level }
        private val targets = mutableStateListOf<Int>().apply { addAll(levels.map { it ?: 0 }) }

        override val response
            get() = ScriptLauncherResponse.Skill(targets.toList()).takeIf {
                !state.isNothingSelected &&
                    levels.zip(targets).any { (level, target) -> level != null && target > level }
            }

        @Composable
        override fun Settings() {
            if (state.isNothingSelected) {
                Problem(stringResource(R.string.laplace_skills_nobody))
                return
            }
            state.currentLevels.forEachIndexed { i, level ->
                val name = stringResource(R.string.skill_upgrade_skill_number, i + 1)
                when {
                    level is SkillLevel.Known && level.level < SafetyRules.HIGHEST_SKILL ->
                        Counter(
                            stringResource(R.string.laplace_skills_from, name, level.level),
                            targets[i],
                            level.level..SafetyRules.HIGHEST_SKILL,
                        ) { targets[i] = it }

                    level is SkillLevel.Known ->
                        Fact(name, stringResource(R.string.skill_upgrade_current_level, level.level))

                    level == SkillLevel.Locked -> Fact(name, stringResource(R.string.skill_upgrade_locked))

                    else -> Fact(name, stringResource(R.string.skill_upgrade_unreadable))
                }
            }
            Note(stringResource(R.string.laplace_skills_note))
        }
    }

    class Essences : ScreenTool(LaplaceRun.Essences) {
        override val response = ScriptLauncherResponse.CraftEssence

        @Composable
        override fun Settings() = Note(stringResource(R.string.laplace_essences_note))
    }

    companion object {
        /** `null` if there is none for this screen */
        fun of(mode: ScriptModeEnum, prefs: IPreferences, skills: SkillUpgradeState) = when (mode) {
            ScriptModeEnum.FP -> Summon(prefs)
            ScriptModeEnum.Lottery -> Lottery(prefs)
            ScriptModeEnum.PresentBox -> Presents(prefs)
            ScriptModeEnum.ServantLevel -> Levels(prefs)
            ScriptModeEnum.Skill -> Skills(skills)
            ScriptModeEnum.CraftEssence -> Essences()
            else -> null
        }
    }
}
