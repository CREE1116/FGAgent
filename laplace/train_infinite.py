"""Autonomous Infinite Self-Improving Trainer for Laplace & Sheba (Windows CUDA / Mac MPS / Linux).

Designed to run unattended for days on an external GPU server:
  - Auto-Resume: saves full state (weights + optimizer + curriculum + round) atomically to `infinite_latest.pt`
  - Auto-Rollback: monitors composite score (General Win + Boss Win + System 3T Rate), NaN/Inf, and Entropy
    collapse; automatically reverts to `infinite_best.pt` and adjusts LR on regression
  - Auto-Curriculum: dynamically balances general vs system party ratio (`system_prob` in 0.15..0.50) based
    on weak metrics, and periodically runs fresh combo distillation without manual recipe tuning
  - CUDA bf16 autocast + periodic cache cleanup for sustained high throughput on Windows/Linux NVIDIA GPUs
  - Streams live metrics to `laplace.monitor` (accessible over Tailscale at http://<server-ip>:8780)

    python -m laplace.train_infinite --groups 64 --group-size 4 --threads 16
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

from . import accounts
from .battles import Sampler, hide_spells
from .chaldeas_net import Encoder, Net, load, masked, save, to_tensors
from .distill_combos import generate_combo_demos
from .stages import Pool
from .train_chaldeas import MODELS, compare
from .train_grpo_chaldeas import (
    CLIP_EPS,
    ENT_COEF,
    VF_COEF,
    MixedSystemSampler,
    _rollout_groups,
)
from .train_ppo_chaldeas import _sample_replay


def _eval_system_3t(net: Net, encoder: Encoder, pool: Pool, device: str) -> tuple[float, str]:
    """Evaluate 3 canonical system archetypes and return (mean 3/turns in [0, 1], summary string)."""
    svts = accounts.servants()
    cno_to_id = {s["collectionNo"]: sid for sid, s in svts.items()}
    farm_stages = [st for st in pool.stages if len(st.hp) == 3 and not st.boss and 120_000 < sum(map(sum, st.hp)) < 350_000]
    if not farm_stages:
        return 0.0, "no_stage"
    st = farm_stages[0]

    def mk(cno: int, *, np_lv: int = 1, ce_id: int | None = None, friend: bool = False) -> dict:
        sid = cno_to_id[cno]
        u = accounts.make_servant(sid, 90, 4, (10, 10, 10), np_lv, fou=1000, appends=(0, 10, 0, 0, 0))
        if ce_id:
            u["equip1"] = {"id": ce_id, "limitBreak": True, "lv": 100}
        return (u | {"supportType": "friend"}) if friend else u

    cases = [
        ("Arts", [mk(268, np_lv=5), mk(284), mk(284, friend=True), mk(37), None, None]),
        ("Buster", [mk(2, np_lv=5, ce_id=9400340), mk(314), mk(314, friend=True), mk(316), None, None]),
    ]
    net.eval()
    scores, parts = [], []
    for label, team in cases:
        b = ce.Battle(st.key, team, (20, 10), seed=42)
        ptr = np.array([b._p], np.uintp)
        obs = np.empty((1, ce.OBS), np.int32)
        mask = np.empty((1, ce.ACTIONS), np.uint8)
        res = np.zeros(1, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, 1, np.array([-1], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
        hide_spells(obs, mask, np.array([False]))
        codes = np.zeros((1, 6, 5, 2), np.int32)
        turns = 15
        won = False
        for _ in range(45):
            v = ce.view(obs)
            later = pool.later(st, int(v["wave"][0]))[None]
            with torch.no_grad():
                lg, _ = net(encoder(obs, codes, later, device))
                act = int(masked(lg, torch.as_tensor(mask > 0, device=device)).argmax(1).item())
            ce._lib.ce_step(ptr.ctypes.data, 1, np.array([act], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
            hide_spells(obs, mask, np.array([False]))
            if res[0] > 0:
                won = bool(res[0] == 1)
                turns = max(1, int(ce.view(obs)["total_turn"][0]))
                break
        scores.append(min(3.0 / turns, 1.0) if won else 0.0)
        parts.append(f"{label}:{turns}T" if won else f"{label}:L")
    return float(np.mean(scores)), " ".join(parts)


def _combo_refresh(
    net: Net, optimizer: torch.optim.Optimizer, encoder: Encoder, pool: Pool, device: str, rng: np.random.Generator,
    amp_ctx, steps: int = 40,
) -> float:
    """Short fresh combo-demo distillation pass to keep 3T looping sharp without forgetting."""
    demos = generate_combo_demos(pool, 80, rng)
    if len(demos) < 64:
        return 0.0
    c_obs = np.stack([r["obs"] for r in demos])
    c_mask = np.stack([r["mask"] for r in demos])
    c_codes = np.stack([r["codes"] for r in demos])
    c_later = np.stack([r["later"] for r in demos])
    c_act = np.array([r["act"] for r in demos], np.int64)
    c_win = np.array([r["win"] for r in demos], np.float32)
    c_score = np.array([r["score"] for r in demos], np.float32)
    c_enc = encoder.arrays(c_obs, c_codes, c_later)

    net.train()
    bs = min(256, len(demos))
    last_loss = 0.0
    for _ in range(steps):
        ci = rng.integers(len(demos), size=bs)
        x = to_tensors({k: v[ci] for k, v in c_enc.items()}, device)
        m = torch.as_tensor(c_mask[ci], device=device)
        a = torch.as_tensor(c_act[ci], device=device)
        w = torch.as_tensor(c_win[ci], device=device)
        s = torch.as_tensor(c_score[ci], device=device)
        with amp_ctx():
            lg, _ = net(x)
            v = net.judge(x, no_hand=True)
            loss = F.cross_entropy(masked(lg, m), a) + 0.5 * (F.binary_cross_entropy_with_logits(v[:, 0], w) + 4.0 * F.mse_loss(v[:, 1], s))
        optimizer.zero_grad()
        loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 0.5)
        optimizer.step()
        last_loss = float(loss.item())
    return last_loss


# Practical 1★~3★ staples kept alongside all 4★~5★ servants when --high-rarity-pool is enabled
_LOW_STAR_STAPLES = frozenset({
    15,   # Euryale
    16,   # Arash
    17,   # Cu Chulainn
    21,   # Leonidas
    24,   # Georgios
    33,   # Hans Christian Andersen
    34,   # Shakespeare
    36,   # Mozart
    79,   # Paracelsus
    174,  # Paul Bunyan
    249,  # Asclepius
    258,  # Chen Gong
    294,  # Oda Nobukatsu
    341,  # Mary Anning
    352,  # Xu Fu
})


def _save_state(path: Path, net: Net, optimizer: torch.optim.Optimizer, meta: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    torch.save({
        "special": net.special,
        "sees_hand": net.sees_hand,
        "state": net.state_dict(),
        "optimizer": optimizer.state_dict(),
        "about": meta,
    }, tmp)
    tmp.replace(path)


def _clear_cache(device: str) -> None:
    gc.collect()
    if device.startswith("cuda") and torch.cuda.is_available():
        torch.cuda.empty_cache()
    elif device == "mps" and torch.backends.mps.is_available():
        torch.mps.empty_cache()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--name", default="infinite")
    parser.add_argument("--init", type=Path, default=MODELS / "special_combo.pt",
                        help="Initial checkpoint if no infinite_latest.pt exists yet")
    parser.add_argument("--groups", type=int, default=32, help="New battles per round (64-128 recommended on 4090/A100)")
    parser.add_argument("--group-size", type=int, default=4)
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--batch-size", type=int, default=512)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    parser.add_argument("--resume-lr", type=float, default=0.0, help="If >0 on resume, override saved LR and reset weights to best_path")
    parser.add_argument("--init-sys-prob", type=float, default=0.30)
    parser.add_argument("--min-sys-prob", type=float, default=0.15)
    parser.add_argument("--max-sys-prob", type=float, default=0.50)
    parser.add_argument("--high-rarity-pool", action="store_true",
                        help="Filter training pool to 4★~5★ servants + practical low-star staples (Arash, Chen Gong, Xu Fu, etc.)")
    parser.add_argument("--max-iters", type=int, default=0, help="0 = truly infinite until stopped")
    parser.add_argument("--eval-every", type=int, default=10)
    parser.add_argument("--distill-every", type=int, default=25, help="Periodic combo refresh interval (0 = off)")
    parser.add_argument("--eval-battles", type=int, default=256)
    parser.add_argument("--threads", type=int, default=max((os.cpu_count() or 4) - 2, 1))
    parser.add_argument("--seed", type=int, default=2026)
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

    # Auto-resume from latest checkpoint if present, else warm-start from --init or scratch
    if latest_path.exists():
        ckpt = torch.load(latest_path, map_location="cpu", weights_only=True)
        net = Net(encoder, ckpt["special"], True).to(device)
        net.load_state_dict(ckpt["state"])
        meta = dict(ckpt.get("about") or {})
        start_iter = int(meta.get("iter", 0))
        total_eps = int(meta.get("total_eps", 0))
        best_comp = float(meta.get("best_comp", -1.0))
        best_all_win = float(meta.get("best_all_win", 0.0))
        cur_lr = float(meta.get("lr", args.lr))
        sys_prob = float(meta.get("sys_prob", 0.30))
        bad_evals = int(meta.get("bad_evals", 0))
        rollbacks = int(meta.get("rollbacks", 0))
        if args.resume_lr > 0:
            cur_lr = args.resume_lr
            bad_evals = 0
            if best_path.exists():
                net.load_state_dict(torch.load(best_path, map_location="cpu", weights_only=True)["state"])
            optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
            resumed = f"RESUMED {best_path.name} @ iter {start_iter} (lr={cur_lr:.1e})"
        else:
            optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
            if "optimizer" in ckpt:
                try:
                    optimizer.load_state_dict(ckpt["optimizer"])
                except Exception:
                    pass
            resumed = f"RESUMED {latest_path.name} @ iter {start_iter}"
    elif args.init.exists():
        net = load(args.init, encoder, device)
        net.sees_hand = True
        start_iter = total_eps = bad_evals = rollbacks = 0
        best_comp, best_all_win, cur_lr, sys_prob = -1.0, 0.0, args.lr, args.init_sys_prob
        optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
        resumed = f"INIT from {args.init.name}"
    else:
        net = Net(encoder, special=True, sees_hand=True).to(device)
        start_iter = total_eps = bad_evals = rollbacks = 0
        best_comp, best_all_win, cur_lr, sys_prob = -1.0, 0.0, args.lr, args.init_sys_prob
        optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
        resumed = "FRESH scratch"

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
    log(f"  [INFINITE AUTONOMOUS GRPO] {resumed} | device={device} (bf16={use_bf16}) | {args.groups}x{args.group_size} | threads={args.threads}")
    log(f"  best={best_path.name} | latest={latest_path.name} | max_iters={args.max_iters or 'INF'}")
    log(f"{'=' * 100}")
    log(f"{'Time':>6s} | {'Iter':>5s} | {'SysP':>4s} | {'LR':>7s} | {'WinR':>6s} | {'InfoG':>5s} | {'Ent':>4s} | {'KL':>6s} | {'Comp':>5s} | {'Eval / Safety'}")
    log("-" * 118)

    begin = time.time()
    it = start_iter

    while not stop_requested and (args.max_iters == 0 or it < start_iter + args.max_iters):
        it += 1
        sampler = MixedSystemSampler(base_sampler, system_prob=sys_prob)
        batch, st = _rollout_groups(net, encoder, sampler, args.groups, args.group_size, rng, device, args.threads)
        total_eps += args.groups * args.group_size
        M = len(batch["act"])
        enc_all = encoder.arrays(batch["obs"], batch["codes"], batch["later"])

        net.train()
        for g in optimizer.param_groups:
            g["lr"] = cur_lr

        lp_sum = lv_sum = ent_sum = kl_sum = 0.0
        n_upd = 0
        nan_hit = False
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

                with amp_ctx():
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
                    total_loss = p_loss + VF_COEF * v_loss

                if not torch.isfinite(total_loss):
                    nan_hit = True
                    break
                optimizer.zero_grad()
                total_loss.backward()
                torch.nn.utils.clip_grad_norm_(net.parameters(), 0.5)
                optimizer.step()

                with torch.no_grad():
                    kl = (old_lp - new_lp).mean().item()
                lp_sum += p_loss.item()
                lv_sum += v_loss.item()
                ent_sum += ent.item()
                kl_sum += kl
                n_upd += 1
            if nan_hit:
                break

        del batch, enc_all
        _clear_cache(device)

        lp = lp_sum / max(n_upd, 1)
        lv = lv_sum / max(n_upd, 1)
        ent_m = ent_sum / max(n_upd, 1)
        kl_m = kl_sum / max(n_upd, 1)

        # Periodic fresh combo distillation refresh
        refresh_note = ""
        if not nan_hit and args.distill_every > 0 and it % args.distill_every == 0:
            dl = _combo_refresh(net, optimizer, encoder, pool, device, rng, amp_ctx, steps=35)
            refresh_note = f" [ComboRefresh loss={dl:.2f}]"
            _clear_cache(device)

        # Immediate emergency rollback on NaN/Inf or Entropy Collapse
        note = refresh_note
        comp = best_comp
        arena_txt = ""
        if nan_hit or ent_m < 0.35:
            if best_path.exists():
                net.load_state_dict(torch.load(best_path, map_location=device, weights_only=True)["state"])
                cur_lr = max(cur_lr * 0.7, 3e-5)
                optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
                rollbacks += 1
                bad_evals = 0
                note += f" [AUTO-ROLLBACK #{rollbacks}: {'NaN' if nan_hit else f'Ent={ent_m:.2f}'} -> lr={cur_lr:.1e}]"
        elif it == start_iter + 1 or it % args.eval_every == 0 or stop_requested:
            arena_txt = compare(net, encoder, args.eval_battles, device, threads=args.threads)
            sys_sc, sys_txt = _eval_system_3t(net, encoder, pool, device)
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
                save(best_path, net, iter=it, total_eps=total_eps, comp=comp, all_win=all_win, boss_win=boss_win, sys=sys_txt)
                note += " *BEST*"
            elif comp < best_comp - 0.055:
                bad_evals += 1
                if bad_evals >= 3 and best_path.exists():
                    net.load_state_dict(torch.load(best_path, map_location=device, weights_only=True)["state"])
                    cur_lr = max(cur_lr * 0.80, 4e-5)
                    optimizer = torch.optim.AdamW(net.parameters(), lr=cur_lr, weight_decay=0.01)
                    rollbacks += 1
                    bad_evals = 0
                    note += f" [AUTO-ROLLBACK #{rollbacks}: drop -> lr={cur_lr:.1e}]"
            else:
                bad_evals = 0
                # Gentle LR recovery if stable
                cur_lr = min(cur_lr * 1.03, args.lr)

            # Auto-Curriculum: balance system_prob based on weak spots
            if sys_sc < 0.85 and all_win >= best_all_win - 0.015:
                sys_prob = min(args.max_sys_prob, round(sys_prob + 0.05, 2))
            elif all_win < best_all_win - 0.015:
                sys_prob = max(args.min_sys_prob, round(sys_prob - 0.05, 2))

            _save_state(latest_path, net, optimizer, {
                "iter": it, "total_eps": total_eps, "best_comp": best_comp, "best_all_win": best_all_win,
                "lr": cur_lr, "sys_prob": sys_prob, "bad_evals": bad_evals, "rollbacks": rollbacks,
            })

        elapsed = (time.time() - begin) / 60.0
        log(f"{elapsed:5.1f}m | {it:5d} | {sys_prob:4.2f} | {cur_lr:7.1e} | {st['win_rate']*100:5.1f}% | "
            f"{st['info_groups']*100:4.0f}% | {ent_m:4.2f} | {kl_m:+.3f} | {comp:5.3f} |{note}")
        if it == start_iter + 1 or it % (args.eval_every * 2) == 0:
            log(f"  [REPLAY] {_sample_replay(net, encoder, device, seed=200 + it)}")
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps({
                "ts": time.time(), "elapsed_min": round(elapsed, 2), "step": it,
                "target_steps": (start_iter + args.max_iters) if args.max_iters else None,
                "shards": total_eps, "loss_p": float(lp), "loss_v": float(lv),
                "brier": max(0.0, min(1.0, float(lv / 4.0))), "score_corr": float(st["win_rate"]),
                "gain": float(comp - 0.6) if comp > 0 else 0.0, "gain_possible": 0.4,
                **({"arena": f"Comp={comp:.3f} | {arena_txt}"} if arena_txt else {}),
            }) + "\n")

    # Graceful final save on SIGINT/SIGTERM or max_iters
    _save_state(latest_path, net, optimizer, {
        "iter": it, "total_eps": total_eps, "best_comp": best_comp, "best_all_win": best_all_win,
        "lr": cur_lr, "sys_prob": sys_prob, "bad_evals": bad_evals, "rollbacks": rollbacks,
    })
    log(f"Saved graceful checkpoint {latest_path.name} @ iter {it} (rollbacks={rollbacks}, best_comp={best_comp:.3f})")


if __name__ == "__main__":
    main()
