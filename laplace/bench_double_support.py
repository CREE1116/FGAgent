"""Double-Supporter 3-Turn Clear Benchmark & Full Regression Suite for Laplace GRPO R3.

Measures:
  1. Double-Supporter 3T Farming (60 fixed episodes: 20 Buster + 20 Arts + 20 Quick):
     - Buster: Morgan / Arjuna Alter / Archetype: EARTH / Ibuki-Douji + 2x Koyanskaya of Light + Oberon
     - Arts:   Ibuki-Douji (Berserker) / Space Ishtar / Senji Muramasa + 2x Altria Caster + Oberon
     - Quick:  Sen-no-Rikyu / Edmond Dantès / Amor (Caren) + 2x Scáthach-Skadi (Ruler/Caster) + Oberon
     - Mystic Codes: decisive_battle, combat_uniform, normal_chaldea
     - High-HP 3-wave farming: W1 ~30k, W2 ~90k, W3 ~180k-250k
     - Metrics: Win%, 3T%, avgT, OC% (Order Change usage), skipped-color-buff rate, W2/W3 leftover HP.
  2. Optional `--full` regression suite:
     - Farming 3W (50 eps, atlas_na_unseen)
     - Normal 3W (50 eps, atlas_na_unseen)
     - Newbie 40 eps (atlas_na_train, newbie_prob=1.0)
     - 12 Story Bosses x 5 eps = 60 games (Sheba counter-party)
"""
from __future__ import annotations

import argparse
import copy
import time
from dataclasses import replace
from pathlib import Path
from typing import Any

import numpy as np

from env.fgo_sim_env import FGOSimEnv, get_servant_pool
from server.advisor import PolicyRunner
from simulator import EffectType as E, Enemy, Servant, equip_ce
from simulator.quests import STORY_QUESTS

OC_MYSTIC_CODES: tuple[str, ...] = ("decisive_battle", "combat_uniform", "normal_chaldea")

# (dealer_name, dealer_class, ce_choices)
ARCHETYPE_SPECS: dict[str, dict[str, Any]] = {
    "buster": {
        "dealers": [
            ("Morgan", "berserker", ("aerial_drive", "cranking", "golden_sumo", "kaleidoscope_mlb")),
            ("Morgan", "berserker", ("cranking", "aerial_drive", "kaleidoscope_mlb")),
            ("Arjuna (Alter)", "berserker", ("aerial_drive", "cranking", "kaleidoscope_mlb")),
            ("Archetype: EARTH", "moonCancer", ("black_grail_mlb", "aerial_drive", "cranking")),
            ("Ibuki-Douji", "saber", ("aerial_drive", "cranking", "kaleidoscope_mlb")),
        ],
        "supports": [("Koyanskaya of Light", "assassin")],
        "reserve_sup": ("Oberon", "pretender"),
        "color_effect": E.BUSTER_UP,
        "enemy_classes": {
            "berserker": ("saber", "archer", "lancer", "rider", "caster", "assassin"),
            "moonCancer": ("saber", "archer", "lancer", "assassin", "berserker"),
            "saber": ("lancer", "berserker"),
        },
    },
    "arts": {
        "dealers": [
            ("Ibuki-Douji (Berserker)", "berserker", ("ocean_flyer", "black_grail_mlb", "kaleidoscope_mlb")),
            ("Space Ishtar", "avenger", ("ocean_flyer", "black_grail_mlb", "kaleidoscope_mlb")),
            ("Senji Muramasa", "saber", ("ocean_flyer", "black_grail_mlb", "kaleidoscope_mlb")),
        ],
        "supports": [("Altria Caster", "caster")],
        "reserve_sup": ("Oberon", "pretender"),
        "color_effect": E.ARTS_UP,
        "enemy_classes": {
            "berserker": ("saber", "archer", "lancer", "rider", "caster", "assassin"),
            "avenger": ("saber", "archer", "lancer", "rider", "caster", "berserker"),
            "saber": ("lancer", "berserker"),
        },
    },
    "quick": {
        "dealers": [
            ("Sen-no-Rikyu", "berserker", ("traces_of_christmases_past", "kaleidoscope_mlb", "golden_sumo")),
            ("Edmond Dantès", "avenger", ("traces_of_christmases_past", "kaleidoscope_mlb")),
            ("Amor (Caren)", "ruler", ("traces_of_christmases_past", "kaleidoscope_mlb", "golden_sumo")),
        ],
        "supports": [("Scáthach-Skadi (Ruler)", "ruler"), ("Scáthach-Skadi", "caster")],
        "reserve_sup": ("Oberon", "pretender"),
        "color_effect": E.QUICK_UP,
        "enemy_classes": {
            "berserker": ("saber", "archer", "lancer", "rider", "caster", "assassin"),
            "avenger": ("saber", "archer", "lancer", "rider", "caster", "berserker"),
            "ruler": ("saber", "archer", "lancer", "rider", "caster", "berserker"),
        },
    },
}

_POOL_INDEX: dict[tuple[str, str], Servant] | None = None
_FILLERS: list[Servant] | None = None


def _ensure_index() -> tuple[dict[tuple[str, str], Servant], list[Servant]]:
    global _POOL_INDEX, _FILLERS
    if _POOL_INDEX is None:
        pool = get_servant_pool("atlas_na_all")
        _POOL_INDEX = {(s.name, s.class_name): s for s in pool}
        _FILLERS = [s for s in pool if s.atk < 7_500][:12]
    return _POOL_INDEX, _FILLERS  # type: ignore[return-value]


def _clone_servant(s: Servant, *, append2: int = 10, ce_key: str | None = None) -> Servant:
    c = copy.deepcopy(s)
    c = replace(c, append2_level=append2)
    if ce_key:
        c = equip_ce(c, ce_key)
    return c


def make_double_support_battle(
    rng: np.random.Generator,
    archetype: str | None = None,
    mc_key: str | None = None,
) -> tuple[str, dict[str, Any]]:
    """Build a 1-dealer + double color supporter + reserve Oberon 3-wave high-HP farming battle."""
    idx, fillers = _ensure_index()
    arch = archetype or str(rng.choice(["buster", "arts", "quick"]))
    spec = ARCHETYPE_SPECS[arch]

    dealer_name, dealer_cls, ce_choices = spec["dealers"][int(rng.integers(len(spec["dealers"])))]
    dealer_base = idx[(dealer_name, dealer_cls)]
    dealer_ce = str(ce_choices[int(rng.integers(len(ce_choices)))])
    dealer = _clone_servant(dealer_base, append2=10, ce_key=dealer_ce)

    sup_key = spec["supports"][int(rng.integers(len(spec["supports"])))]
    sup_base = idx[sup_key]
    sup1 = _clone_servant(sup_base, append2=0, ce_key="fragment_of_2030_mlb" if rng.random() < 0.35 else None)
    sup2 = _clone_servant(sup_base, append2=0, ce_key=None)

    oberon = _clone_servant(idx[spec["reserve_sup"]], append2=10, ce_key=None)
    f1 = _clone_servant(fillers[int(rng.integers(len(fillers)))], append2=0)
    f2 = _clone_servant(fillers[int(rng.integers(len(fillers)))], append2=0)

    party = [dealer, sup1, sup2, oberon, f1, f2]

    e_classes = spec["enemy_classes"][dealer_cls]
    cls_w1 = str(e_classes[int(rng.integers(len(e_classes)))])
    cls_w2 = str(e_classes[int(rng.integers(len(e_classes)))])
    cls_w3 = str(e_classes[int(rng.integers(len(e_classes)))])

    # Wave 1: 3 mobs ~25k-38k HP
    w1 = [
        Enemy(name=f"W1 Mob {k+1}", class_name=cls_w1, max_hp=int(rng.integers(25_000, 38_000)), atk=3_200, charge_max=3)
        for k in range(3)
    ]
    # Wave 2: 2-3 enemies with a high-HP midboss (85k-115k) where skipping color buff leaves leftover HP
    w2_count = int(rng.choice([2, 3]))
    w2 = [
        Enemy(name="W2 Midboss", class_name=cls_w2, max_hp=int(rng.integers(85_000, 115_000)), atk=4_500, charge_max=4),
    ]
    for k in range(w2_count - 1):
        w2.append(Enemy(name=f"W2 Mob {k+1}", class_name=cls_w2, max_hp=int(rng.integers(32_000, 52_000)), atk=3_500, charge_max=3))
    # Wave 3: 1 boss (180k-250k) + 1-2 mobs (40k-60k) -> needs stacked buffs + Oberon Order Change for 3T
    w3 = [
        Enemy(name="W3 Boss", class_name=cls_w3, max_hp=int(rng.integers(180_000, 250_000)), atk=6_000, charge_max=4),
    ]
    for k in range(int(rng.choice([1, 2]))):
        w3.append(Enemy(name=f"W3 Mob {k+1}", class_name=cls_w3, max_hp=int(rng.integers(40_000, 60_000)), atk=4_000, charge_max=3))

    mc = mc_key or str(rng.choice(OC_MYSTIC_CODES))
    env_kwargs = dict(
        custom_party=party,
        custom_waves=[w1, w2, w3],
        mystic_code_key=mc,
        rich_obs=True,
        speed_clear_mode=True,
    )
    return arch, env_kwargs


def _has_unused_support_color_buff(env: FGOSimEnv, color_eff: E) -> bool:
    """True if a frontline supporter (slot 1 or 2) has an available color-buff skill when entering Attack."""
    eng = env.eng
    for slot in (1, 2):
        if slot >= len(eng.party):
            continue
        s = eng.party[slot]
        if not s.alive:
            continue
        for si, sk in enumerate(s.skills):
            if s.cooldowns[si] > 0:
                continue
            if any(ef.effect_type is color_eff and ef.value >= 0.30 for ef in sk.effects):
                return True
    return False


def eval_double_support(runner: PolicyRunner, n_per_arch: int = 20, seed_base: int = 9000) -> dict[str, Any]:
    """Run fixed-seed double-supporter 3T benchmark across Buster, Arts, and Quick."""
    by_arch: dict[str, dict[str, Any]] = {}
    all_wins, all_3t, all_turns, all_oc = [], [], [], []
    all_skip_buff, all_w2_rem, all_w3_rem = [], [], []

    for ai, arch in enumerate(("buster", "arts", "quick")):
        color_eff = ARCHETYPE_SPECS[arch]["color_effect"]
        wins, t3s, turns, ocs = [], [], [], []
        skip_turns, total_attack_turns = 0, 0
        w2_rems, w3_rems = [], []

        for ep in range(n_per_arch):
            rng = np.random.default_rng(seed_base + ai * 1000 + ep)
            mc = OC_MYSTIC_CODES[ep % len(OC_MYSTIC_CODES)]
            _, env_kw = make_double_support_battle(rng, archetype=arch, mc_key=mc)
            env = FGOSimEnv(enable_logging=False, **env_kw)
            obs, _ = env.reset(seed=seed_base + ai * 1000 + ep)
            done = False
            used_oc = False
            prev_wave = 0
            w2_checked = False
            w3_checked = False

            while not done:
                mask = env.action_masks()
                act = int(runner.best_actions(obs[None], mask[None])[0])
                if 36 <= act < 45:
                    used_oc = True
                # Action 45..55 executes the turn's card/NP attack chain
                if act >= 45:
                    total_attack_turns += 1
                    if _has_unused_support_color_buff(env, color_eff):
                        skip_turns += 1
                prev_wave = env.eng.wave_idx
                prev_turn = env.eng.turn
                obs, _, term, trunc, info = env.step(act)
                # After an attack turn completes (turn incremented), record leftover HP if Wave 2/3 was not cleared
                if env.eng.turn > prev_turn and not (term or trunc):
                    if prev_wave == 1 and env.eng.wave_idx == 1 and not w2_checked:
                        w2_rems.append(sum(e.hp for e in env.eng.enemies if e.alive))
                        w2_checked = True
                    elif prev_wave == 2 and env.eng.wave_idx == 2 and not w3_checked:
                        w3_rems.append(sum(e.hp for e in env.eng.enemies if e.alive))
                        w3_checked = True
                done = term or trunc

            win = bool(info.get("win", False))
            turn = int(info.get("turn", env.eng.turn))
            wins.append(int(win))
            t3s.append(int(win and turn <= 3))
            turns.append(turn)
            ocs.append(int(used_oc))
            if not w2_checked:
                w2_rems.append(0)
            if not w3_checked:
                w3_rems.append(0)

        skip_rate = skip_turns / max(total_attack_turns, 1)
        by_arch[arch] = {
            "n": n_per_arch,
            "win_rate": float(np.mean(wins)),
            "t3_rate": float(np.mean(t3s)),
            "avg_turn": float(np.mean(turns)),
            "oc_rate": float(np.mean(ocs)),
            "skip_buff_rate": float(skip_rate),
            "avg_w2_rem_hp": float(np.mean(w2_rems)),
            "avg_w3_rem_hp": float(np.mean(w3_rems)),
        }
        all_wins.extend(wins)
        all_3t.extend(t3s)
        all_turns.extend(turns)
        all_oc.extend(ocs)
        all_skip_buff.append(skip_rate)
        all_w2_rem.extend(w2_rems)
        all_w3_rem.extend(w3_rems)

    return {
        "overall": {
            "n": len(all_wins),
            "win_rate": float(np.mean(all_wins)),
            "t3_rate": float(np.mean(all_3t)),
            "avg_turn": float(np.mean(all_turns)),
            "oc_rate": float(np.mean(all_oc)),
            "skip_buff_rate": float(np.mean(all_skip_buff)),
            "avg_w2_rem_hp": float(np.mean(all_w2_rem)),
            "avg_w3_rem_hp": float(np.mean(all_w3_rem)),
        },
        "by_arch": by_arch,
    }


def eval_regression_suite(runner: PolicyRunner) -> dict[str, Any]:
    """Run all 4 regression benchmarks matching GRPO R2 promotion criteria."""
    out: dict[str, Any] = {}

    for name, kw, n_eps, seed0 in (
        ("farm_3w", dict(pool_mode="atlas_na_unseen", rich_obs=True, farming_prob=1.0, ce_prob=0.8, fixed_total_waves=3), 50, 7000),
        ("normal_3w", dict(pool_mode="atlas_na_unseen", rich_obs=True, fixed_total_waves=3), 50, 7200),
        ("newbie_40", dict(pool_mode="atlas_na_train", rich_obs=True, newbie_prob=1.0), 40, 7500),
    ):
        wins, turns = [], []
        for ep in range(n_eps):
            env = FGOSimEnv(enable_logging=False, **kw)
            obs, _ = env.reset(seed=seed0 + ep)
            done = False
            while not done:
                mask = env.action_masks()
                act = int(runner.best_actions(obs[None], mask[None])[0])
                obs, _, term, trunc, info = env.step(act)
                done = term or trunc
            wins.append(int(info["win"]))
            turns.append(int(info.get("turn", env.eng.turn)))
        out[name] = {"win_rate": float(np.mean(wins)), "wins": int(sum(wins)), "n": n_eps, "avg_turn": float(np.mean(turns))}

    # 12 Story Bosses x 5 eps = 60 games (identical setup to laplace/boss_distill.py)
    from laplace.exp_distill_probe import _draft_sheba_party, _eval_boss

    bosses = list(STORY_QUESTS)
    b_wins = 0
    b_rems = []
    b_detail = {}
    for i, b in enumerate(bosses):
        party, ces = _draft_sheba_party(b, seed=500 + i)
        res = _eval_boss(b, runner, party, ce_keys=ces, episodes=5, seed_start=4000)
        b_wins += res["wins"]
        b_rems.append(res["avg_hp_left"])
        b_detail[b] = (res["wins"], res["avg_hp_left"])
    out["bosses_60"] = {
        "wins": b_wins,
        "n": len(bosses) * 5,
        "win_rate": b_wins / (len(bosses) * 5),
        "avg_hp_left": float(np.mean(b_rems)),
        "detail": b_detail,
    }
    return out


def print_report(label: str, ds: dict[str, Any], reg: dict[str, Any] | None = None) -> None:
    print(f"\n=== Double-Supporter 3T Benchmark [{label}] ===")
    print(f"{'Arch':<10} | {'Win%':>6} | {'3T%':>6} | {'AvgT':>6} | {'OC%':>6} | {'SkipBuff':>8} | {'W2 RemHP':>9} | {'W3 RemHP':>9}")
    print("-" * 80)
    for arch in ("buster", "arts", "quick"):
        r = ds["by_arch"][arch]
        print(
            f"{arch:<10} | {r['win_rate']*100:5.1f}% | {r['t3_rate']*100:5.1f}% | {r['avg_turn']:5.2f}T | "
            f"{r['oc_rate']*100:5.1f}% | {r['skip_buff_rate']*100:7.1f}% | {r['avg_w2_rem_hp']:9,.0f} | {r['avg_w3_rem_hp']:9,.0f}"
        )
    o = ds["overall"]
    print("-" * 80)
    print(
        f"{'OVERALL':<10} | {o['win_rate']*100:5.1f}% | {o['t3_rate']*100:5.1f}% | {o['avg_turn']:5.2f}T | "
        f"{o['oc_rate']*100:5.1f}% | {o['skip_buff_rate']*100:7.1f}% | {o['avg_w2_rem_hp']:9,.0f} | {o['avg_w3_rem_hp']:9,.0f}"
    )

    if reg:
        print(f"\n=== Regression Suite [{label}] ===")
        for k in ("farm_3w", "normal_3w", "newbie_40"):
            r = reg[k]
            print(f"  {k:<12} | win={r['win_rate']*100:5.1f}% ({r['wins']}/{r['n']}) | avgT={r['avg_turn']:.2f}T")
        b = reg["bosses_60"]
        print(f"  {'bosses_60':<12} | win={b['win_rate']*100:5.1f}% ({b['wins']}/{b['n']}) | avg_hp_left={b['avg_hp_left']:.1f}%")


def main() -> None:
    parser = argparse.ArgumentParser(description="Double-Supporter 3T Benchmark & Regression Suite")
    parser.add_argument("--model", type=str, default="models/fgo_sim_token_v1_best.onnx")
    parser.add_argument("--n-per-arch", type=int, default=20)
    parser.add_argument("--full", action="store_true", help="Also run full regression suite (farm/normal/newbie/12-boss)")
    args = parser.parse_args()

    t0 = time.perf_counter()
    runner = PolicyRunner(args.model)
    ds = eval_double_support(runner, n_per_arch=args.n_per_arch)
    reg = eval_regression_suite(runner) if args.full else None
    print_report(Path(args.model).name, ds, reg)
    print(f"\n[Done in {time.perf_counter() - t0:.1f}s]")


if __name__ == "__main__":
    main()
