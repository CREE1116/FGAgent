"""Autonomous Episode-Sequence GRPO + BPTT trainer for ChaldeasNet v2 (Spatial Attention + Temporal GDN).

    python -m laplace.train_v2_gdn --name v2_gdn --init data/chaldeas_models/laplace_general_v1_best.pt --high-rarity-pool --groups 64 --group-size 8 --device cuda

Key upgrades over v1:
  - Stateful GDN rollout: maintains (B, 4, 32, 32) associative memory across turns for card counting,
    buff/debuff turn tracking under obs-dropout, and enemy AI pattern memory.
  - Episode-sequence BPTT GRPO updates: gradients flow cleanly through GDN state S_t across turns.
  - Seamless warm-start from any v1 checkpoint (zero-init residual GDN preserves exact v1 policy at step 0).
  - Stateful held-out Arena evaluation (win%, score, turns vs cached rule.py) + System 3T benchmark.
"""
from __future__ import annotations

import argparse
import gc
import json
import os
import signal
import time
from contextlib import nullcontext
from pathlib import Path
from typing import Any

import numpy as np
import torch
from torch.nn import functional as F

import chaldeas as ce

from . import accounts, rule
from .battles import MAX_TURNS, SPELL_ODDS, TARGETS, Battles, Pool, Sampler, chaldeas_score, hide_spells, progress
from .chaldeas_net import Encoder, apply_obs_dropout, masked, to_tensors
from .gdn_net import NetV2, load_v2, save_v2
from .stages import PLACES, WAVES
from .train_chaldeas import MODELS, _RULE_EVAL_CACHE, play as play_v1
from .train_grpo_chaldeas import CLIP_EPS, ENT_COEF, MAX_EP_STEPS, VF_COEF, MixedSystemSampler
from .train_infinite import _LOW_STAR_STAPLES


def _clear_cache(device: str) -> None:
    gc.collect()
    if device.startswith("cuda") and torch.cuda.is_available():
        torch.cuda.empty_cache()
    elif device == "mps" and torch.backends.mps.is_available():
        torch.mps.empty_cache()


def _save_state_v2(path: Path, net: NetV2, optimizer: torch.optim.Optimizer, meta: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    torch.save({
        "v2_gdn": True,
        "special": net.special,
        "sees_hand": net.sees_hand,
        "state": net.state_dict(),
        "optimizer": optimizer.state_dict(),
        "about": meta,
    }, tmp)
    tmp.replace(path)


@torch.no_grad()
def play_v2(net: NetV2, encoder: Encoder, battles: int, device: str, seed: int = 7, threads: int = 4) -> np.ndarray:
    """Stateful held-out evaluation for NetV2: resets GDN state whenever an episode finishes."""
    env = Battles(Sampler(Pool.load(), held_out=True), battles, seed=seed, threads=threads)
    out = np.full((battles, 4), np.nan)
    states = net.init_state(battles, device)
    use_bf16 = device.startswith("cuda") and torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    net.eval()
    while np.isnan(out[:, 0]).any():
        actions = np.zeros(battles, np.int64)
        open_ = np.flatnonzero(np.isnan(out[:, 0]))
        actions[:] = env.mask.argmax(1)
        for part in np.array_split(open_, max(len(open_) // 512, 1)):
            x = encoder(env.obs[part], env.codes[part], env.later[part], device)
            part_t = torch.as_tensor(part, device=device, dtype=torch.long)
            if use_bf16:
                with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                    logits, _, new_s = net.forward_step(x, states[part_t])
            else:
                logits, _, new_s = net.forward_step(x, states[part_t])
            states[part_t] = new_s
            actions[part] = masked(logits.float(), torch.as_tensor(env.mask[part] > 0, device=device)).argmax(1).cpu().numpy()
        for e in env.step(actions):
            if np.isnan(out[e.index, 0]):
                out[e.index] = e.won, e.score, e.start.stage.boss, e.turns
            states[e.index].zero_()
    return out


def compare_v2(net: NetV2, encoder: Encoder, battles: int, device: str, threads: int = 4, seed: int = 7) -> str:
    mine = play_v2(net, encoder, battles, device, seed=seed, threads=threads)
    key = (battles, seed)
    if key not in _RULE_EVAL_CACHE:
        _RULE_EVAL_CACHE[key] = play_v1(None, encoder, battles, device, seed=seed, threads=threads)
    base = _RULE_EVAL_CACHE[key]
    text = []
    for name, which in (("all", slice(None)), ("boss", mine[:, 2] > 0)):
        m, b = mine[which], base[which]
        d = m - b
        both = (m[:, 0] > 0.5) & (b[:, 0] > 0.5)
        t_str = f", turns {m[both, 3].mean():.2f}T (rule {b[both, 3].mean():.2f}T)" if both.any() else ""
        text.append(f"{name}: win {m[:, 0].mean():.3f} (rule {b[:, 0].mean():.3f}, +-{1.96 * d[:, 0].std() / len(d) ** 0.5:.3f}), "
                    f"score {d[:, 1].mean():+.3f} +-{1.96 * d[:, 1].std() / len(d) ** 0.5:.3f}{t_str}")
    return " | ".join(text)


@torch.no_grad()
def _eval_system_3t_v2(net: NetV2, encoder: Encoder, pool: Pool, device: str) -> tuple[float, str]:
    svts = accounts.servants()
    cno_to_id = {s["collectionNo"]: sid for sid, s in svts.items()}
    three_wave = [st for st in pool.stages if not st.held_out and len(st.hp) == 3 and st.own + st.friend >= 4]
    if not three_wave or 284 not in cno_to_id or 314 not in cno_to_id:
        return 0.0, "N/A"
    stage = three_wave[0]

    def unit(cno: int, ce_id: int | None = None, friend: bool = False) -> dict:
        sid = cno_to_id[cno]
        u = accounts.make_servant(sid, 90, 4, (10, 10, 10), 5 if ce_id else 1, fou=1000, appends=(0, 10, 0, 0, 0))
        if ce_id and ce_id in accounts._data()["ces"]:
            u["equip1"] = {"id": ce_id, "limitBreak": True, "lv": 100}
        return (u | {"supportType": "friend"}) if friend else u

    tests = []
    if 355 in cno_to_id:
        tests.append(("Arts", [unit(355, 9400480), unit(284), unit(284, friend=True), unit(316 if 316 in cno_to_id else 37), None, None]))
    if 309 in cno_to_id and 316 in cno_to_id:
        tests.append(("Buster", [unit(309, 9400340), unit(314), unit(314, friend=True), unit(316), None, None]))

    net.eval()
    parts, scores = [], []
    for label, team in tests:
        b = ce.Battle(stage.key, team[:stage.own + stage.friend] + [None] * max(0, 6 - (stage.own + stage.friend)), (20, 10), seed=42)
        obs = np.empty((1, ce.OBS), np.int32)
        mask = np.empty((1, ce.ACTIONS), np.uint8)
        res = np.zeros(1, np.int32)
        ptrs = np.array([b._p], np.uintp)
        init_a = np.array([-1], np.int32)
        ce._lib.ce_step(ptrs.ctypes.data, 1, init_a.ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
        hide_spells(obs, mask, np.array([False]))
        codes = np.zeros((1, 6, 5, 2), np.int32)
        state = net.init_state(1, device)
        last_turn = int(ce.view(obs)["total_turn"][0])
        targeted = False
        steps = 0
        while res[0] == 0 and steps < 120:
            steps += 1
            cm = mask.copy()
            if targeted:
                cm[0, TARGETS] = 0
            w = int(ce.view(obs)["wave"][0])
            later = pool.later(stage, w)[None]
            x = encoder(obs, codes, later, device)
            lg, _, state = net.forward_step(x, state)
            a_id = int(masked(lg, torch.as_tensor(cm > 0, device=device)).argmax(-1).item())
            if TARGETS.start <= a_id < TARGETS.stop:
                targeted = True
            act = np.array([a_id], np.int32)
            ce._lib.ce_step(ptrs.ctypes.data, 1, act.ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
            hide_spells(obs, mask, np.array([False]))
            cur_t = int(ce.view(obs)["total_turn"][0])
            if cur_t != last_turn:
                targeted = False
                last_turn = cur_t
        t = int(ce.view(obs)["total_turn"][0])
        won = int(res[0]) == 1
        sc = (1.0 if t <= 3 else max(0.3, 3.0 / t)) if won else 0.0
        scores.append(sc)
        parts.append(f"{label}:{'%dT' % t if won else 'L'}")
    return float(np.mean(scores)) if scores else 0.0, " ".join(parts)


def _rollout_episodes_v2(
    net: NetV2,
    encoder: Encoder,
    sampler: Sampler,
    n_groups: int,
    group_size: int,
    rng: np.random.Generator,
    device: str,
    threads: int,
) -> tuple[list[dict[str, np.ndarray]], dict[str, float]]:
    """Stateful GDN rollout returning per-episode trajectory dicts ready for sequence BPTT."""
    n = n_groups * group_size
    starts = []
    battles: list[ce.Battle] = []
    codes = np.zeros((n, accounts.PARTY, accounts.CARDS, 2), np.int32)
    later = np.zeros((n, WAVES, PLACES, ce.UNIT), np.int32)
    may_spell = np.zeros(n, bool)

    for g in range(n_groups):
        st = sampler(rng)
        sp = bool(rng.random() < SPELL_ODDS)
        base_seed = int(rng.integers(2**63))
        base_codes = np.zeros((accounts.PARTY, accounts.CARDS, 2), np.int32)
        for place, servant in enumerate(st.team):
            for card, code in enumerate((servant or {}).get("commandCodeIds", ())):
                if code:
                    base_codes[place, card] = sampler.pool.code_skills[code]
        base_b = ce.Battle(st.stage.key, st.team, st.mystic_code, seed=base_seed)
        for k in range(group_size):
            idx = g * group_size + k
            starts.append(st)
            may_spell[idx] = sp
            codes[idx] = base_codes
            battles.append(base_b if k == 0 else base_b.clone())

    pointers = np.array([b._p for b in battles], np.uintp)
    obs = np.empty((n, ce.OBS), np.int32)
    mask = np.empty((n, ce.ACTIONS), np.uint8)
    results = np.zeros(n, np.int32)
    init_act = np.full(n, -1, np.int32)
    ce._lib.ce_step(pointers.ctypes.data, n, init_act.ctypes.data, None, results.ctypes.data, obs.ctypes.data, mask.ctypes.data, threads)
    hide_spells(obs, mask, may_spell)

    wave_seen = np.zeros(n, np.int32)
    last_turn = ce.view(obs)["total_turn"].copy()
    targeted_this_turn = np.zeros(n, bool)

    def sync_waves(active_idx: np.ndarray) -> None:
        w = ce.view(obs[active_idx])["wave"]
        for local_i, global_i in enumerate(active_idx):
            wi = int(w[local_i])
            if wi != wave_seen[global_i]:
                later[global_i] = sampler.pool.later(starts[global_i].stage, wi)
                wave_seen[global_i] = wi

    sync_waves(np.arange(n))

    ep_obs: list[list[np.ndarray]] = [[] for _ in range(n)]
    ep_mask: list[list[np.ndarray]] = [[] for _ in range(n)]
    ep_codes: list[list[np.ndarray]] = [[] for _ in range(n)]
    ep_later: list[list[np.ndarray]] = [[] for _ in range(n)]
    ep_act: list[list[int]] = [[] for _ in range(n)]
    ep_logp: list[list[float]] = [[] for _ in range(n)]
    ep_val: list[list[float]] = [[] for _ in range(n)]

    final_win = np.zeros(n, np.float32)
    final_score = np.zeros(n, np.float32)
    going = np.arange(n)
    states = net.init_state(n, device)

    net.eval()
    use_bf16 = device.startswith("cuda") and torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    steps = 0
    with torch.no_grad():
        while len(going) and steps < MAX_EP_STEPS:
            steps += 1
            cur_obs = apply_obs_dropout(obs[going], rng)
            cur_mask = mask[going].copy()
            cur_mask[targeted_this_turn[going], TARGETS] = 0

            m_len = len(going)
            acts = np.zeros(m_len, np.int32)
            logps = np.zeros(m_len, np.float32)
            vals = np.zeros(m_len, np.float32)
            for chunk in np.array_split(np.arange(m_len), max(m_len // 512, 1)):
                g_chunk = going[chunk]
                g_t = torch.as_tensor(g_chunk, device=device, dtype=torch.long)
                x = encoder(cur_obs[chunk], codes[g_chunk], later[g_chunk], device)
                if use_bf16:
                    with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                        logits, val_out, new_s = net.forward_step(x, states[g_t])
                else:
                    logits, val_out, new_s = net.forward_step(x, states[g_t])
                states[g_t] = new_s
                m_t = torch.as_tensor(cur_mask[chunk] > 0, device=device)
                lp = masked(logits.float(), m_t).log_softmax(-1)
                ch = torch.multinomial(lp.exp(), 1).squeeze(-1)
                acts[chunk] = ch.cpu().numpy().astype(np.int32)
                logps[chunk] = lp.gather(1, ch[:, None]).squeeze(-1).cpu().numpy()
                vals[chunk] = val_out[:, 1].float().clamp(0.0, 1.0).cpu().numpy()

            for local_i, global_i in enumerate(going):
                ep_obs[global_i].append(cur_obs[local_i].copy())
                ep_mask[global_i].append(cur_mask[local_i].copy())
                ep_codes[global_i].append(codes[global_i].copy())
                ep_later[global_i].append(later[global_i].copy())
                ep_act[global_i].append(int(acts[local_i]))
                ep_logp[global_i].append(float(logps[local_i]))
                ep_val[global_i].append(float(vals[local_i]))

            pointed = (acts >= TARGETS.start) & (acts < TARGETS.stop)
            targeted_this_turn[going[pointed]] = True

            ptr = np.ascontiguousarray(pointers[going], np.uintp)
            sub_res = np.zeros(m_len, np.int32)
            sub_obs = np.empty((m_len, ce.OBS), np.int32)
            sub_mask = np.empty((m_len, ce.ACTIONS), np.uint8)
            acts_c = np.ascontiguousarray(acts, np.int32)
            ce._lib.ce_step(ptr.ctypes.data, m_len, acts_c.ctypes.data, None, sub_res.ctypes.data, sub_obs.ctypes.data, sub_mask.ctypes.data, threads)
            hide_spells(sub_obs, sub_mask, may_spell[going])
            obs[going], mask[going] = sub_obs, sub_mask

            v = ce.view(sub_obs)
            new_turn = v["total_turn"] != last_turn[going]
            targeted_this_turn[going[new_turn]] = False
            last_turn[going] = v["total_turn"]

            over = (sub_res > 0) | (v["total_turn"] > MAX_TURNS) | (steps >= MAX_EP_STEPS)
            for local_i in np.flatnonzero(over):
                gi = int(going[local_i])
                win = bool(sub_res[local_i] == 1)
                final_win[gi] = 1.0 if win else 0.0
                spells_used = max(0, 3 - int(v["spells"][local_i])) if may_spell[gi] else 0
                if win:
                    turns = min(int(v["total_turn"][local_i]), MAX_TURNS)
                    final_score[gi] = chaldeas_score(True, turns, len(starts[gi].stage.hp), 1.0, spells_used)
                else:
                    st_dict = battles[gi].state()
                    final_score[gi] = chaldeas_score(
                        False, min(st_dict["total"], MAX_TURNS), len(starts[gi].stage.hp), progress(st_dict, starts[gi].stage), spells_used
                    )

            going = going[~over]
            if len(going):
                sync_waves(going)

    scores_g = final_score.reshape(n_groups, group_size)
    g_mean = scores_g.mean(axis=1, keepdims=True)
    g_std = scores_g.std(axis=1, keepdims=True)
    informative_groups = (g_std[:, 0] > 1e-4)
    adv_g = np.where(g_std > 1e-4, (scores_g - g_mean) / (g_std + 0.02), 0.0).reshape(n)

    ep_lens = np.array([len(a) for a in ep_act], np.float32)
    mean_len = float(np.maximum(ep_lens[ep_lens > 0].mean(), 1.0)) if (ep_lens > 0).any() else 25.0

    episodes: list[dict[str, np.ndarray]] = []
    total_trans = 0
    for i in range(n):
        L = len(ep_act[i])
        if L == 0:
            continue
        len_scale = float(np.clip(np.sqrt(mean_len / L), 0.6, 1.8))
        base_adv = float(adv_g[i]) * len_scale
        v_seq = np.asarray(ep_val[i] + [float(final_score[i])], np.float32)
        td_delta = np.diff(v_seq)
        td_std = float(td_delta.std()) + 0.05
        step_adv = (0.65 * base_adv + 0.35 * np.clip(td_delta / td_std, -2.5, 2.5)).astype(np.float32)

        episodes.append({
            "obs": np.asarray(ep_obs[i], np.int32),
            "mask": np.asarray(ep_mask[i], np.uint8) > 0,
            "codes": np.asarray(ep_codes[i], np.int32),
            "later": np.asarray(ep_later[i], np.int32),
            "act": np.asarray(ep_act[i], np.int64),
            "logp": np.asarray(ep_logp[i], np.float32),
            "adv": step_adv,
            "win": np.full(L, float(final_win[i]), np.float32),
            "score": np.full(L, float(final_score[i]), np.float32),
        })
        total_trans += L

    stats = {
        "win_rate": float(final_win.mean()),
        "score": float(final_score.mean()),
        "info_groups": float(informative_groups.mean()),
        "transitions": total_trans,
    }
    return episodes, stats


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--name", default="v2_gdn")
    parser.add_argument("--init", type=Path, default=MODELS / "laplace_general_v1_best.pt")
    parser.add_argument("--groups", type=int, default=64)
    parser.add_argument("--group-size", type=int, default=8)
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--ep-batch", type=int, default=16, help="Episodes per BPTT minibatch")
    parser.add_argument("--lr", type=float, default=6e-5)
    parser.add_argument("--init-sys-prob", type=float, default=0.20)
    parser.add_argument("--min-sys-prob", type=float, default=0.15)
    parser.add_argument("--max-sys-prob", type=float, default=0.30)
    parser.add_argument("--high-rarity-pool", action="store_true")
    parser.add_argument("--max-iters", type=int, default=0)
    parser.add_argument("--eval-every", type=int, default=10)
    parser.add_argument("--eval-battles", type=int, default=512)
    parser.add_argument("--threads", type=int, default=max((os.cpu_count() or 4) - 2, 1))
    parser.add_argument("--seed", type=int, default=2027)
    parser.add_argument("--device", default="cuda" if torch.cuda.is_available() else ("mps" if torch.backends.mps.is_available() else "cpu"))
    args = parser.parse_args()

    device = args.device
    use_bf16 = device.startswith("cuda") and torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    amp_ctx = (lambda: torch.amp.autocast("cuda", dtype=torch.bfloat16)) if use_bf16 else nullcontext

    encoder = Encoder()
    pool = Pool.load()
    base_sampler = Sampler(pool, held_out=False)
    if args.high_rarity_pool:
        svts = accounts.servants()
        base_sampler.servants = [
            sid for sid in base_sampler.servants
            if svts[sid].get("rarity", 0) >= 4 or svts[sid].get("collectionNo", 0) in _LOW_STAR_STAPLES
        ]

    latest_path = MODELS / f"{args.name}_latest.pt"
    best_path = MODELS / f"{args.name}_best.pt"
    log_path = MODELS / f"{args.name}.log"
    metrics_path = MODELS / f"{args.name}.metrics.jsonl"

    if latest_path.exists():
        ckpt = torch.load(latest_path, map_location="cpu", weights_only=True)
        net = NetV2(encoder, special=ckpt.get("special", True), sees_hand=True).to(device)
        net.load_state_dict(ckpt["state"])
        meta = dict(ckpt.get("about") or {})
        start_iter = int(meta.get("iter", 0))
        total_eps = int(meta.get("total_eps", 0))
        best_comp = float(meta.get("best_comp", -1.0))
        best_all_win = float(meta.get("best_all_win", 0.0))
        cur_lr = float(meta.get("lr", args.lr))
        sys_prob = float(meta.get("sys_prob", args.init_sys_prob))
        bad_evals = int(meta.get("bad_evals", 0))
        rollbacks = int(meta.get("rollbacks", 0))
        optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
        if "optimizer" in ckpt:
            try:
                optimizer.load_state_dict(ckpt["optimizer"])
            except Exception:
                pass
        resumed = f"RESUMED {latest_path.name} @ iter {start_iter}"
    elif args.init.exists():
        net = load_v2(args.init, encoder, device)
        net.sees_hand = True
        start_iter = total_eps = bad_evals = rollbacks = 0
        best_comp, best_all_win, cur_lr, sys_prob = -1.0, 0.0, args.lr, args.init_sys_prob
        # Give newly-initialized GDN layers 3x LR so memory wakes up faster while backbone stays calm
        gdn_params = list(net.gdn.parameters())
        gdn_ids = {id(p) for p in gdn_params}
        base_params = [p for p in net.parameters() if id(p) not in gdn_ids]
        optimizer = torch.optim.AdamW([
            {"params": base_params, "lr": cur_lr},
            {"params": gdn_params, "lr": cur_lr * 3.0},
        ], weight_decay=0.01)
        resumed = f"WARM-START v2_gdn from {args.init.name}"
    else:
        net = NetV2(encoder, special=True, sees_hand=True).to(device)
        start_iter = total_eps = bad_evals = rollbacks = 0
        best_comp, best_all_win, cur_lr, sys_prob = -1.0, 0.0, args.lr, args.init_sys_prob
        optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
        resumed = "FRESH v2_gdn scratch"

    rng = np.random.default_rng(args.seed + start_iter)
    torch.manual_seed(args.seed + start_iter)

    stop_requested = False

    def _on_signal(signum, _frame):
        nonlocal stop_requested
        stop_requested = True

    signal.signal(signal.SIGINT, _on_signal)
    signal.signal(signal.SIGTERM, _on_signal)

    def log(msg: str) -> None:
        print(msg, flush=True)
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with log_path.open("a", encoding="utf-8") as lf:
            lf.write(msg + "\n")

    log(f"\n{'=' * 100}")
    log(f"  [CHALDEAS v2 GDN-BPTT GRPO] {resumed} | device={device} (bf16={use_bf16}) | {args.groups}x{args.group_size} | ep_batch={args.ep_batch}")
    log(f"  best={best_path.name} | latest={latest_path.name} | high_rarity={args.high_rarity_pool}")
    log(f"{'=' * 100}")
    log(f"{'Time':>6s} | {'Iter':>5s} | {'SysP':>4s} | {'LR':>7s} | {'WinR':>6s} | {'InfoG':>5s} | {'Ent':>4s} | {'KL':>6s} | {'Comp':>5s} | {'Eval / Safety'}")
    log("-" * 118)

    begin = time.time()
    it = start_iter

    while not stop_requested and (args.max_iters == 0 or it < start_iter + args.max_iters):
        it += 1
        sampler = MixedSystemSampler(base_sampler, system_prob=sys_prob)
        episodes, st = _rollout_episodes_v2(net, encoder, sampler, args.groups, args.group_size, rng, device, args.threads)
        total_eps += args.groups * args.group_size

        # Pre-encode ALL episodes in ONE single vectorized call on CPU
        lens_all = [len(ep["act"]) for ep in episodes]
        offsets = np.zeros(len(episodes) + 1, np.int64)
        np.cumsum(lens_all, out=offsets[1:])
        flat_obs = np.concatenate([ep["obs"] for ep in episodes], axis=0)
        flat_codes = np.concatenate([ep["codes"] for ep in episodes], axis=0)
        flat_later = np.concatenate([ep["later"] for ep in episodes], axis=0)
        enc_flat = encoder.arrays(flat_obs, flat_codes, flat_later)
        flat_mask = np.concatenate([ep["mask"] for ep in episodes], axis=0)
        flat_act = np.concatenate([ep["act"] for ep in episodes], axis=0)
        flat_logp = np.concatenate([ep["logp"] for ep in episodes], axis=0)
        flat_adv = np.concatenate([ep["adv"] for ep in episodes], axis=0)
        flat_win = np.concatenate([ep["win"] for ep in episodes], axis=0)
        flat_score = np.concatenate([ep["score"] for ep in episodes], axis=0)

        net.train()
        if len(optimizer.param_groups) == 2:
            optimizer.param_groups[0]["lr"] = cur_lr
            optimizer.param_groups[1]["lr"] = cur_lr * 3.0
        else:
            optimizer.param_groups[0]["lr"] = cur_lr

        lp_sum = lv_sum = ent_sum = kl_sum = 0.0
        n_upd = 0
        nan_hit = False
        n_ep = len(episodes)

        for _ in range(args.epochs):
            order = rng.permutation(n_ep)
            for start in range(0, n_ep, args.ep_batch):
                batch_ids = order[start:start + args.ep_batch]
                if len(batch_ids) < 2:
                    continue
                B = len(batch_ids)
                b_lens = [lens_all[i] for i in batch_ids]
                t_max = max(b_lens)
                # Gather packed flat indices for this episode minibatch (ONE upload to GPU)
                slices = [np.arange(offsets[i], offsets[i + 1], dtype=np.int64) for i in batch_ids]
                sel = np.concatenate(slices, axis=0)
                M = len(sel)
                local_offs = np.zeros(B + 1, np.int64)
                np.cumsum(b_lens, out=local_offs[1:])

                x_b = to_tensors({k: v[sel] for k, v in enc_flat.items()}, device)
                m_b = torch.as_tensor(flat_mask[sel], device=device)
                act_b = torch.as_tensor(flat_act[sel], device=device, dtype=torch.long)
                old_lp_b = torch.as_tensor(flat_logp[sel], device=device, dtype=torch.float32)
                adv_b = torch.as_tensor(flat_adv[sel], device=device, dtype=torch.float32)
                win_b = torch.as_tensor(flat_win[sel], device=device, dtype=torch.float32)
                sc_b = torch.as_tensor(flat_score[sel], device=device, dtype=torch.float32)

                with amp_ctx():
                    # 1. Parallel spatial transformer across ALL M valid transitions in one GPU call!
                    z_pol_base = net.spatial_body(x_b, sees_hand=True)
                    z_val_base = net.spatial_body(x_b, sees_hand=False)

                    # 2. Fast sequential GDN recurrence ONLY over the tiny (B, 4, 32, 32) state
                    S_pol = net.init_state(B, device)
                    S_val = net.init_state(B, device)
                    mem_pol_chunks = []
                    mem_val_chunks = []
                    idx_chunks = []
                    for t in range(t_max):
                        active_ep = [bi for bi in range(B) if t < b_lens[bi]]
                        if not active_ep:
                            break
                        ep_t = torch.as_tensor(active_ep, device=device, dtype=torch.long)
                        fl_t = torch.as_tensor([int(local_offs[bi]) + t for bi in active_ep], device=device, dtype=torch.long)
                        mp, new_sp = net.gdn(z_pol_base[fl_t], S_pol[ep_t], use_hand=True)
                        mv, new_sv = net.gdn(z_val_base[fl_t], S_val[ep_t], use_hand=False)
                        S_pol = S_pol.index_copy(0, ep_t, new_sp)
                        S_val = S_val.index_copy(0, ep_t, new_sv)
                        mem_pol_chunks.append(mp)
                        mem_val_chunks.append(mv)
                        idx_chunks.append(fl_t)

                    # Scatter temporal memory readouts back to original packed order (differentiable)
                    order_idx = torch.cat(idx_chunks, dim=0)
                    inv_order = torch.empty_like(order_idx)
                    inv_order[order_idx] = torch.arange(M, device=device)
                    mem_pol = torch.cat(mem_pol_chunks, dim=0)[inv_order]
                    mem_val = torch.cat(mem_val_chunks, dim=0)[inv_order]

                    # 3. Parallel action & value heads across ALL M transitions in one GPU call!
                    z_pol = net.inject_memory(z_pol_base, mem_pol, use_hand=True)
                    z_val = net.inject_memory(z_val_base, mem_val, use_hand=False)
                    logits = net.actions(z_pol, x_b)
                    val_out = net.value(z_val[:, 0])

                    log_probs = masked(logits.float(), m_b).log_softmax(-1)
                    new_lp = log_probs.gather(1, act_b[:, None]).squeeze(-1)
                    ent = -(log_probs.exp() * log_probs.clamp(min=-30.0)).sum(-1)
                    ratio = (new_lp - old_lp_b).exp()
                    s1 = ratio * adv_b
                    s2 = ratio.clamp(1.0 - CLIP_EPS, 1.0 + CLIP_EPS) * adv_b
                    p_loss = (-torch.min(s1, s2) - ENT_COEF * ent).mean()
                    v_loss = (
                        F.binary_cross_entropy_with_logits(val_out[:, 0].float(), win_b)
                        + 4.0 * F.mse_loss(val_out[:, 1].float(), sc_b)
                    )
                    total_loss = p_loss + VF_COEF * v_loss

                if not torch.isfinite(total_loss):
                    nan_hit = True
                    break
                optimizer.zero_grad()
                total_loss.backward()
                torch.nn.utils.clip_grad_norm_(net.parameters(), 0.5)
                optimizer.step()

                lp_sum += p_loss.item()
                lv_sum += v_loss.item()
                ent_sum += ent.detach().mean().item()
                kl_sum += (old_lp_b - new_lp).detach().mean().item()
                n_upd += 1
            if nan_hit:
                break

        del episodes, enc_flat, flat_obs, flat_codes, flat_later
        _clear_cache(device)

        lp = lp_sum / max(n_upd, 1)
        lv = lv_sum / max(n_upd, 1)
        ent_m = ent_sum / max(n_upd, 1)
        kl_m = kl_sum / max(n_upd, 1)

        note = ""
        comp = best_comp
        arena_txt = ""
        if nan_hit or ent_m < 0.35:
            if best_path.exists():
                net.load_state_dict(torch.load(best_path, map_location=device, weights_only=True)["state"])
                cur_lr = max(cur_lr * 0.75, 3e-5)
                rollbacks += 1
                bad_evals = 0
                note += f" [AUTO-ROLLBACK #{rollbacks}: {'NaN' if nan_hit else f'Ent={ent_m:.2f}'} -> lr={cur_lr:.1e}]"
        elif it == start_iter + 1 or it % args.eval_every == 0 or stop_requested:
            arena_txt = compare_v2(net, encoder, args.eval_battles, device, threads=args.threads)
            sys_sc, sys_txt = _eval_system_3t_v2(net, encoder, pool, device)
            try:
                all_win = float(arena_txt.split("all: win ")[1].split()[0])
                boss_win = float(arena_txt.split("boss: win ")[1].split()[0])
            except Exception:
                all_win, boss_win = st["win_rate"], 0.0
            comp = all_win + 0.5 * boss_win + 0.15 * sys_sc
            note += f" {arena_txt} | Sys({sys_txt})"

            if comp > best_comp:
                best_comp = comp
                best_all_win = max(best_all_win, all_win)
                bad_evals = 0
                save_v2(best_path, net, iter=it, total_eps=total_eps, comp=comp, all_win=all_win, boss_win=boss_win, sys=sys_txt)
                note += " *BEST*"
            elif comp < best_comp - 0.055:
                bad_evals += 1
                if bad_evals >= 3 and best_path.exists():
                    net.load_state_dict(torch.load(best_path, map_location=device, weights_only=True)["state"])
                    cur_lr = max(cur_lr * 0.80, 3e-5)
                    rollbacks += 1
                    bad_evals = 0
                    note += f" [AUTO-ROLLBACK #{rollbacks}: drop -> lr={cur_lr:.1e}]"
            else:
                bad_evals = 0
                cur_lr = min(cur_lr * 1.02, args.lr)

            if sys_sc < 0.85 and all_win >= best_all_win - 0.015:
                sys_prob = min(args.max_sys_prob, round(sys_prob + 0.05, 2))
            elif all_win < best_all_win - 0.015:
                sys_prob = max(args.min_sys_prob, round(sys_prob - 0.05, 2))

            _save_state_v2(latest_path, net, optimizer, {
                "iter": it, "total_eps": total_eps, "best_comp": best_comp, "best_all_win": best_all_win,
                "lr": cur_lr, "sys_prob": sys_prob, "bad_evals": bad_evals, "rollbacks": rollbacks,
            })

        elapsed = (time.time() - begin) / 60.0
        log(f"{elapsed:5.1f}m | {it:5d} | {sys_prob:4.2f} | {cur_lr:7.1e} | {st['win_rate']*100:5.1f}% | "
            f"{st['info_groups']*100:4.0f}% | {ent_m:4.2f} | {kl_m:+.3f} | {comp:5.3f} |{note}")
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps({
                "ts": time.time(), "elapsed_min": round(elapsed, 2), "step": it,
                "target_steps": (start_iter + args.max_iters) if args.max_iters else None,
                "shards": total_eps, "loss_p": float(lp), "loss_v": float(lv),
                "brier": max(0.0, min(1.0, float(lv / 4.0))), "score_corr": float(st["win_rate"]),
                "gain": float(comp - 0.6) if comp > 0 else 0.0, "gain_possible": 0.4,
                **({"arena": f"Comp={comp:.3f} | {arena_txt}"} if arena_txt else {}),
            }) + "\n")

    _save_state_v2(latest_path, net, optimizer, {
        "iter": it, "total_eps": total_eps, "best_comp": best_comp, "best_all_win": best_all_win,
        "lr": cur_lr, "sys_prob": sys_prob, "bad_evals": bad_evals, "rollbacks": rollbacks,
    })
    log(f"Saved graceful checkpoint {latest_path.name} @ iter {it} (rollbacks={rollbacks}, best_comp={best_comp:.3f})")


if __name__ == "__main__":
    main()
