package io.github.fate_grand_automata.scripts.modules

import io.github.fate_grand_automata.scripts.IFgoAutomataApi
import io.github.fate_grand_automata.scripts.Images
import io.github.fate_grand_automata.scripts.entrypoints.AutoBattle
import io.github.fate_grand_automata.scripts.safety.FenceEyes
import io.github.lib_automata.dagger.ScriptScope
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@ScriptScope
class Withdraw @Inject constructor(api: IFgoAutomataApi, private val eyes: FenceEyes) : IFgoAutomataApi by api {
    var count = 0
        private set

    /**
     * Checks if the window for withdrawing from the battle exists.
     */
    fun needsToWithdraw() = images[Images.Withdraw] in locations.withdrawRegion

    /**
     * Handles withdrawing from battle. Depending on whether withdraw is enabled, the script either
     * withdraws automatically or stops completely.
     */
    fun withdraw() {
        if (!prefs.withdrawEnabled) {
            throw AutoBattle.BattleExitException(AutoBattle.ExitReason.WithdrawDisabled)
        }

        // Withdraw Region can vary depending on if you have Command Spells/Quartz
        val withdrawRegion = locations.withdrawRegion.find(images[Images.Withdraw])
            ?: return

        withdrawRegion.region.click()

        0.5.seconds.wait()

        // The game did not take the tap. The next look finds the button again
        if ((1..OPENING_LOOKS).all { look ->
                isButtonInFront().also {
                    if (it &&
                        look < OPENING_LOOKS
                    ) {
                        0.5.seconds.wait()
                    }
                }
            }
        ) {
            return
        }

        // Click the "Accept" button after choosing to withdraw
        locations.withdrawAcceptClick.click()

        1.seconds.wait()

        // It is not done yet. The next look finds the button again, or the message over it
        if (isButtonInFront()) return

        // Click the "Close" button after accepting the withdrawal
        locations.withdrawCloseClick.click()

        ++count
    }

    private fun isButtonInFront() = eyes.look()(Images.Withdraw, locations.withdrawRegion)?.isCovered == false

    private companion object {
        const val OPENING_LOOKS = 4
    }
}
