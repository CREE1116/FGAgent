"""Laplace Speed-Clear + Boss DAgger Distillation.

Fixes Laplace dragging out turns on farming/normal/early-story battles while preserving (and improving)
Part 2 boss clear rates:
  1. Uses horizon-free rollout search (`_ToTheEnd`) with a tunable `turn_weight` so fast 3-5 turn clears
     strongly beat slow 8-12 turn stalls when both win.
  2. Collects winning trajectories across 3 balanced buckets (in parallel across CPU workers):
       - `farming`: 3-wave farming quests with starting NP CEs + meta/multicore/relay parties (`turn_weight=0.04`)
       - `normal`:  general 3-wave + early newbie story quests (`turn_weight=0.03`)
       - `boss`:    hard Part 2 story bosses drafted via Sheba (`turn_weight=0.012`)
  3. Distills into `fgo_sim_token_v1_best.zip` via KL-regularized Behavior Cloning (GPU-accelerated if CUDA
     is available) to prevent catastrophic forgetting, exports ONNX (`1611d -> 56a`), and benchmarks both
     turn speed AND boss win rate head-to-head against `token_v1`.
"""
from __future__ import annotations

import argparse
import os
import time
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path
from typing import Any

import numpy as np
import onnxruntime as ort
import torch
import torch.nn.functional as nnf

from env.fgo_sim_env import FGOSimEnv
from laplace.boss_distill import HARD_BOSSES, _draft_counter_party
from laplace.rollout_search import _PlanEnv, _ToTheEnd
from server.advisor import PolicyRunner
from simulator import equip_ce
from simulator.quests import STORY_QUESTS, load_quest, load_quest_rules


class _SpeedToTheEnd(_ToTheEnd):
    """Rollout search with turn-speed AND skill-animation penalty so fast, clean clears beat turn/skill-dragging."""

    def __init__(self, *args: Any, turn_weight: float = 0.035, skill_weight: float = 0.003, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        self.turn_weight = turn_weight
        self.skill_weight = skill_weight

    def _start(self, plan: Any, k: int) -> _PlanEnv:
        env = super()._start(plan, k)
        env.skills_used = sum(1 for a in plan if a < 36)
        return env

    def _outcome(self, env: _PlanEnv) -> float:  # type: ignore[override]
        eng = env.eng
        if eng.state == "win":
            sk = getattr(env, "skills_used", 0)
            return max(0.25, 1.0 - self.turn_weight * eng.turn - self.skill_weight * sk)
        waves = [sum(e.max_hp + sum(e.break_bars) for e in w) for w in eng.waves]
        left = sum(waves[eng.wave_idx + 1 :]) + sum(
            e.hp + sum(e.break_bars[e.bars_broken :]) for e in eng.enemies if e.alive
        )
        return 0.2 * (1.0 - min(left / max(sum(waves), 1), 1.0))


def _plan_fast_turn(
    env: FGOSimEnv,
    runner: PolicyRunner,
    *,
    turn_weight: float,
    skill_weight: float,
    rounds: tuple[tuple[int, int], ...],
    seed: int,
) -> list[int]:
    if env.eng.state != "ongoing" or env.terminated or env.truncated:
        return []
    return list(
        _SpeedToTheEnd(env, runner, rounds, seed, None, 2, False, turn_weight=turn_weight, skill_weight=skill_weight).best()
    )


def _collect_worker(task: tuple[str, int, int, str, float, float]) -> dict[str, Any]:
    """Run a chunk of episodes in one worker process."""
    bucket, start_idx, count, base_onnx, turn_weight, skill_weight = task
    runner = PolicyRunner(base_onnx)
    sheba_sess = None
    if bucket == "boss":
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        sheba_sess = ort.InferenceSession("models/deck_net.onnx", opts, providers=["CPUExecutionProvider"])

    obs_list: list[np.ndarray] = []
    mask_list: list[np.ndarray] = []
    act_list: list[int] = []
    turns_list: list[int] = []
    wins = 0

    for i in range(count):
        ep_id = start_idx + i
        seed = 30_000 + ep_id * 17
        if bucket == "farming":
            env = FGOSimEnv(
                enable_logging=False,
                pool_mode="atlas_na_all",
                rich_obs=True,
                farming_prob=1.0,
                ce_prob=0.85,
                meta_prob=0.5,
                speed_clear_mode=True,
            )
            obs, _ = env.reset(seed=seed)
            rounds = ((8, 2), (3, 2))
        elif bucket == "normal":
            newbie = 1.0 if (ep_id % 3 == 0) else 0.0
            env = FGOSimEnv(
                enable_logging=False,
                pool_mode="atlas_na_all",
                rich_obs=True,
                ce_prob=0.5 if newbie == 0.0 else 0.0,
                newbie_prob=newbie,
                speed_clear_mode=True,
            )
            obs, _ = env.reset(seed=seed)
            rounds = ((8, 2), (3, 2))
        else:
            boss_key = HARD_BOSSES[ep_id % len(HARD_BOSSES)]
            waves = load_quest(boss_key)
            rules = load_quest_rules(boss_key)
            party, ces = _draft_counter_party(boss_key, sheba_sess, seed=seed)
            equipped = [equip_ce(s, c) if c else s for s, c in zip(party, ces, strict=True)]
            env = FGOSimEnv(
                enable_logging=False,
                custom_party=equipped,
                custom_waves=waves,
                mystic_code_key="combat_uniform",
                custom_field_traits=rules["field_traits"],
                disable_order_change=rules["disable_order_change"],
                rich_obs=True,
            )
            obs, _ = env.reset(seed=seed)
            rounds = ((8, 2), (3, 3))

        ep_obs, ep_masks, ep_acts = [], [], []
        plan_queue: list[int] = []
        done = False
        while not done:
            mask = env.action_masks()
            if not plan_queue:
                plan_queue = _plan_fast_turn(
                    env,
                    runner,
                    turn_weight=turn_weight,
                    skill_weight=skill_weight,
                    rounds=rounds,
                    seed=seed + env.eng.turn * 31,
                )
            act = plan_queue.pop(0) if plan_queue else int(runner.best_actions(obs[None], mask[None])[0])
            if not mask[act]:
                plan_queue.clear()
                act = int(runner.best_actions(obs[None], mask[None])[0])
            ep_obs.append(obs.astype(np.float32))
            ep_masks.append(mask.astype(np.float32))
            ep_acts.append(int(act))
            obs, _, term, trunc, info = env.step(act)
            done = term or trunc

        if info["win"]:
            # For farming, keep only reasonably fast clears (<= 7 turns) so we don't distill slow stalls
            if bucket == "farming" and env.eng.turn > 7:
                continue
            wins += 1
            turns_list.append(int(env.eng.turn))
            obs_list.extend(ep_obs)
            mask_list.extend(ep_masks)
            act_list.extend(ep_acts)

    return {
        "bucket": bucket,
        "wins": wins,
        "total": count,
        "turns": turns_list,
        "obs": np.array(obs_list, dtype=np.float32) if obs_list else np.empty((0, 1611), dtype=np.float32),
        "masks": np.array(mask_list, dtype=np.float32) if mask_list else np.empty((0, 56), dtype=np.float32),
        "actions": np.array(act_list, dtype=np.int64) if act_list else np.empty((0,), dtype=np.int64),
    }


def collect_demos(
    *,
    farming_eps: int = 80,
    normal_eps: int = 80,
    boss_eps: int = 36,
    skill_weight: float = 0.003,
    base_onnx: str = "models/fgo_sim_token_v1_best.onnx",
    out_path: Path = Path("data/speed_boss_dagger_v2.npz"),
    workers: int = 4,
) -> Path:
    tasks: list[tuple[str, int, int, str, float, float]] = []
    chunk = max(4, min(10, farming_eps // max(1, workers)))
    for bucket, total, tw, sw in (
        ("farming", farming_eps, 0.045, skill_weight),
        ("normal", normal_eps, 0.032, skill_weight * 0.8),
        ("boss", boss_eps, 0.012, skill_weight * 0.2),
    ):
        for start in range(0, total, chunk):
            tasks.append((bucket, start, min(chunk, total - start), base_onnx, tw, sw))

    all_obs, all_masks, all_acts = [], [], []
    stats: dict[str, list[int]] = {"farming": [], "normal": [], "boss": []}
    totals: dict[str, int] = {"farming": 0, "normal": 0, "boss": 0}
    t0 = time.perf_counter()

    with ProcessPoolExecutor(max_workers=workers) as ex:
        futs = [ex.submit(_collect_worker, t) for t in tasks]
        done_n = 0
        for fut in as_completed(futs):
            res = fut.result()
            done_n += 1
            b = res["bucket"]
            stats[b].extend(res["turns"])
            totals[b] += res["total"]
            if len(res["actions"]) > 0:
                all_obs.append(res["obs"])
                all_masks.append(res["masks"])
                all_acts.append(res["actions"])
            if done_n % 4 == 0 or done_n == len(tasks):
                n_steps = sum(len(a) for a in all_acts)
                print(
                    f"  [Collect {done_n}/{len(tasks)}] steps={n_steps:,} | "
                    f"farm={len(stats['farming'])}/{totals['farming']} "
                    f"(avgT={np.mean(stats['farming']) if stats['farming'] else 0:.1f}) | "
                    f"norm={len(stats['normal'])}/{totals['normal']} "
                    f"(avgT={np.mean(stats['normal']) if stats['normal'] else 0:.1f}) | "
                    f"boss={len(stats['boss'])}/{totals['boss']} ({time.perf_counter() - t0:.0f}s)",
                    flush=True,
                )

    out_path.parent.mkdir(parents=True, exist_ok=True)
    X = np.concatenate(all_obs, axis=0)
    M = np.concatenate(all_masks, axis=0)
    Y = np.concatenate(all_acts, axis=0)
    np.savez_compressed(out_path, obs=X, masks=M, actions=Y)
    print(f"[Saved] {out_path} ({len(Y):,} steps in {time.perf_counter() - t0:.0f}s)")
    return out_path


def distill(
    demo_paths: list[Path],
    base_zip: Path = Path("models/fgo_sim_token_v1_best.zip"),
    save_zip: Path = Path("models/experiments/laplace_token_v2_speed.zip"),
    save_onnx: Path = Path("models/experiments/laplace_token_v2_speed.onnx"),
    *,
    epochs: int = 16,
    batch_size: int = 256,
    lr: float = 1.5e-4,
    kl_coef: float = 0.20,
    obs_noise: float = 0.10,
    device: str = "auto",
) -> None:
    from sb3_contrib import MaskablePPO
    import laplace.token_policy  # noqa: F401
    from laplace.export_onnx import export_model

    if device == "auto":
        device = "cuda" if torch.cuda.is_available() else "cpu"

    xs, ms, ys = [], [], []
    for p in demo_paths:
        if p.exists():
            with np.load(p) as d:
                xs.append(d["obs"].astype(np.float32))
                ms.append(d["masks"].astype(np.float32))
                ys.append(d["actions"].astype(np.int64))
    X = torch.from_numpy(np.concatenate(xs, axis=0)).to(device)
    M = np.concatenate(ms, axis=0)
    Y = torch.from_numpy(np.concatenate(ys, axis=0)).to(device)
    print(f"[Distill] device={device} | total_steps={len(Y):,} | epochs={epochs} | lr={lr} | kl={kl_coef}")

    model = MaskablePPO.load(str(base_zip), device=device)
    policy = model.policy
    policy.eval()

    # Compute teacher/base logits in batches to stay light on VRAM
    base_logits_list = []
    with torch.inference_mode():
        for s in range(0, len(Y), 512):
            e = min(len(Y), s + 512)
            dist = policy.get_distribution(X[s:e], action_masks=M[s:e])
            base_logits_list.append(dist.distribution.logits.detach().clone())
    base_logits = torch.cat(base_logits_list, dim=0)

    opt = torch.optim.AdamW(policy.parameters(), lr=lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs)
    n = len(Y)

    for ep in range(1, epochs + 1):
        policy.train()
        perm = torch.randperm(n, device=device)
        tot_ce = tot_kl = 0.0
        nb = 0
        for s in range(0, n, batch_size):
            idx = perm[s : s + batch_size]
            idx_cpu = idx.cpu().numpy()
            xb = X[idx]
            # Simulate real-app partial observability (SimpleBuffTracker misses some enemy/NP buffs)
            if obs_noise > 0.0:
                drop = (torch.rand_like(xb) < obs_noise * 0.15)
                xb = xb.masked_fill(drop, 0.0)
            dist = policy.get_distribution(xb, action_masks=M[idx_cpu])
            logits = dist.distribution.logits
            ce = nnf.cross_entropy(logits, Y[idx])
            p_base = nnf.softmax(base_logits[idx], dim=-1)
            log_p_new = nnf.log_softmax(logits, dim=-1)
            log_p_base = nnf.log_softmax(base_logits[idx], dim=-1)
            kl = (p_base * (log_p_base - log_p_new)).sum(dim=-1).mean()
            loss = ce + kl_coef * kl
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(policy.parameters(), 0.5)
            opt.step()
            tot_ce += float(ce.item())
            tot_kl += float(kl.item())
            nb += 1
        sched.step()
        if ep == 1 or ep % 4 == 0 or ep == epochs:
            policy.eval()
            correct = 0
            with torch.inference_mode():
                for s in range(0, n, 512):
                    e = min(n, s + 512)
                    pred = policy.get_distribution(X[s:e], action_masks=M[s:e]).distribution.logits.argmax(dim=-1)
                    correct += int((pred == Y[s:e]).sum().item())
            print(f"  [Epoch {ep:2d}/{epochs}] ce={tot_ce/nb:.4f} | kl={tot_kl/nb:.4f} | acc={correct/n:.1%}", flush=True)

    save_zip.parent.mkdir(parents=True, exist_ok=True)
    model.save(str(save_zip))
    export_model(str(save_zip), str(save_onnx))
    print(f"[Exported] {save_zip} & {save_onnx}")


def benchmark(
    v1_onnx: Path = Path("models/fgo_sim_token_v1_best.onnx"),
    v2_onnx: Path = Path("models/experiments/laplace_token_v2_speed.onnx"),
    n_eps: int = 40,
) -> None:
    print("\n=== Speed & Turn-Count Head-to-Head ===")
    for name, path in (("token_v1 (prod)", v1_onnx), ("token_v2_speed", v2_onnx)):
        runner = PolicyRunner(str(path))
        for mode, kw in (
            ("3wave_unseen", dict(pool_mode="atlas_na_unseen", rich_obs=True)),
            ("farming_3wave", dict(pool_mode="atlas_na_unseen", rich_obs=True, farming_prob=1.0, ce_prob=0.8)),
            ("newbie_story", dict(pool_mode="atlas_na_unseen", rich_obs=True, newbie_prob=1.0)),
        ):
            turns, wins = [], []
            for ep in range(n_eps):
                env = FGOSimEnv(enable_logging=False, **kw)
                obs, _ = env.reset(seed=5000 + ep)
                done = False
                while not done:
                    mask = env.action_masks()
                    act = int(runner.best_actions(obs[None], mask[None])[0])
                    obs, _, term, trunc, info = env.step(act)
                    done = term or trunc
                turns.append(env.eng.turn)
                wins.append(int(info["win"]))
            print(
                f"  {name:<16} | {mode:<14} | win={np.mean(wins)*100:5.1f}% | "
                f"avg_turn={np.mean(turns):4.2f} (p90={np.percentile(turns, 90):4.1f}, max={max(turns):2d})",
                flush=True,
            )

    from laplace.boss_distill import benchmark_distilled
    benchmark_distilled(v1_onnx=v1_onnx, v2_onnx=v2_onnx, episodes=5, seed=4000)


def main() -> None:
    parser = argparse.ArgumentParser(description="Laplace Speed-Clear + Boss DAgger Distillation")
    parser.add_argument("--farming-eps", type=int, default=80)
    parser.add_argument("--normal-eps", type=int, default=80)
    parser.add_argument("--boss-eps", type=int, default=36)
    parser.add_argument("--workers", type=int, default=max(1, min(6, (os.cpu_count() or 4) // 2)))
    parser.add_argument("--demo-path", type=Path, default=Path("data/speed_boss_dagger_v2.npz"))
    parser.add_argument("--extra-demo", type=Path, default=Path("data/boss_dagger_v2.npz"))
    parser.add_argument("--skip-collect", action="store_true")
    parser.add_argument("--bench-only", action="store_true")
    parser.add_argument("--epochs", type=int, default=16)
    parser.add_argument("--kl", type=float, default=0.20)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    parser.add_argument("--skill-weight", type=float, default=0.003)
    parser.add_argument("--obs-noise", type=float, default=0.10)
    parser.add_argument("--device", type=str, default="auto")
    parser.add_argument("--save-zip", type=Path, default=Path("models/experiments/laplace_token_v2_speed.zip"))
    parser.add_argument("--save-onnx", type=Path, default=Path("models/experiments/laplace_token_v2_speed.onnx"))
    args = parser.parse_args()

    if not args.bench_only:
        if not args.skip_collect:
            collect_demos(
                farming_eps=args.farming_eps,
                normal_eps=args.normal_eps,
                boss_eps=args.boss_eps,
                skill_weight=args.skill_weight,
                out_path=args.demo_path,
                workers=args.workers,
            )
        demos = [args.demo_path]
        if args.extra_demo and args.extra_demo.exists():
            demos.append(args.extra_demo)
        distill(
            demos,
            save_zip=args.save_zip,
            save_onnx=args.save_onnx,
            epochs=args.epochs,
            lr=args.lr,
            kl_coef=args.kl,
            obs_noise=args.obs_noise,
            device=args.device,
        )
    benchmark(v2_onnx=args.save_onnx)


if __name__ == "__main__":
    main()
