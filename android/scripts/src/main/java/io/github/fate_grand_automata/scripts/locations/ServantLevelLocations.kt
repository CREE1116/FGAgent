package io.github.fate_grand_automata.scripts.locations

import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.lib_automata.Location
import io.github.lib_automata.Region
import javax.inject.Inject

class ServantLevelLocations @Inject constructor(scriptAreaTransforms: IScriptAreaTransforms) :
    IScriptAreaTransforms by scriptAreaTransforms {

    val emberConfirmationDialogRegion = when (gameServer) {
        is GameServer.Tw -> Region(338, 1229, 130, 70).xFromCenter()
        else -> Region(250, 1204, 300, 116).xFromCenter()
    }

    /** The lower end of all this is further up on a longer screen, so it covers both places. Tap what is found in it. */
    val servantAutoSelectRegion = when (gameServer) {
        // TW doesn't have the automatic autofill yet
        // Also, its templates fill the whole button, so the region needs margin around it to still match when the button is shifted slightly
        is GameServer.Tw -> Region(1022, 258, 258, 113).xFromCenter()

        else -> Region(742, 268, 304, 112).xFromCenter()
    }

    val emptyEmberOrQPDialogRegion =
        Region(-113, 1086, 224, 76).xFromCenter()

    /**
     * The OK button of the final confirmation dialog, with margin around the label because the
     * button can land a pixel off depending on the device, which drops the match below the threshold.
     */
    val finalConfirmRegion = Region(321, 1125, 170, 100).xFromCenter()

    val servantMaxLevelRegion = Region(613, 1007, 58, 168).xFromCenter()

    /** Tap what is found in it. */
    fun servantRedirectCheckRegion(server: GameServer) = when (server) {
        is GameServer.En, is GameServer.Jp -> Region(687, 1013, 47, 160).xFromCenter()

        // CN, TW, KR
        else -> Region(774, 1013, 50, 159).xFromCenter()
    }

    /**
     * The OK button of the dialog offering to auto-select fewer embers when QP is low, with the
     * same margin as [finalConfirmRegion].
     */
    val autoSelectMinEmberLowQPRegion = Region(321, 1074, 170, 100).xFromCenter()

    val autoSelectMinEmberLowQPLocation = Location(402, 1126).xFromCenter()

    val returnToServantMenuFromAscensionLocation = Location(816, 572).xFromCenter()

    val ascensionReturnToLevelRegion = Region(566, 487, 47, 126).xFromCenter()

    val autoFillStateRegion = Region(265, 836, 100, 80).xFromCenter()
}
