package io.github.fate_grand_automata.scripts.ai

/** Something to do in a battle. All positions are 0-based. */
sealed class AiAction {
    /** @param allyTargetIdx only means something if the skill asks for an ally, see [asksForAlly] */
    data class ServantSkill(val servantIdx: Int, val skillIdx: Int, val allyTargetIdx: Int) : AiAction()

    /** @param allyTargetIdx only means something if the skill asks for an ally, see [asksForAlly] */
    data class MasterSkill(val skillIdx: Int, val allyTargetIdx: Int) : AiAction()

    /** @param backIdx index in [AiBattleState.reserve], which leaves out those who have fallen */
    data class OrderChange(val frontIdx: Int, val backIdx: Int) : AiAction()

    data class SetTarget(val enemyIdx: Int) : AiAction()

    data class CommandCard(val handIdx: Int) : AiAction()

    data class NoblePhantasm(val servantIdx: Int) : AiAction()
}
