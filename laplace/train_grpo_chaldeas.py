"""Stage 2 General GRPO (Group-Relative Policy Optimization) on Rust Chaldeas.

Every iteration samples B=32 brand-new random (account, quest, party) battles across the full KR
pool and plays G=4 independent rollouts of each battle (128 parallel battles total) to completion.
Advantages are computed strictly WITHIN each 4-copy group:
  - Unwinnable / identical-outcome battles get advantage 0 (zero difficulty-variance noise)
  - Contested or speed-differentiated battles reward ONLY the moves that actually won or cleared faster
  - Enforces max 1 target switch per turn (eliminates target ping-pong)
  - Calls torch.mps.empty_cache() every iteration to prevent long-run MPS slowdown

    python -m laplace.train_grpo_chaldeas --init data/chaldeas_models/special_ppo.pt --iters 80
"""
from __future__ import annotations

import argparse
import gc
import json
import os
import time
from pathlib import Path

import numpy as np
import torch
from torch.nn import functional as F

import chaldeas as ce

from . import accounts
from .battles import (
    MAX_TURNS,
    SPELL_ODDS,
    TARGETS,
    Sampler,
    Start,
    chaldeas_score,
    hide_spells,
    progress,
)
from .chaldeas_net import Encoder, Net, apply_obs_dropout, load, masked, save, to_tensors
from .stages import PLACES, WAVES, Pool
from .train_chaldeas import MODELS, compare
from .train_ppo_chaldeas import _sample_replay

CLIP_EPS = 0.2
ENT_COEF = 0.0005
VF_COEF = 0.5
MAX_EP_STEPS = MAX_TURNS * 8

# Verified FGO meta supports, relay units, and CEs (collectionNo -> svtId resolved dynamically from KR pool)
_SYSTEM_SUPPORTS = {
    "arts": (284, 353, 352, 62, 37, 241, 316),  # Castoria, Lady Avalon, Xu Fu, Tamamo, Waver, Reines, Oberon
    "buster": (314, 316, 150, 37, 241),         # Koyan Light, Oberon, Merlin, Waver, Reines
    "quick": (357, 215, 316, 37, 241),          # Summer Skadi, Skadi, Oberon, Waver, Reines
    "endurance": (284, 150, 353),               # Castoria, Merlin, Lady Avalon
    "special": (220, 307),                      # Summer BB, Miss Crane
}
_SYSTEM_CES = (9400340, 9400480, 9401640, 9402750, 9400280)  # Scope, Black Grail, Sumo, Aerial Drive, Imaginary Element
_RELAY_CNOS = (16, 258, 315)  # Arash, Chen Gong, Habetrot


class MixedSystemSampler:
    """Wraps `Sampler` to mix `system_prob` of meta supporter+dealer parties (3T AoE loops, self-sacrifice relays,
    hard-boss ST burst teams, and Castoria/Merlin/SummerBB endurance & crit teams) with general random accounts."""

    def __init__(self, base: Sampler, system_prob: float = 0.0) -> None:
        self.base = base
        self.pool = base.pool
        self.system_prob = float(np.clip(system_prob, 0.0, 1.0))
        svts = accounts.servants()
        cno_to_id = {s["collectionNo"]: sid for sid, s in svts.items() if sid in base.servants}
        self.sup_ids = {k: [cno_to_id[c] for c in cs if c in cno_to_id] for k, cs in _SYSTEM_SUPPORTS.items()}
        self.relay_ids = [cno_to_id[c] for c in _RELAY_CNOS if c in cno_to_id]
        # 4★~5★ AoE & ST damage dealers by NP card color from baseTds
        base_tds = {t["id"]: t for t in accounts._rows("baseTds")}
        self.dealers: dict[str, list[int]] = {"arts": [], "buster": [], "quick": []}
        self.st_dealers: dict[str, list[int]] = {"arts": [], "buster": [], "quick": []}
        color_key = {"1": "arts", "2": "buster", "3": "quick", "arts": "arts", "buster": "buster", "quick": "quick"}
        for sid in base.servants:
            s = svts[sid]
            if s.get("rarity", 0) < 4:
                continue
            nps = s.get("noblePhantasms") or []
            if not nps:
                continue
            td = base_tds.get(nps[-1]["id"])
            if not td:
                continue
            flags = td.get("effectFlags") or ()
            card = str(td.get("card", "")).lower()
            if card not in color_key:
                continue
            if "attackEnemyAll" in flags:
                self.dealers[color_key[card]].append(sid)
            elif "attackEnemyOne" in flags:
                self.st_dealers[color_key[card]].append(sid)
        self.three_wave_stages = [st for st in base.pool.stages if not st.held_out and len(st.hp) == 3 and st.own + st.friend >= 4]
        self.boss_stages = [st for st in base.pool.stages if not st.held_out and st.boss and st.own + st.friend >= 4]
        self.valid_ces = [cid for cid in _SYSTEM_CES if cid in accounts._data()["ces"]]

    def _make_system_unit(self, sid: int, rng: np.random.Generator, *, is_dealer: bool, friend: bool = False) -> dict:
        svt = accounts.servants()[sid]
        lv = min(90, int(svt.get("lvMax", 90)))
        np_lv = int(rng.integers(1, 6)) if is_dealer else 1
        u = accounts.make_servant(sid, lv, 4, (10, 10, 10), np_lv, fou=1000, appends=(0, 10, 0, 0, 0))
        if is_dealer and self.valid_ces:
            cid = int(self.valid_ces[int(rng.integers(len(self.valid_ces)))])
            u["equip1"] = {"id": cid, "limitBreak": True, "lv": 100}
        if friend:
            u = u | {"supportType": "friend"}
        return u

    def __call__(self, rng: np.random.Generator) -> Start:
        if self.system_prob <= 0.0 or rng.random() >= self.system_prob or not self.three_wave_stages:
            return self.base(rng)
        archetype = ("arts", "buster", "quick", "relay", "boss_st", "endurance_crit")[int(rng.integers(6))]
        if archetype in ("boss_st", "endurance_crit") and self.boss_stages:
            stage = self.boss_stages[int(rng.integers(len(self.boss_stages)))]
            col = ("arts", "buster", "quick")[int(rng.integers(3))]
            d_pool = self.st_dealers[col] or self.dealers[col] or self.dealers["arts"]
            d_id = d_pool[int(rng.integers(len(d_pool)))]
            if archetype == "boss_st":
                s_pool = self.sup_ids[col] or self.sup_ids["arts"]
                primary_sup = s_pool[0]
                back_sup = s_pool[int(rng.integers(1, len(s_pool)))] if len(s_pool) > 1 else primary_sup
                front = [
                    self._make_system_unit(d_id, rng, is_dealer=True),
                    self._make_system_unit(primary_sup, rng, is_dealer=False),
                    self._make_system_unit(primary_sup, rng, is_dealer=False, friend=bool(stage.friend)),
                ]
                perm = rng.permutation(3)
                front = [front[int(i)] for i in perm]
                team = [*front, self._make_system_unit(back_sup, rng, is_dealer=False), None, None]
            else:
                # 50% Castoria + Merlin/LadyAvalon endurance, 50% SummerBB/MissCrane + Dealer + Koyan/Merlin crit/special
                end_pool = self.sup_ids.get("endurance") or self.sup_ids["arts"]
                spc_pool = self.sup_ids.get("special") or end_pool
                if rng.random() < 0.5 and len(end_pool) >= 2:
                    s1 = end_pool[0]  # Castoria
                    s2 = end_pool[1 + int(rng.integers(len(end_pool) - 1))]  # Merlin or Lady Avalon
                    back = end_pool[0] if len(end_pool) < 3 else end_pool[2]
                else:
                    s1 = spc_pool[int(rng.integers(len(spc_pool)))]  # Summer BB or Miss Crane
                    s2 = (self.sup_ids["buster"] or end_pool)[0]     # Koyan Light
                    back = (self.sup_ids["buster"] or end_pool)[min(1, len(self.sup_ids["buster"]) - 1)]  # Oberon
                front = [
                    self._make_system_unit(d_id, rng, is_dealer=True),
                    self._make_system_unit(s1, rng, is_dealer=False),
                    self._make_system_unit(s2, rng, is_dealer=False, friend=bool(stage.friend)),
                ]
                perm = rng.permutation(3)
                front = [front[int(i)] for i in perm]
                team = [*front, self._make_system_unit(back, rng, is_dealer=False), None, None]
        else:
            stage = self.three_wave_stages[int(rng.integers(len(self.three_wave_stages)))]
            if archetype == "relay" and self.relay_ids:
                r_id = self.relay_ids[int(rng.integers(len(self.relay_ids)))]
                col = ("arts", "buster", "quick")[int(rng.integers(3))]
                d_pool = self.dealers[col] or self.dealers["arts"]
                s_pool = self.sup_ids[col] or self.sup_ids["arts"]
                d_id = d_pool[int(rng.integers(len(d_pool)))]
                s1 = s_pool[0]
                s2 = s_pool[min(1, len(s_pool) - 1)]
                team = [
                    self._make_system_unit(r_id, rng, is_dealer=True),
                    self._make_system_unit(d_id, rng, is_dealer=True),
                    self._make_system_unit(s1, rng, is_dealer=False, friend=bool(stage.friend)),
                    self._make_system_unit(s2, rng, is_dealer=False),
                    None, None,
                ]
            else:
                col = archetype if archetype in self.dealers and self.dealers[archetype] and self.sup_ids[archetype] else "arts"
                d_id = self.dealers[col][int(rng.integers(len(self.dealers[col])))]
                s_pool = self.sup_ids[col]
                primary_sup = s_pool[0]  # Castoria / KoyanLight / Summer Skadi
                back_sup = s_pool[int(rng.integers(1, len(s_pool)))] if len(s_pool) > 1 else primary_sup
                front = [
                    self._make_system_unit(d_id, rng, is_dealer=True),
                    self._make_system_unit(primary_sup, rng, is_dealer=False),
                    self._make_system_unit(primary_sup, rng, is_dealer=False, friend=bool(stage.friend)),
                ]
                perm = rng.permutation(3)
                front = [front[int(i)] for i in perm]
                team = [*front, self._make_system_unit(back_sup, rng, is_dealer=False), None, None]
        # Combat Uniform (id 20) for Order Change, or Chaldea Standard (1) 20% of the time
        mc = (20, 10) if rng.random() < 0.8 else (1, 10)
        return Start(stage, team[:stage.own + stage.friend] + [None] * max(0, 6 - (stage.own + stage.friend)), mc, 150, f"sys_{archetype}")


def _rollout_groups(
    net: Net,
    encoder: Encoder,
    sampler: Sampler,
    n_groups: int,
    group_size: int,
    rng: np.random.Generator,
    device: str,
    threads: int,
) -> tuple[dict[str, np.ndarray], dict[str, float]]:
    """Sample `n_groups` brand-new battles, clone each `group_size` times, and play all to completion."""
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
            b = base_b if k == 0 else base_b.clone()
            battles.append(b)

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

    # Per-episode trajectory buffers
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

    net.eval()
    use_bf16 = device.startswith("cuda") and torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    steps = 0
    with torch.no_grad():
        while len(going) and steps < MAX_EP_STEPS:
            steps += 1
            cur_obs = apply_obs_dropout(obs[going], rng)
            cur_mask = mask[going].copy()
            # Enforce max 1 target switch per turn
            cur_mask[targeted_this_turn[going], TARGETS] = 0

            # Sample actions from Laplace (bf16 + 512-batch for fast GPU rollout)
            m_len = len(going)
            acts = np.zeros(m_len, np.int32)
            logps = np.zeros(m_len, np.float32)
            vals = np.zeros(m_len, np.float32)
            for chunk in np.array_split(np.arange(m_len), max(m_len // 512, 1)):
                g_chunk = going[chunk]
                x = encoder(cur_obs[chunk], codes[g_chunk], later[g_chunk], device)
                if use_bf16:
                    with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                        logits, val_out = net(x)
                else:
                    logits, val_out = net(x)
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

            ptr = pointers[going]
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

    # Compute Group-Relative Advantages within each group of `group_size`
    scores_g = final_score.reshape(n_groups, group_size)
    g_mean = scores_g.mean(axis=1, keepdims=True)
    g_std = scores_g.std(axis=1, keepdims=True)
    informative_groups = (g_std[:, 0] > 1e-4)
    adv_g = np.where(g_std > 1e-4, (scores_g - g_mean) / (g_std + 0.02), 0.0).reshape(n)

    # Length-balanced + step-level value-delta credit assignment (Hybrid GRPO + TD)
    ep_lens = np.array([len(a) for a in ep_act], np.float32)
    mean_len = float(np.maximum(ep_lens[ep_lens > 0].mean(), 1.0)) if (ep_lens > 0).any() else 25.0

    all_obs, all_mask, all_codes, all_later = [], [], [], []
    all_act, all_logp, all_adv, all_win, all_score = [], [], [], [], []
    for i in range(n):
        L = len(ep_act[i])
        if L == 0:
            continue
        # Normalize episode weight so fast 3T wins aren't drowned out by 15T losses
        len_scale = float(np.clip(np.sqrt(mean_len / L), 0.6, 1.8))
        base_adv = float(adv_g[i]) * len_scale
        # Step-level TD delta from value head: V(s_{t+1}) - V(s_t), with V(terminal) = final_score
        v_seq = np.asarray(ep_val[i] + [float(final_score[i])], np.float32)
        td_delta = np.diff(v_seq)
        td_std = float(td_delta.std()) + 0.05
        step_adv = 0.65 * base_adv + 0.35 * np.clip(td_delta / td_std, -2.5, 2.5)

        all_obs.extend(ep_obs[i])
        all_mask.extend(ep_mask[i])
        all_codes.extend(ep_codes[i])
        all_later.extend(ep_later[i])
        all_act.extend(ep_act[i])
        all_logp.extend(ep_logp[i])
        all_adv.extend(step_adv.tolist())
        all_win.extend([float(final_win[i])] * L)
        all_score.extend([float(final_score[i])] * L)

    batch = {
        "obs": np.asarray(all_obs, np.int32),
        "mask": np.asarray(all_mask, np.uint8) > 0,
        "codes": np.asarray(all_codes, np.int32),
        "later": np.asarray(all_later, np.int32),
        "act": np.asarray(all_act, np.int64),
        "logp": np.asarray(all_logp, np.float32),
        "adv": np.asarray(all_adv, np.float32),
        "win": np.asarray(all_win, np.float32),
        "score": np.asarray(all_score, np.float32),
    }
    stats = {
        "win_rate": float(final_win.mean()),
        "score": float(final_score.mean()),
        "info_groups": float(informative_groups.mean()),
        "transitions": len(all_act),
    }
    return batch, stats


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--init", type=Path, default=MODELS / "special_ppo.pt")
    parser.add_argument("--name", default="special_grpo")
    parser.add_argument("--groups", type=int, default=32)
    parser.add_argument("--group-size", type=int, default=4)
    parser.add_argument("--system-prob", type=float, default=0.0, help="share of 3T looping/relay system parties mixed with general accounts")
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--batch-size", type=int, default=512)
    parser.add_argument("--iters", type=int, default=60)
    parser.add_argument("--lr", type=float, default=2e-4)
    parser.add_argument("--eval-every", type=int, default=5)
    parser.add_argument("--eval-battles", type=int, default=256)
    parser.add_argument("--threads", type=int, default=max((os.cpu_count() or 2) - 4, 1))
    parser.add_argument("--seed", type=int, default=100)
    parser.add_argument("--device", default="mps" if torch.backends.mps.is_available() else "cpu")
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    rng = np.random.default_rng(args.seed)
    encoder, device = Encoder(), args.device
    net = load(args.init, encoder, device)
    net.sees_hand = True

    optimizer = torch.optim.AdamW(net.parameters(), lr=args.lr, weight_decay=0.01)
    sampler = MixedSystemSampler(Sampler(Pool.load(), held_out=False), system_prob=args.system_prob)

    out_path = MODELS / f"{args.name}.pt"
    log_path = MODELS / f"{args.name}.log"
    metrics_path = MODELS / f"{args.name}.metrics.jsonl"
    if metrics_path.exists():
        metrics_path.unlink()

    def log(msg: str) -> None:
        print(msg, flush=True)
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with log_path.open("a", encoding="utf-8") as lf:
            lf.write(msg + "\n")

    log(f"\n{'=' * 92}")
    log(f"  [GENERAL GRPO] init={args.init.name} | {args.groups} groups x {args.group_size} copies | device={device} | iters={args.iters}")
    log(f"  model={out_path.name} | log={log_path}")
    log(f"{'=' * 92}")
    log(f"{'Time':>6s} | {'Iter':>4s} | {'WinRate':>7s} | {'Score':>6s} | {'InfoGrp':>7s} | {'Loss(P/V)':>13s} | {'Ent':>5s} | {'KL':>6s} | {'Arena vs Rule'}")
    log("-" * 110)

    begin = time.time()
    best_win = -1.0
    total_eps = 0

    for it in range(1, args.iters + 1):
        batch, st = _rollout_groups(net, encoder, sampler, args.groups, args.group_size, rng, device, args.threads)
        total_eps += args.groups * args.group_size
        M = len(batch["act"])
        enc_all = encoder.arrays(batch["obs"], batch["codes"], batch["later"])

        net.train()
        prog = (it - 1) / max(args.iters, 1)
        lr_now = args.lr * (0.1 + 0.9 * 0.5 * (1.0 + np.cos(np.pi * prog)))
        for g in optimizer.param_groups:
            g["lr"] = lr_now

        lp_sum = lv_sum = ent_sum = kl_sum = 0.0
        n_upd = 0
        for _ in range(args.epochs):
            order = rng.permutation(M)
            for start in range(0, M - args.batch_size + 1, args.batch_size):
                idx = order[start:start + args.batch_size]
                x = to_tensors({k: v[idx] for k, v in enc_all.items()}, device)
                m_t = torch.as_tensor(batch["mask"][idx], device=device)
                a_t = torch.as_tensor(batch["act"][idx], device=device)
                old_lp = torch.as_tensor(batch["logp"][idx], device=device)
                adv_t = torch.as_tensor(batch["adv"][idx], device=device)
                win_t = torch.as_tensor(batch["win"][idx], device=device)
                sc_t = torch.as_tensor(batch["score"][idx], device=device)

                logits, _ = net(x)
                val_out = net.judge(x, no_hand=True)
                log_probs = masked(logits, m_t).log_softmax(-1)
                new_lp = log_probs.gather(1, a_t[:, None]).squeeze(-1)
                ent = -(log_probs.exp() * log_probs.clamp(min=-30.0)).sum(-1).mean()

                ratio = (new_lp - old_lp).exp()
                s1 = ratio * adv_t
                s2 = ratio.clamp(1.0 - CLIP_EPS, 1.0 + CLIP_EPS) * adv_t
                p_loss = -torch.min(s1, s2).mean() - ENT_COEF * ent
                v_loss = F.binary_cross_entropy_with_logits(val_out[:, 0], win_t) + 4.0 * F.mse_loss(val_out[:, 1], sc_t)

                optimizer.zero_grad()
                (p_loss + VF_COEF * v_loss).backward()
                torch.nn.utils.clip_grad_norm_(net.parameters(), 0.5)
                optimizer.step()

                with torch.no_grad():
                    kl = (old_lp - new_lp).mean().item()
                lp_sum += p_loss.item()
                lv_sum += v_loss.item()
                ent_sum += ent.item()
                kl_sum += kl
                n_upd += 1

        # Prevent MPS memory fragmentation / slowdown over long runs
        del batch, enc_all
        gc.collect()
        if device == "mps":
            torch.mps.empty_cache()

        lp, lv, ent_m, kl_m = lp_sum / max(n_upd, 1), lv_sum / max(n_upd, 1), ent_sum / max(n_upd, 1), kl_sum / max(n_upd, 1)

        arena_txt = ""
        if it == 1 or it % args.eval_every == 0 or it == args.iters:
            arena_txt = compare(net, encoder, args.eval_battles, device, threads=args.threads)
            try:
                all_win = float(arena_txt.split("all: win ")[1].split()[0])
            except Exception:
                all_win = st["win_rate"]
            if all_win > best_win:
                best_win = all_win
                save(out_path, net, iter=it, total_eps=total_eps, arena=arena_txt, all_win=all_win)
                arena_txt += " *BEST*"

        elapsed = (time.time() - begin) / 60.0
        log(f"{elapsed:5.1f}m | {it:4d} | {st['win_rate']*100:6.1f}% | {st['score']:6.3f} | {st['info_groups']*100:6.1f}% | "
            f"{lp:6.3f}/{lv:6.3f} | {ent_m:5.2f} | {kl_m:+.3f} | {arena_txt}")
        if it == 1 or it % (args.eval_every * 2) == 0:
            log(f"  [REPLAY] {_sample_replay(net, encoder, device, seed=100 + it)}")
        rec = {
            "ts": time.time(),
            "elapsed_min": round(elapsed, 2),
            "step": it,
            "target_steps": args.iters,
            "shards": total_eps,
            "loss_p": float(lp),
            "loss_v": float(lv),
            "brier": max(0.0, min(1.0, float(lv / 4.0))),
            "score_corr": float(st["win_rate"]),
            "gain": float(st["score"] - 0.5),
            "gain_possible": 0.5,
            **({"arena": arena_txt} if arena_txt else {}),
        }
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps(rec) + "\n")

    with metrics_path.open("a", encoding="utf-8") as mf:
        mf.write(json.dumps({"ts": time.time(), "step": args.iters, "done": True}) + "\n")
    log(f"{'=' * 92}\n  GRPO Done! best_arena_win={best_win:.3f} | saved={out_path}")


if __name__ == "__main__":
    main()
