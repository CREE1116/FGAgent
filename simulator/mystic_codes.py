"""Mystic Code presets (Atlas Academy JP data, level 10)."""
from .models import Effect, EffectType as E, MysticCode, Skill, TargetType as T

MYSTIC_CODES: dict[str, MysticCode] = {
    "chaldea": MysticCode("Mystic Code: Chaldea", (
        Skill("First Aid", 7, (Effect(E.HEAL, 3000, 0, T.ONE_ALLY),)),
        Skill("Instant Enhancement", 13, (Effect(E.ATK_UP, 0.5, 1, T.ONE_ALLY),)),
        Skill("Emergency Evade", 13, (Effect(E.EVADE, 0, 1, T.ONE_ALLY),)),
    )),
    "combat_uniform": MysticCode("Mystic Code: Chaldea Combat Uniform", (
        Skill("Buff All Allies", 10, (Effect(E.ATK_UP, 0.3, 1, T.ALL_ALLIES),)),
        Skill("Gandr", 13, (Effect(E.STUN, 0, 1, T.ONE_ENEMY, probability=5.0),)),
        Skill("Order Change", 13, (Effect(E.ORDER_CHANGE),)),
    )),
    "mages_association": MysticCode("Mystic Code: Mage's Association Uniform", (
        Skill("Cure-All", 10, (Effect(E.HEAL, 2800, 0, T.ALL_ALLIES),)),
        Skill("Spiritron Transfer", 13, (Effect(E.NP_CHARGE, 20, 0, T.ONE_ALLY),)),
        Skill("Command Shuffle", 13, (Effect(E.CARD_SHUFFLE),)),
    )),
    "decisive_battle": MysticCode("Decisive-Battle Chaldea Uniform", (
        Skill("Decisive-Battle Strengthening", 13, (
            Effect(E.ATK_UP, 0.2, 1, T.ALL_ALLIES),
            Effect(E.NP_DMG_UP, 0.2, 1, T.ALL_ALLIES),
        )),
        Skill("Frontal Recovery", 10, (
            Effect(E.HEAL, 3000, 0, T.ONE_ALLY),
            Effect(E.DEBUFF_CLEAR, 0, 0, T.ONE_ALLY),
        )),
        Skill("Order Change", 13, (Effect(E.ORDER_CHANGE),)),
    )),
    "atlas_academy": MysticCode("Atlas Academy Uniform", (
        Skill("Dust of Osiris", 13, (Effect(E.INVULN, 0, 1, T.ONE_ALLY),)),
        Skill("Rain of Isis", 13, (Effect(E.DEBUFF_CLEAR, 0, 0, T.ONE_ALLY),)),
        Skill("Eyes of Medjed", 13, (Effect(E.COOLDOWN_DOWN, 2, 0, T.ONE_ALLY),)),
    )),
    "arctic": MysticCode("Arctic Region Chaldea Uniform", (
        Skill("Purifying Recovery", 10, (
            Effect(E.HEAL, 3000, 0, T.ONE_ALLY),
            Effect(E.DEBUFF_CLEAR, 0, 0, T.ONE_ALLY),
        )),
        Skill("Illusionary Buff", 13, (
            Effect(E.ATK_UP, 0.4, 1, T.ONE_ALLY),
            Effect(E.NP_DMG_UP, 0.2, 1, T.ONE_ALLY),
        )),
        Skill("Predictive Evasion", 12, (Effect(E.EVADE, 0, 3, T.ONE_ALLY, times=1),)),
    )),
    "normal_chaldea": MysticCode("Normal Chaldea Uniform", (
        Skill("Emergency Support", 7, (
            Effect(E.HEAL, 2000, 0, T.ONE_ALLY),
            Effect(E.STAR_GAIN, 15, 0, T.ALL_ALLIES),
        )),
        Skill("Magical Energy Enhancement", 13, (
            Effect(E.ATK_UP, 0.4, 1, T.ONE_ALLY),
            Effect(E.NP_CHARGE, 10, 0, T.ONE_ALLY),
        )),
        Skill("Order Change", 13, (Effect(E.ORDER_CHANGE),)),
    )),
}
