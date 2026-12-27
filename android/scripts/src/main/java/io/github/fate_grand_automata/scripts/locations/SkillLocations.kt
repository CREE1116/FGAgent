package io.github.fate_grand_automata.scripts.locations

import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.lib_automata.Location
import io.github.lib_automata.Region
import javax.inject.Inject

/**
 * Locations on the Skill Enhancement screen, where the three normal skills sit side by side.
 */
class SkillLocations @Inject constructor(scriptAreaTransforms: IScriptAreaTransforms) :
    IScriptAreaTransforms by scriptAreaTransforms {

    /**
     * The skill icon to select a skill for enhancement.
     * @param skillNumber 1, 2 or 3
     */
    fun skillLocation(skillNumber: Int) = Location(-339, 519).xFromCenter() +
        Location(576 * (skillNumber - 1), 0)

    /**
     * The button that switches between the forms of Servants like Aozaki Aoko. Those Servants
     * have an extra bar with the form's name above their skills.
     */
    val formChangeButtonRegion = Region(1100, 260, 160, 200).xFromCenter()

    /**
     * The "Lv. N/10" text next to a skill icon, wide enough for "Lv. 10/10". It is empty when the
     * skill is locked.
     *
     * @param skillNumber 1, 2 or 3
     * @param title where the title above the skills was found, see [Locations.enhancementBannerRegion]. A longer screen has both further
     * up
     * @param hasFormBar whether the bar above the skills that comes with
     * [formChangeButtonRegion] is shown, which moves the skills down
     */
    fun skillLevelRegion(skillNumber: Int, title: Region, hasFormBar: Boolean) =
        Region(-200, title.y + 261, 276, 56).xFromCenter() +
            Location(575 * (skillNumber - 1), if (hasFormBar) 32 else 0)

    /** Around both places where a longer screen and one of 16:9 have it, like the one below */
    val insufficientMaterialsRegion = when (gameServer) {
        is GameServer.En -> Region(-498, 197, 446, 71).xFromCenter()
        else -> Region(-501, 200, 599, 71).xFromCenter()
    }

    val insufficientQPRegion = when (gameServer) {
        is GameServer.En -> Region(-500, 195, 406, 71).xFromCenter()
        else -> Region(-502, 195, 399, 74).xFromCenter()
    }

    /**
     * The OK button of the skill confirmation dialog, with margin around the label because the
     * button can land a pixel off depending on the device, which drops the match below the threshold.
     */
    val confirmationDialogRegion = Region(321, 1126, 170, 100).xFromCenter()
}
