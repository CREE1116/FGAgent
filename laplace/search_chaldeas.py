"""2-turn lookahead search on Rust Chaldeas: Laplace proposes top actions, Sheba scores states.

    python -m laplace.search_chaldeas --battles 64 --candidates 5 --dice 2
"""
from __future__ import annotations

import argparse
import time
from pathlib import Path

import numpy as np
import torch

import chaldeas as ce

from . import accounts, rule
from .battles import MAX_TURNS, SPELL_ODDS, TARGETS, Sampler, chaldeas_score, hide_spells, progress
from .chaldeas_net import Encoder, Net, load, masked
from .stages import PLACES, WAVES, Pool
from .train_chaldeas import MODELS


@torch.no_grad()
def _search_action(
    battle: ce.Battle,
    stage,
    obs1: np.ndarray,
    mask1: np.ndarray,
    codes1: np.ndarray,
    later1: np.ndarray,
    may_spell: bool,
    laplace: Net,
    sheba: Net,
    encoder: Encoder,
    pool: Pool,
    device: str,
    rng: np.random.Generator,
    n_cand: int = 5,
    n_dice: int = 2,
    horizon_turns: int = 2,
    threads: int = 4,
) -> int:
    """Pick the best action via 2-turn lookahead scored by hand-blind Sheba."""
    x = encoder(obs1, codes1, later1, device)
    logits, _ = laplace(x)
    m_t = torch.as_tensor(mask1 > 0, device=device)
    ml = masked(logits, m_t)[0]
    legal = int(m_t[0].sum().item())
    if legal <= 1:
        return int(ml.argmax().item())

    k = min(n_cand, legal)
    top_acts = torch.topk(ml, k).indices.cpu().numpy().astype(np.int32)

    # Common random seeds shared across all k candidates
    seeds = rng.integers(2**63, size=n_dice)
    m = k * n_dice
    clones = []
    init_acts = np.empty(m, np.int32)
    for ci, act in enumerate(top_acts):
        for di in range(n_dice):
            c = battle.clone()
            c.reseed(int(seeds[di]))
            clones.append(c)
            init_acts[ci * n_dice + di] = act

    pointers = np.array([c._p for c in clones], np.uintp)
    start_turn = int(ce.view(obs1)["total_turn"][0])
    target_turn = start_turn + horizon_turns
    scores = np.zeros(m, np.float32)
    done = np.zeros(m, bool)
    going = np.arange(m)
    acts = init_acts.copy()

    cur_obs = np.empty((m, ce.OBS), np.int32)
    cur_mask = np.empty((m, ce.ACTIONS), np.uint8)
    codes_m = np.repeat(codes1, m, axis=0)
    later_m = np.repeat(later1, m, axis=0)
    may_m = np.full(m, may_spell, bool)

    steps = 0
    while len(going) and steps < horizon_turns * 10:
        steps += 1
        ptr = pointers[going]
        sub_res = np.zeros(len(going), np.int32)
        sub_obs = np.empty((len(going), ce.OBS), np.int32)
        sub_mask = np.empty((len(going), ce.ACTIONS), np.uint8)
        acts_c = np.ascontiguousarray(acts, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, len(going), acts_c.ctypes.data, None, sub_res.ctypes.data, sub_obs.ctypes.data, sub_mask.ctypes.data, threads)
        hide_spells(sub_obs, sub_mask, may_m[going])
        pointed = (acts >= TARGETS.start) & (acts < TARGETS.stop)
        sub_mask[pointed, TARGETS] = 0
        cur_obs[going], cur_mask[going] = sub_obs, sub_mask

        v = ce.view(sub_obs)
        over = (sub_res > 0) | (v["total_turn"] > MAX_TURNS)
        reached = (~over) & (v["total_turn"] >= target_turn)

        for li in np.flatnonzero(over):
            gi = int(going[li])
            win = bool(sub_res[li] == 1)
            sp_used = max(0, 3 - int(v["spells"][li])) if may_spell else 0
            if win:
                scores[gi] = chaldeas_score(True, min(int(v["total_turn"][li]), MAX_TURNS), len(stage.hp), 1.0, sp_used)
            else:
                st_d = clones[gi].state()
                scores[gi] = chaldeas_score(False, min(st_d["total"], MAX_TURNS), len(stage.hp), progress(st_d, stage), sp_used)
            done[gi] = True

        # Score horizon-reached states with hand-blind Sheba
        r_idx = np.flatnonzero(reached)
        if len(r_idx):
            g_r = going[r_idx]
            for li, gi in zip(r_idx, g_r):
                later_m[gi] = pool.later(stage, int(v["wave"][li]))
            xr = encoder(cur_obs[g_r], codes_m[g_r], later_m[g_r], device)
            s_val = sheba.judge(xr, no_hand=True)[:, 1].cpu().numpy()
            scores[g_r] = s_val
            done[g_r] = True

        going = going[~(over | reached)]
        if len(going):
            # Advance unfinished trajectories greedily with Laplace
            vw = ce.view(cur_obs[going])["wave"]
            for li, gi in enumerate(going):
                later_m[gi] = pool.later(stage, int(vw[li]))
            xg = encoder(cur_obs[going], codes_m[going], later_m[going], device)
            lg, _ = laplace(xg)
            acts = masked(lg, torch.as_tensor(cur_mask[going] > 0, device=device)).argmax(1).cpu().numpy().astype(np.int32)

    # Score any step-capped unfinished trajectories with Sheba
    if len(going):
        xg = encoder(cur_obs[going], codes_m[going], later_m[going], device)
        scores[going] = sheba.judge(xg, no_hand=True)[:, 1].cpu().numpy()

    mean_scores = scores.reshape(k, n_dice).mean(axis=1)
    return int(top_acts[int(np.argmax(mean_scores))])


def eval_mode(
    mode: str,
    starts: list,
    spells: list[bool],
    seeds: list[int],
    pool: Pool,
    encoder: Encoder,
    laplace: Net | None,
    sheba: Net | None,
    device: str,
    n_cand: int,
    n_dice: int,
    horizon: int,
    threads: int,
) -> tuple[np.ndarray, float]:
    n = len(starts)
    out = np.zeros((n, 3), np.float32)  # won, score, boss
    rng = np.random.default_rng(999)
    decisions = 0
    t0 = time.time()

    for i, (st, may_sp, sd) in enumerate(zip(starts, spells, seeds)):
        codes = np.zeros((1, accounts.PARTY, accounts.CARDS, 2), np.int32)
        for place, svt in enumerate(st.team):
            for card, code in enumerate((svt or {}).get("commandCodeIds", ())):
                if code:
                    codes[0, place, card] = pool.code_skills[code]
        b = ce.Battle(st.stage.key, st.team, st.mystic_code, seed=sd)
        ptr = np.array([b._p], np.uintp)
        obs = np.empty((1, ce.OBS), np.int32)
        mask = np.empty((1, ce.ACTIONS), np.uint8)
        res = np.zeros(1, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, 1, np.array([-1], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
        hide_spells(obs, mask, np.array([may_sp]))

        last_turn = int(ce.view(obs)["total_turn"][0])
        targeted = False
        steps = 0
        while steps < MAX_TURNS * 8:
            steps += 1
            if targeted:
                mask[0, TARGETS] = 0
            v = ce.view(obs)
            later = pool.later(st.stage, int(v["wave"][0]))[None]
            decisions += 1
            if mode == "rule":
                act = int(rule.act(obs, mask, rng)[0])
            elif mode == "laplace":
                with torch.no_grad():
                    lg, _ = laplace(encoder(obs, codes, later, device))
                    act = int(masked(lg, torch.as_tensor(mask > 0, device=device)).argmax(1).item())
            else:
                act = _search_action(
                    b, st.stage, obs, mask, codes, later, may_sp, laplace, sheba, encoder, pool, device, rng,
                    n_cand=n_cand, n_dice=n_dice, horizon_turns=horizon, threads=threads,
                )
            if TARGETS.start <= act < TARGETS.stop:
                targeted = True
            ce._lib.ce_step(ptr.ctypes.data, 1, np.array([act], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
            hide_spells(obs, mask, np.array([may_sp]))
            v2 = ce.view(obs)
            if int(v2["total_turn"][0]) != last_turn:
                last_turn = int(v2["total_turn"][0])
                targeted = False
            if res[0] > 0 or int(v2["total_turn"][0]) > MAX_TURNS:
                win = bool(res[0] == 1)
                sp_used = max(0, 3 - int(v2["spells"][0])) if may_sp else 0
                if win:
                    sc = chaldeas_score(True, min(int(v2["total_turn"][0]), MAX_TURNS), len(st.stage.hp), 1.0, sp_used)
                else:
                    st_d = b.state()
                    sc = chaldeas_score(False, min(st_d["total"], MAX_TURNS), len(st.stage.hp), progress(st_d, st.stage), sp_used)
                out[i] = (1.0 if win else 0.0, sc, 1.0 if st.stage.boss else 0.0)
                break
    ms_per_dec = (time.time() - t0) * 1000.0 / max(decisions, 1)
    return out, ms_per_dec


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--laplace", type=Path, default=MODELS / "special_grpo.pt")
    parser.add_argument("--sheba", type=Path, default=MODELS / "special_joint.pt")
    parser.add_argument("--battles", type=int, default=64)
    parser.add_argument("--candidates", type=int, default=5)
    parser.add_argument("--dice", type=int, default=2)
    parser.add_argument("--horizon", type=int, default=2)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--seed", type=int, default=7)
    parser.add_argument("--device", default="mps" if torch.backends.mps.is_available() else "cpu")
    args = parser.parse_args()

    pool = Pool.load()
    sampler = Sampler(pool, held_out=True)
    rng = np.random.default_rng(args.seed)
    starts = [sampler(rng) for _ in range(args.battles)]
    spells = [bool(rng.random() < SPELL_ODDS) for _ in range(args.battles)]
    seeds = [int(rng.integers(2**63)) for _ in range(args.battles)]

    encoder, device = Encoder(), args.device
    laplace = load(args.laplace, encoder, device)
    sheba = load(args.sheba, encoder, device)

    results = {}
    for mode in ("rule", "laplace", "search"):
        out, ms = eval_mode(
            mode, starts, spells, seeds, pool, encoder, laplace, sheba, device,
            args.candidates, args.dice, args.horizon, args.threads,
        )
        results[mode] = (out, ms)
        boss = out[:, 2] > 0
        print(
            f"[{mode:7s}] all: win={out[:,0].mean():.3f} score={out[:,1].mean():.3f} | "
            f"boss({int(boss.sum())}): win={out[boss,0].mean():.3f} score={out[boss,1].mean():.3f} | {ms:.1f} ms/action",
            flush=True,
        )

    r_out = results["rule"][0]
    s_out = results["search"][0]
    d = s_out - r_out
    print(f"\nSearch vs Rule delta: win={d[:,0].mean():+.3f} (±{1.96*d[:,0].std()/len(d)**0.5:.3f}), score={d[:,1].mean():+.3f}")


if __name__ == "__main__":
    main()
