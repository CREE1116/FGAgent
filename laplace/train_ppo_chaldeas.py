"""Stage 2 Online Self-Play PPO on the Rust Chaldeas engine (no rule.py in the loop).

Starts from a warm-started checkpoint (e.g. `special_joint.pt` with a strong Sheba critic) and trains
Laplace (457 masked actions, hand ON) + Sheba (hand-blind win/score critic, hand OFF) jointly via
clipped PPO with GAE on 128 parallel Rust Chaldeas battles.

    python -m laplace.train_ppo_chaldeas --init data/chaldeas_models/special_joint.pt --iters 100
"""
from __future__ import annotations

import argparse
import json
import os
import time
from pathlib import Path

import numpy as np
import torch
from torch.nn import functional as F

import chaldeas as ce

from .battles import Battles, Sampler
from .chaldeas_net import Encoder, Net, load, masked, save, to_tensors
from .stages import Pool
from .teacher import FOLDER as TEACHER_FOLDER
from .train_chaldeas import MODELS, compare, read

GAMMA = 0.99
GAE_LAMBDA = 0.95
CLIP_EPS = 0.2
ENT_COEF = 0.001  # small enough not to drown out PPO advantage in 457-action space
VF_COEF = 1.0


@torch.no_grad()
def _act_and_value(
    net: Net, encoder: Encoder, obs: np.ndarray, mask: np.ndarray, codes: np.ndarray, later: np.ndarray, device: str,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Sample actions from all 457 legal masked actions and compute hand-blind Sheba score values."""
    net.eval()
    n = len(obs)
    acts = np.zeros(n, np.int64)
    logps = np.zeros(n, np.float32)
    vals = np.zeros(n, np.float32)
    for idx in np.array_split(np.arange(n), max(n // 256, 1)):
        x = encoder(obs[idx], codes[idx], later[idx], device)
        logits, _ = net(x)
        v = net.judge(x, no_hand=True)[:, 1]
        m = torch.as_tensor(mask[idx] > 0, device=device)
        log_probs = masked(logits, m).log_softmax(-1)
        probs = log_probs.exp()
        chosen = torch.multinomial(probs, 1).squeeze(-1)
        acts[idx] = chosen.cpu().numpy()
        logps[idx] = log_probs.gather(1, chosen[:, None]).squeeze(-1).cpu().numpy()
        vals[idx] = v.cpu().numpy()
    return acts, logps, vals


def _bc_warmup(net: Net, encoder: Encoder, device: str, steps: int, rng: np.random.Generator, log) -> None:
    """Quick 457-way BC polish on teacher `best` actions so PPO starts sharp (Ent ~1.5, win ~60%) instead of uniform."""
    if steps <= 0:
        return
    files = sorted((TEACHER_FOLDER / "train").glob("*[0-9].npz"))[-40:]
    if not files:
        return
    shards = [read(f, encoder) for f in files]
    opt = torch.optim.AdamW(net.parameters(), lr=3e-4, weight_decay=0.01)
    net.train()
    t0 = time.time()
    for st in range(1, steps + 1):
        picks = [shards[i] for i in rng.integers(len(shards), size=8)]
        rows = [rng.integers(len(d["q"]), size=64) for d in picks]
        b = {k: np.concatenate([d[k][r] for d, r in zip(picks, rows, strict=True)]) for k in picks[0]}
        x = to_tensors({k[2:]: v for k, v in b.items() if k.startswith("x_")}, device)
        m_t = torch.as_tensor(b["mask"], device=device)
        # Pick teacher's best action among candidates for each state
        there = b["actions"] >= 0
        best_idx = np.where(there, b["q"], -1e9).argmax(1)
        best_act = torch.as_tensor(b["actions"][np.arange(len(best_idx)), best_idx], device=device, dtype=torch.long)
        logits, _ = net(x)
        loss = F.cross_entropy(masked(logits, m_t), best_act)
        opt.zero_grad()
        loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
        opt.step()
    log(f"  [BC Warmup] {steps} steps on {len(shards)} shards in {time.time() - t0:.1f}s | final CE={loss.item():.3f}")


@torch.no_grad()
def _sample_replay(net: Net, encoder: Encoder, device: str, seed: int = 7) -> str:
    """Play 1 held-out battle and return a concise human-readable action summary for sanity-checking."""
    net.eval()
    env = Battles(Sampler(Pool.load(), held_out=True), 1, seed=seed, threads=1)
    stage_name = f"Q{env.starts[0].stage.key[0]}({'BOSS' if env.starts[0].stage.boss else 'norm'})"
    moves: list[str] = []
    for _ in range(12):
        x = encoder(env.obs, env.codes, env.later, device)
        logits, _ = net(x)
        act = int(masked(logits, torch.as_tensor(env.mask > 0, device=device)).argmax(1).item())
        desc = ce.describe(act)
        moves.append(f"T{int(ce.view(env.obs)['total_turn'][0])}:{desc[0]}{desc[1:] if len(desc) > 1 else ''}")
        ends = env.step(np.array([act]))
        if ends:
            e = ends[0]
            return f"{stage_name} -> {'WIN' if e.won else 'LOSS'}({e.turns}T, sc={e.score:.2f}) | " + " -> ".join(moves[:10])
    return f"{stage_name} -> ongoing | " + " -> ".join(moves[:10])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--init", type=Path, default=MODELS / "special_joint.pt")
    parser.add_argument("--name", default="special_ppo")
    parser.add_argument("--warmup-steps", type=int, default=120)
    parser.add_argument("--n-envs", type=int, default=128)
    parser.add_argument("--rollout-steps", type=int, default=48)
    parser.add_argument("--epochs", type=int, default=4)
    parser.add_argument("--batch-size", type=int, default=512)
    parser.add_argument("--iters", type=int, default=80)
    parser.add_argument("--lr", type=float, default=3e-4)
    parser.add_argument("--eval-every", type=int, default=5)
    parser.add_argument("--eval-battles", type=int, default=256)
    parser.add_argument("--threads", type=int, default=max((os.cpu_count() or 2) - 4, 1))
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--device", default="mps" if torch.backends.mps.is_available() else "cpu")
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    rng = np.random.default_rng(args.seed)
    encoder, device = Encoder(), args.device
    net = load(args.init, encoder, device)
    net.sees_hand = True
    net.train()

    optimizer = torch.optim.AdamW(net.parameters(), lr=args.lr, weight_decay=0.01)
    env = Battles(Sampler(Pool.load(), held_out=False), args.n_envs, seed=args.seed, threads=args.threads)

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

    log(f"\n{'=' * 88}")
    log(f"  [SELF-PLAY PPO] init={args.init.name} | envs={args.n_envs} x {args.rollout_steps} | device={device} | iters={args.iters}")
    log(f"  model={out_path.name} | log={log_path}")
    log(f"{'=' * 88}")
    _bc_warmup(net, encoder, device, args.warmup_steps, rng, log)
    log(f"{'Time':>6s} | {'Iter':>4s} | {'Ep':>5s} | {'WinRate':>7s} | {'Score':>6s} | {'Loss(P/V)':>13s} | {'Ent':>5s} | {'KL':>6s} | {'Arena vs Rule'}")
    log("-" * 105)

    begin = time.time()
    total_eps = 0
    best_win = -1.0
    T, N = args.rollout_steps, args.n_envs

    for it in range(1, args.iters + 1):
        # 1. Rollout collection (pure Laplace self-play on Rust Chaldeas)
        buf_obs = np.empty((T, N, env.obs.shape[1]), np.int32)
        buf_mask = np.empty((T, N, env.mask.shape[1]), np.uint8)
        buf_codes = np.empty((T, N, *env.codes.shape[1:]), np.int32)
        buf_later = np.empty((T, N, *env.later.shape[1:]), np.int32)
        buf_act = np.empty((T, N), np.int64)
        buf_logp = np.empty((T, N), np.float32)
        buf_val = np.empty((T, N), np.float32)
        buf_rew = np.zeros((T, N), np.float32)
        buf_done = np.zeros((T, N), bool)
        buf_win = np.full((T, N), np.nan, np.float32)

        ep_wins: list[float] = []
        ep_scores: list[float] = []
        for t in range(T):
            buf_obs[t] = env.obs
            buf_mask[t] = env.mask
            buf_codes[t] = env.codes
            buf_later[t] = env.later
            act, logp, val = _act_and_value(net, encoder, env.obs, env.mask, env.codes, env.later, device)
            buf_act[t], buf_logp[t], buf_val[t] = act, logp, val
            ends = env.step(act)
            for e in ends:
                buf_rew[t, e.index] = float(e.score)
                buf_done[t, e.index] = True
                buf_win[t, e.index] = 1.0 if e.won else 0.0
                ep_wins.append(1.0 if e.won else 0.0)
                ep_scores.append(float(e.score))
        total_eps += len(ep_wins)

        # Bootstrap value for unfinished trajectories
        _, _, last_val = _act_and_value(net, encoder, env.obs, env.mask, env.codes, env.later, device)

        # 2. GAE + Monte Carlo win propagation for finished episodes
        adv = np.zeros((T, N), np.float32)
        gae = np.zeros(N, np.float32)
        win_target = np.full((T, N), np.nan, np.float32)
        running_win = np.full(N, np.nan, np.float32)
        for t in reversed(range(T)):
            nxt = last_val if t == T - 1 else buf_val[t + 1]
            not_done = (~buf_done[t]).astype(np.float32)
            delta = buf_rew[t] + GAMMA * nxt * not_done - buf_val[t]
            gae = delta + GAMMA * GAE_LAMBDA * not_done * gae
            adv[t] = gae
            running_win = np.where(buf_done[t], buf_win[t], running_win)
            win_target[t] = running_win
        ret = adv + buf_val

        # Flatten (T * N)
        flat_obs = buf_obs.reshape(T * N, -1)
        flat_mask = buf_mask.reshape(T * N, -1) > 0
        flat_codes = buf_codes.reshape(T * N, *env.codes.shape[1:])
        flat_later = buf_later.reshape(T * N, *env.later.shape[1:])
        flat_act = buf_act.reshape(-1)
        flat_old_logp = buf_logp.reshape(-1)
        flat_adv = adv.reshape(-1)
        flat_adv = (flat_adv - flat_adv.mean()) / (flat_adv.std() + 1e-8)
        flat_ret = ret.reshape(-1)
        flat_win = win_target.reshape(-1)

        # Pre-encode arrays once per iteration for fast minibatch epochs
        enc_all = encoder.arrays(flat_obs, flat_codes, flat_later)

        # 3. PPO + Sheba update epochs
        net.train()
        prog = (it - 1) / max(args.iters, 1)
        lr_now = args.lr * (0.1 + 0.9 * 0.5 * (1.0 + np.cos(np.pi * prog)))
        for g in optimizer.param_groups:
            g["lr"] = lr_now

        lp_sum = lv_sum = ent_sum = kl_sum = 0.0
        n_updates = 0
        for _ in range(args.epochs):
            order = rng.permutation(T * N)
            for start in range(0, T * N - args.batch_size + 1, args.batch_size):
                idx = order[start:start + args.batch_size]
                x = to_tensors({k: v[idx] for k, v in enc_all.items()}, device)
                m_t = torch.as_tensor(flat_mask[idx], device=device)
                a_t = torch.as_tensor(flat_act[idx], device=device)
                old_lp_t = torch.as_tensor(flat_old_logp[idx], device=device)
                adv_t = torch.as_tensor(flat_adv[idx], device=device)
                ret_t = torch.as_tensor(flat_ret[idx], device=device)
                win_t = torch.as_tensor(flat_win[idx], device=device)

                logits, _ = net(x)
                val_out = net.judge(x, no_hand=True)
                log_probs = masked(logits, m_t).log_softmax(-1)
                new_lp = log_probs.gather(1, a_t[:, None]).squeeze(-1)
                probs = log_probs.exp()
                ent = -(probs * log_probs.clamp(min=-30.0)).sum(-1).mean()

                ratio = (new_lp - old_lp_t).exp()
                s1 = ratio * adv_t
                s2 = ratio.clamp(1.0 - CLIP_EPS, 1.0 + CLIP_EPS) * adv_t
                p_loss = -torch.min(s1, s2).mean() - ENT_COEF * ent

                v_mse = 4.0 * F.mse_loss(val_out[:, 1], ret_t)
                known_win = ~torch.isnan(win_t)
                v_bce = F.binary_cross_entropy_with_logits(val_out[known_win, 0], win_t[known_win]) if known_win.any() else torch.zeros((), device=device)
                v_loss = v_bce + v_mse

                optimizer.zero_grad()
                (p_loss + VF_COEF * v_loss).backward()
                torch.nn.utils.clip_grad_norm_(net.parameters(), 0.5)
                optimizer.step()

                with torch.no_grad():
                    kl = (old_lp_t - new_lp).mean().item()
                lp_sum += p_loss.item()
                lv_sum += v_loss.item()
                ent_sum += ent.item()
                kl_sum += kl
                n_updates += 1

        wr = float(np.mean(ep_wins)) if ep_wins else 0.0
        sc = float(np.mean(ep_scores)) if ep_scores else 0.0
        lp, lv, ent_m, kl_m = lp_sum / max(n_updates, 1), lv_sum / max(n_updates, 1), ent_sum / max(n_updates, 1), kl_sum / max(n_updates, 1)

        arena_txt = ""
        if it == 1 or it % args.eval_every == 0 or it == args.iters:
            arena_txt = compare(net, encoder, args.eval_battles, device, threads=args.threads)
            # Extract overall win rate from "all: win 0.XXX ..."
            try:
                all_win = float(arena_txt.split("all: win ")[1].split()[0])
            except Exception:
                all_win = wr
            if all_win > best_win:
                best_win = all_win
                save(out_path, net, iter=it, total_eps=total_eps, arena=arena_txt, all_win=all_win)
                arena_txt += " *BEST*"

        elapsed = (time.time() - begin) / 60.0
        log(f"{elapsed:5.1f}m | {it:4d} | {total_eps:5d} | {wr*100:6.1f}% | {sc:6.3f} | {lp:6.3f}/{lv:6.3f} | {ent_m:5.2f} | {kl_m:+.3f} | {arena_txt}")
        if it == 1 or it % (args.eval_every * 2) == 0:
            log(f"  [REPLAY] {_sample_replay(net, encoder, device, seed=7 + it)}")
        rec = {
            "ts": time.time(),
            "elapsed_min": round(elapsed, 2),
            "step": it,
            "target_steps": args.iters,
            "shards": total_eps,
            "loss_p": float(lp),
            "loss_v": float(lv),
            "brier": max(0.0, min(1.0, float(lv / 4.0))),
            "score_corr": float(wr),
            "gain": float(sc - 0.5),
            "gain_possible": 0.5,
            **({"arena": arena_txt} if arena_txt else {}),
        }
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps(rec) + "\n")

    with metrics_path.open("a", encoding="utf-8") as mf:
        mf.write(json.dumps({"ts": time.time(), "step": args.iters, "done": True}) + "\n")
    log(f"{'=' * 88}\n  PPO Done! best_arena_win={best_win:.3f} | saved={out_path}")


if __name__ == "__main__":
    main()
