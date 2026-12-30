"""Teaches the nets what laplace/teacher.py found out, and lets them play.

    python -m laplace.train_chaldeas special --hours 4        # checkpoints into data/chaldeas_models/special.pt (not in git)
    python -m laplace.train_chaldeas special --sheba          # only how the battle will end, without the cards of the hand
    python -m laplace.train_chaldeas special --play           # held-out battles against the rule, each with the same start

It takes in new shards of the teacher while it runs.
"""
from __future__ import annotations

import argparse
import json
import time
from collections import OrderedDict
from pathlib import Path

import numpy as np
import torch
from torch import Tensor
from torch.nn import functional as F

from . import rule
from .battles import Battles, Sampler
from .chaldeas_net import Encoder, Net, load, masked, save, to_tensors
from .stages import Pool
from .teacher import FOLDER

MODELS = FOLDER.parent / "chaldeas_models"
BATCH, RATE = 512, 4e-4
# Candidate-masked ListNet: sharper shrink/temperature over ONLY the tested candidates
SHRINK, SHARPNESS = 2.0, 0.025
PASSES = 12
KEPT_SHARDS = 200  # in memory (~102k states rolling window)


def read(file: Path, encoder: Encoder) -> dict[str, np.ndarray]:
    with np.load(file) as f:
        d = {k: f[k] for k in f.files}
    d["mask"] = np.unpackbits(d["mask"], axis=1, count=457).astype(bool)
    x = encoder.arrays(d["obs"], d["codes"], d["later"])
    x = {f"x_{k}": v.astype(np.float16 if v.dtype.kind == "f" else np.bool_ if v.dtype.kind == "b" else np.int32) for k, v in x.items()}
    return x | {k: d[k] for k in ("mask", "actions", "q", "tries", "win", "score", "level", "boss", "quest") if k in d}


def targets(d: dict[str, np.ndarray]) -> tuple[np.ndarray, np.ndarray]:
    """Return (cand_goal (n, K), weight (n,)) over ONLY the tested candidate actions (no false 0s on untested actions)."""
    there = d["actions"] >= 0
    mean = (d["q"] * there).sum(1, keepdims=True) / np.maximum(there.sum(1, keepdims=True), 1)
    sure = (d["q"] - mean) * d["tries"] / (d["tries"] + SHRINK) / SHARPNESS
    sure = np.where(there, sure, -np.inf)
    sure = sure - np.where(there, sure, -np.inf).max(1, keepdims=True)
    p = np.exp(sure)
    p = np.where(there, p, 0.0)
    cand_goal = (p / np.maximum(p.sum(1, keepdims=True), 1e-8)).astype(np.float32)
    spread = np.where(there, d["q"], -1.0).max(1) - np.where(there, d["q"], 2.0).min(1)
    weight = np.clip(spread / 0.05, 0.25, 1.0).astype(np.float32)
    return cand_goal, weight


def losses(
    net: Net, x: dict[str, Tensor], mask: Tensor, actions: Tensor, cand_goal: Tensor, p_weight: Tensor,
    win: Tensor, score: Tensor, *, joint: bool = False,
) -> tuple[Tensor, Tensor]:
    """(of the actions, of the value). Policy loss is candidate-masked ListNet over ONLY tested actions."""
    if joint:
        logits, _ = net(x)
        value = net.judge(x, no_hand=True)
    elif net.sees_hand:
        logits, value = net(x)
    else:
        logits, value = None, net.judge(x)

    if logits is not None:
        there = actions >= 0
        cand_logits = logits.gather(1, actions.clamp(min=0).long()).masked_fill(~there, -1e9)
        per_row = -(cand_goal * cand_logits.log_softmax(-1)).sum(-1)
        choice = (per_row * p_weight).sum() / p_weight.sum().clamp(min=1.0)
        # Keep unvisited legal logits centered instead of drifting
        reg = 1e-4 * logits[mask].pow(2).mean()
        choice = choice + reg
    else:
        choice = torch.zeros((), device=win.device)
    return choice, F.binary_cross_entropy_with_logits(value[:, 0], win) + 4 * F.mse_loss(value[:, 1], score)


@torch.no_grad()
def check(net: Net, shards: list[dict[str, np.ndarray]], device: str, *, joint: bool = False) -> dict[str, float]:
    """On held-out quests and servants.

    Reports:
      - brier, brier_constant, score_corr
      - within_quest_acc (M2): accuracy distinguishing higher-score states within the same quest
      - pair_acc (M3): pairwise accuracy on candidate actions separated by >= 0.05 score
      - gain, gain_se, gain_possible: score gain over the rule's action
    """
    net.eval()
    parts: dict[str, list[np.ndarray]] = {k: [] for k in ("gain", "best", "win", "p", "score", "guess", "quest")}
    pair_ok = pair_total = 0
    for d in shards:
        for at in range(0, len(d["q"]), 1024):
            b = {k: v[at:at + 1024] for k, v in d.items()}
            x = to_tensors({k[2:]: v for k, v in b.items() if k.startswith("x_")}, device)
            if joint:
                logits, _ = net(x)
                value = net.judge(x, no_hand=True)
            else:
                logits, value = net(x) if net.sees_hand else (None, net.judge(x))
            value = value.cpu().numpy()
            parts["win"].append(b["win"])
            parts["p"].append(1 / (1 + np.exp(-value[:, 0])))
            parts["score"].append(b["score"])
            parts["guess"].append(value[:, 1])
            if "quest" in b:
                parts["quest"].append(b["quest"])
            if logits is not None:
                there = b["actions"] >= 0
                cand_logits = np.where(there, np.take_along_axis(logits.cpu().numpy(), b["actions"].clip(0).astype(np.int64), 1), -np.inf)
                mine = cand_logits.argmax(1)
                parts["gain"].append(b["q"][np.arange(len(mine)), mine] - b["q"][:, 0])
                parts["best"].append(b["q"].max(1, where=there, initial=0) - b["q"][:, 0])
                # M3: pairwise accuracy over candidate pairs with >= 0.05 teacher score gap
                q_diff = b["q"][:, :, None] - b["q"][:, None, :]
                l_diff = cand_logits[:, :, None] - cand_logits[:, None, :]
                valid_pair = there[:, :, None] & there[:, None, :] & (q_diff >= 0.05)
                pair_ok += int((valid_pair & (l_diff > 0)).sum())
                pair_total += int(valid_pair.sum())
    net.train()
    c = {k: np.concatenate(v) for k, v in parts.items() if v}
    out = {"brier": float(np.mean((c["p"] - c["win"]) ** 2)), "brier_constant": float(c["win"].var()),
           "score_corr": float(np.corrcoef(c["score"], c["guess"])[0, 1])}
    # M2: within-quest pairwise ranking accuracy (controls for quest difficulty)
    if "quest" in c:
        wq_ok = wq_tot = 0
        for qid in np.unique(c["quest"]):
            idx = np.flatnonzero(c["quest"] == qid)
            if len(idx) < 2:
                continue
            sc, gu = c["score"][idx], c["guess"][idx]
            diff = sc[:, None] - sc[None, :]
            gdiff = gu[:, None] - gu[None, :]
            mask_p = diff >= 0.15
            wq_ok += int((mask_p & (gdiff > 0)).sum())
            wq_tot += int(mask_p.sum())
        if wq_tot:
            out["within_q_acc"] = wq_ok / wq_tot
    if "gain" in c:
        out |= {"gain": float(c["gain"].mean()), "gain_se": float(c["gain"].std() / len(c["gain"]) ** 0.5), "gain_possible": float(c["best"].mean())}
        if pair_total:
            out["pair_acc"] = pair_ok / pair_total
    return out


@torch.no_grad()
def play(net: Net | None, encoder: Encoder, battles: int, device: str, seed: int = 7, threads: int = 4) -> np.ndarray:
    """(battles, 4): won, score, whether it was a boss, turns. The same seed gives the same battles; without a net the rule plays."""
    env = Battles(Sampler(Pool.load(), held_out=True), battles, seed=seed, threads=threads)
    rng, out = np.random.default_rng(seed), np.full((battles, 4), np.nan)
    while np.isnan(out[:, 0]).any():
        if net is None:
            actions = rule.act(env.obs, env.mask, rng)
        else:
            actions = np.zeros(battles, np.int64)
            open_ = np.flatnonzero(np.isnan(out[:, 0]))
            actions[:] = env.mask.argmax(1)  # those that are done only fill the batch
            for part in np.array_split(open_, max(len(open_) // 512, 1)):
                logits, _ = net(encoder(env.obs[part], env.codes[part], env.later[part], device))
                actions[part] = masked(logits, torch.as_tensor(env.mask[part] > 0, device=device)).argmax(1).cpu().numpy()
        for e in env.step(actions):
            if np.isnan(out[e.index, 0]):
                out[e.index] = e.won, e.score, e.start.stage.boss, e.turns
    return out


_RULE_EVAL_CACHE: dict[tuple[int, int], np.ndarray] = {}


def compare(net: Net, encoder: Encoder, battles: int, device: str, threads: int = 4, seed: int = 7) -> str:
    mine = play(net, encoder, battles, device, seed=seed, threads=threads)
    key = (battles, seed)
    if key not in _RULE_EVAL_CACHE:
        _RULE_EVAL_CACHE[key] = play(None, encoder, battles, device, seed=seed, threads=threads)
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


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("kind", choices=("basic", "special"))
    parser.add_argument("--sheba", action="store_true")
    parser.add_argument("--joint", action="store_true", help="train ONE shared model: Laplace (hand ON) + Sheba (hand OFF)")
    parser.add_argument("--play", action="store_true")
    parser.add_argument("--fresh", action="store_true", help="ignore any existing checkpoint and start from scratch")
    parser.add_argument("--hours", type=float, default=1.0)
    parser.add_argument("--steps", type=int, default=10**9, help="to compare the two kinds after the same number of steps")
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--battles", type=int, default=1024)
    parser.add_argument("--check-minutes", type=float, default=10)
    parser.add_argument("--device", default="mps" if torch.backends.mps.is_available() else "cpu")
    args = parser.parse_args()
    encoder, device = Encoder(), args.device
    suffix = "_joint" if args.joint else ("_sheba" if args.sheba else "")
    path = MODELS / f"{args.kind}{suffix}{args.seed or ''}.pt"
    if args.play:
        print(compare(load(path, encoder, device), encoder, args.battles, device))
        return
    torch.manual_seed(args.seed)
    rng = np.random.default_rng(args.seed)
    net = Net(encoder, args.kind == "special", not args.sheba).to(device)
    if path.exists() and not args.fresh:
        net.load_state_dict(torch.load(path, map_location=device, weights_only=True)["state"])
        print("goes on with", path, flush=True)
    net.train()
    optimizer = torch.optim.AdamW(net.parameters(), RATE, weight_decay=0.01)
    shards: OrderedDict[Path, dict[str, np.ndarray]] = OrderedDict()
    test = [read(f, encoder) for f in sorted((FOLDER / "test").glob("*[0-9].npz"))]
    def log(msg: str) -> None:
        print(msg, flush=True)
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with log_path.open("a", encoding="utf-8") as lf:
            lf.write(msg + "\n")

    log_path = MODELS / f"{args.kind}{suffix}{args.seed or ''}.log"
    metrics_path = MODELS / f"{args.kind}{suffix}{args.seed or ''}.metrics.jsonl"
    if args.fresh and metrics_path.exists():
        metrics_path.unlink()
    mode_label = "JOINT (Laplace + Hand-Blind Sheba)" if args.joint else ("SHEBA (Value-only, no hand)" if args.sheba else "LAPLACE (Policy+Value)")
    log(f"\n{'=' * 78}")
    log(f"  [{mode_label}] kind={args.kind} | device={device} | target_steps={args.steps} | seed={args.seed}")
    log(f"  model={path.name} | log={log_path}")
    log(f"{'=' * 78}")
    log(f"{'Time':>6s} | {'Step':>5s} | {'Shards':>6s} | {'Loss(P/V)':>13s} | {'Brier':>6s} | {'Corr':>6s} | {'M2(WQ)':>6s} | {'M3(Pair)':>8s} | {'Gain':>13s} | {'Best'}")
    log("-" * 105)
    begin = checked = time.time()
    steps, sums = 0, np.zeros(2)
    best = -np.inf
    while time.time() - begin < args.hours * 3600 and steps < args.steps:
        for f in sorted((FOLDER / "train").glob("*[0-9].npz"))[-KEPT_SHARDS:]:
            if f not in shards:
                shards[f] = read(f, encoder)
                shards[f]["cand_goal"], shards[f]["p_weight"] = targets(shards[f])
        while len(shards) > KEPT_SHARDS:
            shards.popitem(last=False)
        # Wait until at least 4 shards exist; in streaming mode, keep fresh-data pass ratio under PASSES
        if not shards or (args.steps == 10**9 and (steps + 50) * BATCH > PASSES * sum(len(d["q"]) for d in shards.values())):
            time.sleep(5)
            continue
        every = list(shards.values())
        for _ in range(50):
            picks = [every[i] for i in rng.integers(len(every), size=8)]
            rows = [rng.integers(len(d["q"]), size=BATCH // 8) for d in picks]
            b = {k: np.concatenate([d[k][r] for d, r in zip(picks, rows, strict=True)]) for k in picks[0]}
            x = to_tensors({k[2:]: v for k, v in b.items() if k.startswith("x_")}, device)
            t = lambda k: torch.as_tensor(b[k], device=device, dtype=torch.float32)  # noqa: E731, B023
            choice, value = losses(
                net, x, torch.as_tensor(b["mask"], device=device),
                torch.as_tensor(b["actions"], device=device),
                t("cand_goal"), t("p_weight"), t("win"), t("score"), joint=args.joint,
            )
            optimizer.zero_grad()
            (choice + value).backward()
            torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
            for group in optimizer.param_groups:
                if steps < 200:
                    lr = RATE * (steps + 1) / 200
                elif args.steps < 10**9:
                    prog = min(max((steps - 200) / max(args.steps - 200, 1), 0.0), 1.0)
                    lr = RATE * (0.05 + 0.95 * 0.5 * (1.0 + np.cos(np.pi * prog)))
                else:
                    lr = RATE
                group["lr"] = lr
            optimizer.step()
            sums += [choice.item(), value.item()]
            steps += 1
        if time.time() - checked > args.check_minutes * 60 or steps in (50, args.steps) or steps % 100 == 0:
            checked = time.time()
            result = check(net, test, device, joint=args.joint)
            good = result.get("gain", 0) * 10 - result["brier"]
            mark = ""
            if good > best:
                best = good
                save(path, net, steps=steps, **result)
                mark = "*NEW*"
            lp, lv = sums / 50
            wq = f"{result['within_q_acc']*100:5.1f}%" if "within_q_acc" in result else "   -  "
            pa = f"{result['pair_acc']*100:6.1f}%" if "pair_acc" in result else "    -   "
            gn = f"{result['gain']:+.4f}/{result['gain_possible']:.3f}" if "gain" in result else "      -      "
            log(f"{(checked - begin) / 60:5.1f}m | {steps:5d} | {len(shards):6d} | {lp:6.3f}/{lv:6.3f} | "
                f"{result['brier']:6.4f} | {result['score_corr']:6.3f} | {wq} | {pa:>8s} | {gn:>13s} | {mark}")
            rec = {
                "ts": time.time(),
                "elapsed_min": round((checked - begin) / 60, 2),
                "step": steps,
                "target_steps": args.steps if args.steps < 10**9 else None,
                "shards": len(shards),
                "loss_p": float(lp),
                "loss_v": float(lv),
                "lr": float(optimizer.param_groups[0]["lr"]),
                "best": float(best),
                "is_best": bool(mark),
                **result,
            }
            with metrics_path.open("a", encoding="utf-8") as mf:
                mf.write(json.dumps(rec) + "\n")
        sums[:] = 0
    log(f"{'=' * 78}")
    log(f"  Done! best_score={best:.4f} | saved={path}")
    if not args.sheba:
        summary = compare(load(path, encoder, device), encoder, args.battles, device)
        log(f"  [ARENA vs RULE] {summary}")
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps({"ts": time.time(), "step": steps, "arena": summary, "done": True}) + "\n")
    else:
        with metrics_path.open("a", encoding="utf-8") as mf:
            mf.write(json.dumps({"ts": time.time(), "step": steps, "done": True}) + "\n")


if __name__ == "__main__":
    main()
