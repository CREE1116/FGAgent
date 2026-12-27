"""Prototype 10-dimensional Mystic Code feature encoder for Sheba v5 (445d -> 455d, SCHEMA=2).

Implements `docs/GOAL_AND_REQUIREMENTS.md` section 47 without modifying the current
production 445-dim `DeckEncoder` (`sheba/deck_net.py`) or breaking any existing tests.

Feature layout (`[445..454]`, 10 floats):
  0. `has_order_change`    : 0 or 1 (`E.ORDER_CHANGE`)
  1. `atk_or_np_dmg_up`    : clip((ATK_UP + NP_DMG_UP + POWER_UP) / 0.5, 0, 2)
  2. `card_buff_match_dps` : clip(matching BUSTER/ARTS/QUICK_UP / 0.5, 0, 2)
  3. `np_charge`           : clip(ally NP_CHARGE / 20.0, 0, 2)
  4. `invuln_or_evade`     : 0 or 1 (`INVULN`, `SPECIAL_INVULN`, `EVADE`)
  5. `guts_or_heal`        : 0 or 1 (`GUTS`, `GUTS_RATE`, `HEAL`, `HP_REGEN`)
  6. `cd_down`             : clip(COOLDOWN_DOWN / 2.0, 0, 1)
  7. `debuff_clear`        : 0 or 1 (`DEBUFF_CLEAR`)
  8. `stun_or_seal`        : 0 or 1 (`STUN`, `CHARM`, `NP_SEAL`, `SKILL_SEAL`, `CHARGE_DOWN`)
  9. `star_gain_or_crit`   : 0 or 1 (`STAR_GAIN`, `STAR_REGEN`, `CRIT_DMG_UP`, `STAR_ABSORB`)

If Mystic Code is `None` or unrecognized, all 10 features are `0.0`.
"""
from __future__ import annotations

from collections.abc import Sequence

import numpy as np

from simulator import CardType, EffectType as E, MYSTIC_CODES, MysticCode, Servant

MC_DIM = 10
MC_FEATURE_NAMES: tuple[str, ...] = (
    "mc_has_order_change",
    "mc_atk_or_np_dmg_up",
    "mc_card_buff_match_dps",
    "mc_np_charge",
    "mc_invuln_or_evade",
    "mc_guts_or_heal",
    "mc_cd_down",
    "mc_debuff_clear",
    "mc_stun_or_seal",
    "mc_star_gain_or_crit",
)

_CARD_EFFECT: dict[CardType, E] = {
    CardType.BUSTER: E.BUSTER_UP,
    CardType.ARTS: E.ARTS_UP,
    CardType.QUICK: E.QUICK_UP,
}


def primary_frontline_dps_card(party: Sequence[Servant | None]) -> CardType | None:
    """Return the NP card type of the strongest attacking servant in the frontline (slots 0..2)."""
    front = [s for s in party[:3] if s is not None and s.noble_phantasm.damage_mult > 0]
    if not front:
        return None
    best = max(front, key=lambda s: s.atk * s.noble_phantasm.damage_mult)
    return best.noble_phantasm.card_type


def resolve_mystic_code(mc: str | MysticCode | None) -> MysticCode | None:
    if mc is None:
        return None
    if isinstance(mc, MysticCode):
        return mc
    return MYSTIC_CODES.get(mc)


def encode_mystic_code(
    mc: str | MysticCode | None,
    dps_card: CardType | None = None,
    party: Sequence[Servant | None] | None = None,
) -> np.ndarray:
    """Encode a Mystic Code into a 10-dim float32 vector per GOAL_AND_REQUIREMENTS #47."""
    vec = np.zeros(MC_DIM, dtype=np.float32)
    resolved = resolve_mystic_code(mc)
    if resolved is None:
        return vec

    if dps_card is None and party is not None:
        dps_card = primary_frontline_dps_card(party)
    match_eff = _CARD_EFFECT.get(dps_card) if dps_card is not None else None

    atk_np = 0.0
    card_match = 0.0
    np_charge = 0.0
    cd_down = 0.0

    for sk in resolved.skills:
        for ef in sk.effects:
            et = ef.effect_type
            if et is E.ORDER_CHANGE:
                vec[0] = 1.0
            elif et in (E.ATK_UP, E.NP_DMG_UP, E.POWER_UP):
                atk_np += float(ef.value)
            elif match_eff is not None and et is match_eff:
                card_match += float(ef.value)
            elif et is E.NP_CHARGE:
                np_charge += float(ef.value)
            elif et in (E.INVULN, E.SPECIAL_INVULN, E.EVADE):
                vec[4] = 1.0
            elif et in (E.GUTS, E.GUTS_RATE, E.HEAL, E.HP_REGEN):
                vec[5] = 1.0
            elif et is E.COOLDOWN_DOWN:
                cd_down += float(ef.value)
            elif et is E.DEBUFF_CLEAR:
                vec[7] = 1.0
            elif et in (E.STUN, E.CHARM, E.NP_SEAL, E.SKILL_SEAL, E.CHARGE_DOWN):
                vec[8] = 1.0
            elif et in (E.STAR_GAIN, E.STAR_REGEN, E.CRIT_DMG_UP):
                vec[9] = 1.0

    vec[1] = float(np.clip(atk_np / 0.5, 0.0, 2.0))
    vec[2] = float(np.clip(card_match / 0.5, 0.0, 2.0))
    vec[3] = float(np.clip(np_charge / 20.0, 0.0, 2.0))
    vec[6] = float(np.clip(cd_down / 2.0, 0.0, 1.0))
    return vec


def append_mystic_code_features(
    base_445d: np.ndarray,
    mc: str | MysticCode | None,
    party: Sequence[Servant | None] | None = None,
    dps_card: CardType | None = None,
) -> np.ndarray:
    """Concatenate `[N, 445]` (or `[445]`) base DeckEncoder features with the 10-dim Mystic Code block."""
    mc_vec = encode_mystic_code(mc, dps_card=dps_card, party=party)
    arr = np.asarray(base_445d, dtype=np.float32)
    if arr.ndim == 1:
        return np.concatenate([arr, mc_vec], axis=0)
    mc_batch = np.broadcast_to(mc_vec[None, :], (arr.shape[0], MC_DIM))
    return np.concatenate([arr, mc_batch], axis=1)


def run_self_tests() -> None:
    """Unit tests verifying all 7 Mystic Codes, None/unknown handling, color match, and 445->455d concat."""
    from simulator import Effect, Skill, TargetType as T

    # 1. None / unknown -> all zeros
    assert np.allclose(encode_mystic_code(None), 0.0)
    assert np.allclose(encode_mystic_code("unknown_mc_key"), 0.0)

    # 2. All 7 registered Mystic Codes have valid ranges and expected flags
    expected_oc = {"combat_uniform", "decisive_battle", "normal_chaldea"}
    for key in ("chaldea", "combat_uniform", "mages_association", "decisive_battle", "atlas_academy", "arctic", "normal_chaldea"):
        v = encode_mystic_code(key, dps_card=CardType.BUSTER)
        assert v.shape == (10,) and v.dtype == np.float32
        assert np.all(np.isfinite(v))
        assert v[0] == (1.0 if key in expected_oc else 0.0), f"{key} OC mismatch"

    # 3. Specific value spot checks
    dec = encode_mystic_code("decisive_battle")
    assert np.isclose(dec[1], 0.4 / 0.5)  # 20% ATK + 20% NP dmg = 0.4 -> 0.8
    assert dec[5] == 1.0 and dec[7] == 1.0  # heal + debuff clear

    comb = encode_mystic_code("combat_uniform")
    assert np.isclose(comb[1], 0.3 / 0.5) and comb[8] == 1.0  # 30% ATK + Gandr stun

    norm = encode_mystic_code("normal_chaldea")
    assert np.isclose(norm[1], 0.4 / 0.5) and np.isclose(norm[3], 10.0 / 20.0) and norm[9] == 1.0  # 40% ATK, 10% NP, 15 stars

    atlas = encode_mystic_code("atlas_academy")
    assert atlas[4] == 1.0 and atlas[6] == 1.0 and atlas[7] == 1.0  # invuln, 2T CD down, debuff clear

    mages = encode_mystic_code("mages_association")
    assert np.isclose(mages[3], 20.0 / 20.0) and mages[5] == 1.0  # 20% NP charge, heal

    # 4. Card-buff matching DPS color
    custom_buster_mc = MysticCode("Anniversary Blonde", (
        Skill("Mana Burst", 13, (Effect(E.BUSTER_UP, 0.6, 1, T.ONE_ALLY),)),
    ))
    assert np.isclose(encode_mystic_code(custom_buster_mc, dps_card=CardType.BUSTER)[2], 0.6 / 0.5)
    assert encode_mystic_code(custom_buster_mc, dps_card=CardType.ARTS)[2] == 0.0

    # 5. 445d -> 455d concatenation
    x1 = np.zeros(445, dtype=np.float32)
    y1 = append_mystic_code_features(x1, "decisive_battle")
    assert y1.shape == (455,) and y1[445] == 1.0
    x2 = np.zeros((4, 445), dtype=np.float32)
    y2 = append_mystic_code_features(x2, "normal_chaldea")
    assert y2.shape == (4, 455) and np.all(y2[:, 445] == 1.0)
    print(f"[OK] All mystic_code_encoder self-tests passed ({len(MYSTIC_CODES)} registered Mystic Codes).")


if __name__ == "__main__":
    run_self_tests()
