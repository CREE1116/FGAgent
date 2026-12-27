"""Laplace GRPO (Group Relative Policy Optimization) — Outcome-Based RL to Escape Local Optima.

Why GRPO instead of raw PPO or single-teacher BC?
  - FGO has no single "right" playstyle (3-turn Buster loops, Arts stalls, Order-Change bursts, etc.).
  - Raw PPO suffers from Critic instability and catastrophic forgetting across mixed easy/boss battles.
  - Single-teacher BC + strong KL is trapped inside `token_v1`'s local optimum.
  - GRPO plays `G` rollouts (default 8: 1 greedy + 7 temperature-sampled) of the EXACT SAME battle
    (same party, same enemies, same battle seed), computes pure outcome rewards (win + speed + survivors,
    or HP progress on loss), normalizes advantages WITHIN each battle group, skips zero-variance groups,
    and updates the policy with a clipped surrogate objective + gentle KL anchor to the reference policy.

Drop-in compatible with `1611d -> 56a` ONNX (no app schema change required).
"""
from __future__ import annotations

import argparse
import copy
import shutil
import time
from pathlib import Path
from typing import Any

import numpy as np
import onnxruntime as ort
import torch
import torch.nn.functional as nnf

from env.fgo_sim_env import FGOSimEnv
from laplace.bench_double_support import OC_MYSTIC_CODES, make_double_support_battle
from laplace.boss_distill import HARD_BOSSES
from server.advisor import PolicyRunner
from sheba import deck_builder as db
from sheba import deck_net as dn
from simulator import CRAFT_ESSENCES, equip_ce, formulas as F
from simulator.models import EffectType as E
from simulator.quests import STORY_QUESTS, load_quest, load_quest_rules


def _dps_score_boss(s: Any, waves: Any) -> float:
    np_, score = s.noble_phantasm, 0.0
    if np_.damage_mult <= 0:
        return 0.01
    card_mod = db._own_total(s, db.CARD_BUFF[np_.card_type])
    atk_mod, np_mod = db._own_total(s, E.ATK_UP), db._own_total(s, E.NP_DMG_UP)
    ready = 0.55 + 0.45 * min(db._own_total(s, E.NP_CHARGE) / 100, 1.0)
    for wave in waves:
        bar_hp = max(sum(e.max_hp for e in wave), 1)
        np_hits, card_hits, threat = [], [], 0.0
        for e in wave:
            match = dict(atk_class=s.class_name, def_class=e.class_name, atk_attr=s.attribute, def_attr=e.attribute)
            dmg = F.np_damage(
                s.atk, np_.card_type, np_.damage_mult, card_mod=card_mod, atk_mod=atk_mod, np_dmg_mod=np_mod,
                special_mult=np_.special_mult if e.matches(np_.special_traits) else 1.0, **match,
            )
            np_hits.append(min(dmg, e.max_hp))
            card_hits.append(sum(F.card_damage(s.atk, c, 2, atk_mod=atk_mod / 2, **match) for c in s.deck))
            threat += F.class_advantage(e.class_name, s.class_name) / len(wave)
        np_total = sum(np_hits) if np_.is_aoe else max(np_hits)
        dmg_term = ready * np_total / bar_hp + 0.5 * min(max(card_hits) / bar_hp, 1.0)
        score += dmg_term / (0.65 + 0.35 * threat)
    return score / len(waves)


def _sample_battle_spec(
    rng: np.random.Generator,
    sheba_sess: ort.InferenceSession,
    friends: list[tuple[Any, str]],
    double_support_prob: float = 0.35,
) -> tuple[str, dict[str, Any], int]:
    """Sample a battle configuration across double-supporter 3T, farming, normal/newbie, and Part 2 bosses."""
    r = float(rng.random())
    seed = int(rng.integers(10_000, 999_999))
    if r < double_support_prob:
        _, env_kw = make_double_support_battle(rng)
        return "double_support", env_kw, seed
    rem = (r - double_support_prob) / max(1.0 - double_support_prob, 1e-6)
    if rem < 0.38:
        return "farming", dict(
            pool_mode="atlas_na_all",
            rich_obs=True,
            farming_prob=1.0,
            ce_prob=0.85,
            meta_prob=0.75,
            speed_clear_mode=True,
        ), seed
    if rem < 0.70:
        newbie = 1.0 if rng.random() < 0.50 else 0.0
        return "normal", dict(
            pool_mode="atlas_na_all",
            rich_obs=True,
            newbie_prob=newbie,
            ce_prob=0.0 if newbie > 0 else 0.45,
            speed_clear_mode=True,
        ), seed

    # Part 2 / Story Boss with realistic friend support + fixed DPS scoring so it's genuinely winnable
    boss_key = str(HARD_BOSSES[int(rng.integers(len(HARD_BOSSES)))])
    waves = load_quest(boss_key)
    rules = load_quest_rules(boss_key)
    box = dn.sample_box(36, "atlas_na_all", rng, early=False)
    ce_pool = list(CRAFT_ESSENCES)
    orig_dps = db._dps_score
    db._dps_score = _dps_score_boss
    try:
        props = dn.propose_decks(box, ce_pool, waves, 60, rng, friends)
    finally:
        db._dps_score = orig_dps
    enc = dn.DeckEncoder(waves, field_traits=rules["field_traits"])
    feats = enc.encode([(p.deck.party, [c or None for c in p.deck.ce_keys]) for p in props])
    scores = sheba_sess.run(None, {sheba_sess.get_inputs()[0].name: feats})[0][:, 1]
    top3 = np.argsort(scores)[::-1][: min(3, len(scores))]
    best = props[int(rng.choice(top3))].deck
    equipped = [equip_ce(s, c) if c else s for s, c in zip(best.party, best.ce_keys, strict=True)]
    return "boss", dict(
        custom_party=equipped,
        custom_waves=waves,
        mystic_code_key="combat_uniform",
        custom_field_traits=rules["field_traits"],
        disable_order_change=rules["disable_order_change"],
        rich_obs=True,
    ), seed


def _outcome_reward(env: FGOSimEnv, info: dict[str, Any]) -> float:
    """Pure outcome reward: win + non-linear speed/3T clear bonus + survivors, or HP progress on loss.
    Zero skill penalty (skills are free to use; buff stacking that lowers clear turn is directly rewarded).
    """
    eng = env.eng
    if info.get("win"):
        turn = int(info.get("turn", eng.turn))
        survivors = sum(1 for s in (*eng.party, *eng.reserve) if s.alive)
        speed = max(0, 16 - turn) * 0.07
        fast_bonus = 0.0
        if len(eng.waves) >= 3:
            if turn <= 3:
                fast_bonus = 0.45
            elif turn == 4:
                fast_bonus = 0.22
            elif turn == 5:
                fast_bonus = 0.08
        return 1.0 + speed + fast_bonus + 0.015 * survivors
    total_hp = sum(e.max_hp + sum(e.break_bars) for w in eng.waves for e in w)
    rem_waves = sum(e.max_hp + sum(e.break_bars) for w in eng.waves[eng.wave_idx + 1 :] for e in w)
    rem_cur = sum(e.hp + sum(e.break_bars[e.bars_broken :]) for e in eng.enemies if e.alive)
    progress = 1.0 - min((rem_waves + rem_cur) / max(total_hp, 1), 1.0)
    return 0.45 * progress


@torch.inference_mode()
def _rollout_group(
    policy: Any,
    env_kwargs: dict[str, Any],
    seed: int,
    group_size: int,
    temperature: float,
    device: str,
) -> tuple[list[dict[str, Any]], np.ndarray]:
    """Play `group_size` rollouts of the EXACT same battle in lockstep batched inference (1 greedy + G-1 sampled)."""
    envs = [FGOSimEnv(enable_logging=False, **env_kwargs) for _ in range(group_size)]
    obs_list = [e.reset(seed=seed)[0] for e in envs]
    done = [False] * group_size
    infos: list[dict[str, Any]] = [{} for _ in range(group_size)]
    trajs: list[dict[str, list[Any]]] = [{"obs": [], "mask": [], "act": [], "logp": []} for _ in range(group_size)]

    policy.eval()
    while not all(done):
        active = [i for i, d in enumerate(done) if not d]
        ob_arr = np.stack([obs_list[i] for i in active]).astype(np.float32)
        mk_arr = np.stack([envs[i].action_masks() for i in active]).astype(np.float32)
        ob_t = torch.from_numpy(ob_arr).to(device)
        dist = policy.get_distribution(ob_t, action_masks=mk_arr)
        logits = dist.distribution.logits  # already masked to -1e8 for illegal actions
        log_probs_base = nnf.log_softmax(logits, dim=-1)

        # Rollout 0 is greedy anchor; rollouts 1..G-1 sample with temperature for exploration
        scaled = logits / max(temperature, 1e-3)
        probs = nnf.softmax(scaled, dim=-1)
        sampled = torch.multinomial(probs, num_samples=1).squeeze(-1)
        greedy = logits.argmax(dim=-1)

        acts_cpu = []
        logps_cpu = []
        for idx_in_batch, env_i in enumerate(active):
            a = int(greedy[idx_in_batch].item()) if env_i == 0 else int(sampled[idx_in_batch].item())
            lp = float(log_probs_base[idx_in_batch, a].item())
            acts_cpu.append(a)
            logps_cpu.append(lp)

        for idx_in_batch, env_i in enumerate(active):
            a = acts_cpu[idx_in_batch]
            trajs[env_i]["obs"].append(ob_arr[idx_in_batch])
            trajs[env_i]["mask"].append(mk_arr[idx_in_batch])
            trajs[env_i]["act"].append(a)
            trajs[env_i]["logp"].append(logps_cpu[idx_in_batch])
            nxt, _, term, trunc, info = envs[env_i].step(a)
            obs_list[env_i] = nxt
            if term or trunc:
                done[env_i] = True
                infos[env_i] = info

    rewards = np.array([_outcome_reward(e, inf) for e, inf in zip(envs, infos, strict=True)], dtype=np.float32)
    packed = []
    for i in range(group_size):
        packed.append({
            "obs": np.stack(trajs[i]["obs"]).astype(np.float32),
            "mask": np.stack(trajs[i]["mask"]).astype(np.float32),
            "act": np.array(trajs[i]["act"], dtype=np.int64),
            "logp": np.array(trajs[i]["logp"], dtype=np.float32),
            "win": bool(infos[i].get("win", False)),
            "turn": int(infos[i].get("turn", envs[i].eng.turn)),
        })
    return packed, rewards


@torch.inference_mode()
def _quick_eval(policy: Any, device: str, n_eps: int = 20) -> dict[str, float]:
    """Fast eval on unseen farming + newbie story + double-supporter 3T to track progress & guard forgetting."""
    policy.eval()
    out: dict[str, float] = {}
    for label, kw in (
        ("farm", dict(pool_mode="atlas_na_unseen", rich_obs=True, farming_prob=1.0, ce_prob=0.8, fixed_total_waves=3)),
        ("newbie", dict(pool_mode="atlas_na_train", rich_obs=True, newbie_prob=1.0)),
    ):
        wins, turns = [], []
        for ep in range(n_eps):
            env = FGOSimEnv(enable_logging=False, **kw)
            obs, _ = env.reset(seed=7500 + ep)
            done = False
            while not done:
                mask = env.action_masks()
                ob_t = torch.from_numpy(obs[None].astype(np.float32)).to(device)
                logits = policy.get_distribution(ob_t, action_masks=mask[None]).distribution.logits
                act = int(logits.argmax(dim=-1).item())
                obs, _, term, trunc, info = env.step(act)
                done = term or trunc
            wins.append(int(info["win"]))
            turns.append(int(info.get("turn", env.eng.turn)))
        out[f"{label}_win"] = float(np.mean(wins))
        out[f"{label}_turn"] = float(np.mean(turns))

    # Double-supporter 3T quick slice (18 eps: 6 Buster / 6 Arts / 6 Quick)
    ds_wins, ds_3t, ds_turns, ds_oc = [], [], [], []
    for ai, arch in enumerate(("buster", "arts", "quick")):
        for ep in range(6):
            rng = np.random.default_rng(9500 + ai * 100 + ep)
            _, kw = make_double_support_battle(rng, archetype=arch, mc_key=OC_MYSTIC_CODES[ep % len(OC_MYSTIC_CODES)])
            env = FGOSimEnv(enable_logging=False, **kw)
            obs, _ = env.reset(seed=9500 + ai * 100 + ep)
            done, used_oc = False, False
            while not done:
                mask = env.action_masks()
                ob_t = torch.from_numpy(obs[None].astype(np.float32)).to(device)
                logits = policy.get_distribution(ob_t, action_masks=mask[None]).distribution.logits
                act = int(logits.argmax(dim=-1).item())
                if 36 <= act < 45:
                    used_oc = True
                obs, _, term, trunc, info = env.step(act)
                done = term or trunc
            w = bool(info["win"])
            t = int(info.get("turn", env.eng.turn))
            ds_wins.append(int(w))
            ds_3t.append(int(w and t <= 3))
            ds_turns.append(t)
            ds_oc.append(int(used_oc))
    out["ds_win"] = float(np.mean(ds_wins))
    out["ds_3t"] = float(np.mean(ds_3t))
    out["ds_turn"] = float(np.mean(ds_turns))
    out["ds_oc"] = float(np.mean(ds_oc))
    return out


def train_grpo(args: argparse.Namespace) -> None:
    from sb3_contrib import MaskablePPO
    import laplace.token_policy  # noqa: F401
    from laplace.export_onnx import export_model

    torch.set_num_threads(min(4, max(1, args.cpu_threads)))
    device = ("cuda" if torch.cuda.is_available() else "cpu") if args.device == "auto" else args.device
    print(
        f"[GRPO] device={device} | threads={torch.get_num_threads()} | rounds={args.rounds} | "
        f"battles/round={args.battles_per_round} | G={args.group_size} | temp={args.temperature} | "
        f"lr={args.lr} | kl={args.kl_coef} | ds_prob={args.double_support_prob}",
        flush=True,
    )

    model = MaskablePPO.load(str(args.base_zip), device=device)
    policy = model.policy
    ref_policy = copy.deepcopy(policy).to(device)
    ref_policy.eval()
    for p in ref_policy.parameters():
        p.requires_grad_(False)

    # Freeze value_net so GRPO only updates feature extractor + actor (saves compute, zero critic drift)
    actor_params = [p for n, p in policy.named_parameters() if "value_net" not in n and "vf" not in n]
    opt = torch.optim.AdamW(actor_params, lr=args.lr, weight_decay=1e-4)

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    sheba_path = "models/experiments/sheba_group_attn_v4.onnx"
    if not Path(sheba_path).exists():
        sheba_path = "models/deck_net.onnx"
    sheba_sess = ort.InferenceSession(sheba_path, opts, providers=["CPUExecutionProvider"])
    friends = [(db._support_member(spec, "friend")[0], "kaleidoscope_mlb") for spec in dn.FRIEND_SUPPORTS]

    rng = np.random.default_rng(args.seed)
    base_eval = _quick_eval(policy, device, n_eps=20)
    print(
        f"  [Init Eval] farm={base_eval['farm_win']*100:.1f}% (T={base_eval['farm_turn']:.2f}) | "
        f"newbie={base_eval['newbie_win']*100:.1f}% (T={base_eval['newbie_turn']:.2f}) | "
        f"ds3T={base_eval['ds_3t']*100:.1f}% (T={base_eval['ds_turn']:.2f}, OC={base_eval['ds_oc']*100:.0f}%)",
        flush=True,
    )
    best_score = (
        base_eval["newbie_win"] * 1.0
        + base_eval["farm_win"] * 0.5
        - base_eval["farm_turn"] * 0.03
        + base_eval["ds_3t"] * 0.8
        - base_eval["ds_turn"] * 0.08
    )
    t0 = time.perf_counter()

    for rnd in range(1, args.rounds + 1):
        all_obs, all_mask, all_act, all_old_lp, all_adv = [], [], [], [], []
        active_groups = 0
        greedy_wins, best_wins, turns_greedy, turns_best = [], [], [], []

        for _ in range(args.battles_per_round):
            _, env_kw, bseed = _sample_battle_spec(
                rng, sheba_sess, friends, double_support_prob=args.double_support_prob
            )
            trajs, rewards = _rollout_group(policy, env_kw, bseed, args.group_size, args.temperature, device)
            greedy_wins.append(int(trajs[0]["win"]))
            best_wins.append(int(any(t["win"] for t in trajs)))
            turns_greedy.append(trajs[0]["turn"])
            win_turns = [t["turn"] for t in trajs if t["win"]]
            turns_best.append(min(win_turns) if win_turns else trajs[0]["turn"])

            std = float(rewards.std())
            if std < 1e-4:
                continue  # zero-variance group -> skip
            active_groups += 1
            advs = np.clip((rewards - float(rewards.mean())) / (std + 1e-6), -2.5, 2.5)
            for t, a in zip(trajs, advs, strict=True):
                all_obs.append(t["obs"])
                all_mask.append(t["mask"])
                all_act.append(t["act"])
                all_old_lp.append(t["logp"])
                all_adv.append(np.full(len(t["act"]), float(a), dtype=np.float32))

        if not all_act:
            print(f"  [Round {rnd:3d}/{args.rounds}] no non-zero variance groups, skipping update", flush=True)
            continue

        X = torch.from_numpy(np.concatenate(all_obs, axis=0)).to(device)
        M = np.concatenate(all_mask, axis=0)
        A = torch.from_numpy(np.concatenate(all_act, axis=0)).to(device)
        OLD_LP = torch.from_numpy(np.concatenate(all_old_lp, axis=0)).to(device)
        ADV = torch.from_numpy(np.concatenate(all_adv, axis=0)).to(device)
        n = len(A)

        # Reference logits for gentle KL anchor
        ref_logits_list = []
        with torch.inference_mode():
            for s in range(0, n, 512):
                e = min(n, s + 512)
                ref_logits_list.append(ref_policy.get_distribution(X[s:e], action_masks=M[s:e]).distribution.logits)
        REF_LOGITS = torch.cat(ref_logits_list, dim=0)

        policy.train()
        tot_pg = tot_kl = tot_ent = 0.0
        nb = 0
        for _ in range(args.k_epochs):
            perm = torch.randperm(n, device=device)
            for s in range(0, n, args.batch_size):
                idx = perm[s : s + args.batch_size]
                idx_cpu = idx.cpu().numpy()
                dist = policy.get_distribution(X[idx], action_masks=M[idx_cpu])
                logits = dist.distribution.logits
                log_p = nnf.log_softmax(logits, dim=-1)
                new_lp = log_p.gather(1, A[idx].unsqueeze(1)).squeeze(1)

                ratio = torch.exp(torch.clamp(new_lp - OLD_LP[idx], -5.0, 5.0))
                surr1 = ratio * ADV[idx]
                surr2 = torch.clamp(ratio, 1.0 - args.clip_eps, 1.0 + args.clip_eps) * ADV[idx]
                pg_loss = -torch.min(surr1, surr2).mean()

                # KL(ref || new) over legal actions
                p_ref = nnf.softmax(REF_LOGITS[idx], dim=-1)
                log_p_ref = nnf.log_softmax(REF_LOGITS[idx], dim=-1)
                kl = (p_ref * (log_p_ref - log_p)).sum(dim=-1).mean()

                p_cur = nnf.softmax(logits, dim=-1)
                ent = -(p_cur * log_p).sum(dim=-1).mean()

                loss = pg_loss + args.kl_coef * kl - args.ent_coef * ent
                opt.zero_grad()
                loss.backward()
                torch.nn.utils.clip_grad_norm_(actor_params, 0.5)
                opt.step()

                tot_pg += float(pg_loss.item())
                tot_kl += float(kl.item())
                tot_ent += float(ent.item())
                nb += 1

        print(
            f"  [Round {rnd:3d}/{args.rounds}] groups={active_groups}/{args.battles_per_round} steps={n:5d} | "
            f"greedyW={np.mean(greedy_wins)*100:4.0f}% bestOfG={np.mean(best_wins)*100:4.0f}% | "
            f"T={np.mean(turns_greedy):.1f}->{np.mean(turns_best):.1f} | "
            f"pg={tot_pg/nb:+.4f} kl={tot_kl/nb:.4f} ent={tot_ent/nb:.3f} ({time.perf_counter()-t0:.0f}s)",
            flush=True,
        )

        if rnd % args.eval_every == 0 or rnd == args.rounds:
            ev = _quick_eval(policy, device, n_eps=20)
            sc = (
                ev["newbie_win"] * 1.0
                + ev["farm_win"] * 0.5
                - ev["farm_turn"] * 0.03
                + ev["ds_3t"] * 0.8
                - ev["ds_turn"] * 0.08
            )
            tag = " *BEST*" if sc >= best_score else ""
            print(
                f"    >> [Eval R{rnd}] farm={ev['farm_win']*100:.1f}% (T={ev['farm_turn']:.2f}) | "
                f"newbie={ev['newbie_win']*100:.1f}% (T={ev['newbie_turn']:.2f}) | "
                f"ds3T={ev['ds_3t']*100:.1f}% (T={ev['ds_turn']:.2f}, OC={ev['ds_oc']*100:.0f}%) | sc={sc:.3f}{tag}",
                flush=True,
            )
            args.save_zip.parent.mkdir(parents=True, exist_ok=True)
            model.save(str(args.save_zip))
            export_model(str(args.save_zip), str(args.save_onnx))
            if sc >= best_score:
                best_score = sc
                best_zip = args.save_zip.with_name(args.save_zip.stem + "_best.zip")
                best_onnx = args.save_onnx.with_name(args.save_onnx.stem + "_best.onnx")
                shutil.copy2(args.save_zip, best_zip)
                shutil.copy2(args.save_onnx, best_onnx)
                if args.drive_dir and Path(args.drive_dir).exists():
                    shutil.copy2(best_zip, Path(args.drive_dir) / best_zip.name)
                    shutil.copy2(best_onnx, Path(args.drive_dir) / best_onnx.name)
                    print(f"    >> [Drive Backup] {Path(args.drive_dir) / best_onnx.name}", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="Laplace GRPO (Outcome-Based Group Relative RL)")
    parser.add_argument("--base-zip", type=Path, default=Path("models/fgo_sim_token_v1_best.zip"))
    parser.add_argument("--save-zip", type=Path, default=Path("models/experiments/laplace_token_grpo.zip"))
    parser.add_argument("--save-onnx", type=Path, default=Path("models/experiments/laplace_token_grpo.onnx"))
    parser.add_argument("--drive-dir", type=str, default="")
    parser.add_argument("--rounds", type=int, default=40)
    parser.add_argument("--battles-per-round", type=int, default=10)
    parser.add_argument("--group-size", type=int, default=8)
    parser.add_argument("--temperature", type=float, default=0.75)
    parser.add_argument("--k-epochs", type=int, default=2)
    parser.add_argument("--batch-size", type=int, default=256)
    parser.add_argument("--lr", type=float, default=3e-5)
    parser.add_argument("--kl-coef", type=float, default=0.04)
    parser.add_argument("--ent-coef", type=float, default=0.003)
    parser.add_argument("--clip-eps", type=float, default=0.2)
    parser.add_argument("--eval-every", type=int, default=5)
    parser.add_argument("--seed", type=int, default=2026)
    parser.add_argument("--device", type=str, default="auto")
    parser.add_argument("--double-support-prob", type=float, default=0.35)
    parser.add_argument("--cpu-threads", type=int, default=4)
    args = parser.parse_args()
    train_grpo(args)


if __name__ == "__main__":
    main()
