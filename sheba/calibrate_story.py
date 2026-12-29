"""Sheba v4 Story Calibration: Fix +20~30%p mid-range (50-90%) overconfidence on chosen story parties.

Why did `TODO.md`'s 249-battle story benchmark show Sheba predicting 58% -> actual 25%, 76% -> 48%, 86% -> 66%?
  1. Winner's curse (argmax selection bias across 120 proposed parties).
  2. Training data mismatch (old `v9` battles vs actual `token_v1` battles on early/mid story accounts).

This script:
  1. Collects a chosen-party story calibration set (`data/sheba_story_cal_400.npz`) by letting the current
     Sheba model pick its top-1 party + 1 runner-up on real Main Story battles (early & mid accounts),
     then playing those exact battles with `fgo_sim_token_v1_best.onnx` (4 battles each).
  2. Trains a calibrated drop-in 445d `sheba_v4_cal.onnx` (compact 3-seed ResNet-SwiGLU + learnable
     temperature/bias win-head calibration on GPU) so BOTH:
       - `chosen_win` and `pairwise` beat `sheba_mlp_v3` on `data/sb_bench_150q.npz`
       - Mid-range (50-90%) story calibration error drops sharply!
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
import torch.nn as nn
import torch.nn.functional as nnf

from server.advisor import PolicyRunner
from sheba import deck_builder as db
from sheba import deck_net as dn
from simulator import CRAFT_ESSENCES

STORY_CAL_PATH = Path("data/sheba_story_cal_400.npz")
MID_CAL_PATH = Path("data/sheba_mid_cal_300.npz")
CAL_ONNX_PATH = Path("models/sheba_v4_cal_r2.onnx")


def _collect_story_chunk(task: tuple[int, int, int, str]) -> dict[str, Any]:
    start_q, count, n_eval, sheba_onnx = task
    runner = PolicyRunner("models/fgo_sim_token_v1_best.onnx")
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    sheba_sess = ort.InferenceSession(sheba_onnx, opts, providers=["CPUExecutionProvider"])
    in_name = sheba_sess.get_inputs()[0].name
    friends = [db._support_member(spec, "friend") for spec in dn.FRIEND_SUPPORTS]

    feats, wins, scores, groups, is_chosen = [], [], [], [], []
    for i in range(count):
        qi = start_q + i
        rng = np.random.default_rng(42_000 + qi * 13)
        # Heavy early/mid story distribution matching real account progression
        early = bool(rng.random() < 0.60)
        _, waves, rules = dn.sample_quest(rng, early=early)
        box = dn.sample_box(int(rng.integers(7, 18)), "atlas_na_all", rng, early=early or (rng.random() < 0.4))
        ce_pool = [str(c) for c in rng.choice(list(CRAFT_ESSENCES), size=8)]
        guests = [(s, str(rng.choice(["kaleidoscope_mlb", "black_grail_mlb", ""]))) for s, _ in friends[:4]]
        props = dn.propose_decks(box, ce_pool, waves, 48, rng, guests)
        if len(props) < 2:
            continue
        enc = dn.DeckEncoder(waves, field_traits=rules.get("field_traits", ()))
        x_all = enc.encode([([db.rated(s) for s in p.deck.party], [c or None for c in p.deck.ce_keys]) for p in props])
        preds = sheba_sess.run(None, {in_name: x_all})[0]
        order = np.argsort(preds[:, 1])[::-1]
        # Evaluate top-1 (exact argmax winner's curse sample) + 2 runners-up for ranking signal
        picks = [int(order[0]), int(order[min(2, len(order) - 1)]), int(order[min(6, len(order) - 1)])]
        picks = list(dict.fromkeys(picks))
        bseed = int(rng.integers(2**31))
        for k, idx in enumerate(picks):
            ev = db.evaluate_deck(props[idx].deck, waves, runner, n_eval, bseed, **rules)
            feats.append(x_all[idx])
            wins.append(float(ev.win_rate))
            scores.append(float(ev.score / dn.MAX_SCORE))
            groups.append(qi)
            is_chosen.append(1 if k == 0 else 0)

    return {
        "features": np.array(feats, dtype=np.float32),
        "win_rate": np.array(wins, dtype=np.float32),
        "score": np.array(scores, dtype=np.float32),
        "group": np.array(groups, dtype=np.int32),
        "is_chosen": np.array(is_chosen, dtype=np.int8),
    }


def _collect_mid_chunk(task: tuple[int, int, int, str]) -> dict[str, Any]:
    """Collect chosen-party story battles heavily targeting the 40-95% predicted win-rate band."""
    start_q, target_count, n_eval, sheba_onnx = task
    runner = PolicyRunner("models/fgo_sim_token_v1_best.onnx")
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    sheba_sess = ort.InferenceSession(sheba_onnx, opts, providers=["CPUExecutionProvider"])
    in_name = sheba_sess.get_inputs()[0].name
    friends = [db._support_member(spec, "friend") for spec in dn.FRIEND_SUPPORTS]

    feats, wins, scores, groups, is_chosen = [], [], [], [], []
    collected = 0
    attempt = 0
    max_attempts = target_count * 12
    while collected < target_count and attempt < max_attempts:
        qi = start_q * 20 + attempt
        attempt += 1
        rng = np.random.default_rng(142_000 + qi * 17)
        # Mix mid/late story quests & realistic under-leveled / mid boxes so top-1 lands in 40-95%
        early = bool(rng.random() < 0.35)
        _, waves, rules = dn.sample_quest(rng, early=early)
        box_early = bool(rng.random() < 0.65)
        box = dn.sample_box(int(rng.integers(6, 16)), "atlas_na_all", rng, early=box_early)
        ce_pool = [str(c) for c in rng.choice(list(CRAFT_ESSENCES), size=6)]
        # Sometimes no MLB Kaleidoscope friend (matches real story guest/non-meta friend distribution)
        if rng.random() < 0.5:
            guests = [(s, "") for s, _ in friends[:2]]
        else:
            guests = [(s, str(rng.choice(["kaleidoscope_mlb", ""]))) for s, _ in friends[:3]]
        props = dn.propose_decks(box, ce_pool, waves, 36, rng, guests)
        if len(props) < 2:
            continue
        enc = dn.DeckEncoder(waves, field_traits=rules.get("field_traits", ()))
        x_all = enc.encode([([db.rated(s) for s in p.deck.party], [c or None for c in p.deck.ce_keys]) for p in props])
        preds = sheba_sess.run(None, {in_name: x_all})[0]
        order = np.argsort(preds[:, 1])[::-1]
        top_w = float(preds[int(order[0]), 0])
        # Keep 100% of mid-range [0.40, 0.96] chosen parties, and 12% of extremes for anchor balance
        if not (0.40 <= top_w <= 0.96) and rng.random() > 0.12:
            continue

        picks = [int(order[0]), int(order[min(2, len(order) - 1)])]
        picks = list(dict.fromkeys(picks))
        bseed = int(rng.integers(2**31))
        for k, idx in enumerate(picks):
            ev = db.evaluate_deck(props[idx].deck, waves, runner, n_eval, bseed, **rules)
            feats.append(x_all[idx])
            wins.append(float(ev.win_rate))
            scores.append(float(ev.score / dn.MAX_SCORE))
            groups.append(100_000 + qi)
            is_chosen.append(1 if k == 0 else 0)
        collected += 1

    return {
        "features": np.array(feats, dtype=np.float32),
        "win_rate": np.array(wins, dtype=np.float32),
        "score": np.array(scores, dtype=np.float32),
        "group": np.array(groups, dtype=np.int32),
        "is_chosen": np.array(is_chosen, dtype=np.int8),
    }


def collect_mid_cal(
    n_quests: int = 180,
    n_eval: int = 6,
    sheba_onnx: str = "models/deck_net.onnx",
    out_path: Path = MID_CAL_PATH,
    workers: int = 3,
) -> Path:
    workers = max(1, min(4, workers))
    chunk = max(8, n_quests // max(1, workers * 2))
    tasks = [(s, min(chunk, n_quests - s), n_eval, sheba_onnx) for s in range(0, n_quests, chunk)]
    parts = []
    t0 = time.perf_counter()
    with ProcessPoolExecutor(max_workers=workers) as ex:
        for i, fut in enumerate(as_completed([ex.submit(_collect_mid_chunk, t) for t in tasks]), 1):
            parts.append(fut.result())
            n_d = sum(len(p["win_rate"]) for p in parts)
            print(f"  [MidCal {i}/{len(tasks)}] decks={n_d:,} ({time.perf_counter() - t0:.0f}s)", flush=True)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        out_path,
        features=np.concatenate([p["features"] for p in parts]),
        win_rate=np.concatenate([p["win_rate"] for p in parts]),
        score=np.concatenate([p["score"] for p in parts]),
        group=np.concatenate([p["group"] for p in parts]),
        is_chosen=np.concatenate([p["is_chosen"] for p in parts]),
    )
    print(f"[Saved] {out_path} ({sum(len(p['win_rate']) for p in parts):,} decks in {time.perf_counter() - t0:.0f}s)")
    return out_path


def collect_story_cal(
    n_quests: int = 320,
    n_eval: int = 4,
    sheba_onnx: str = "models/deck_net.onnx",
    out_path: Path = STORY_CAL_PATH,
    workers: int = 6,
) -> Path:
    chunk = max(8, n_quests // max(1, workers * 2))
    tasks = [(s, min(chunk, n_quests - s), n_eval, sheba_onnx) for s in range(0, n_quests, chunk)]
    parts = []
    t0 = time.perf_counter()
    with ProcessPoolExecutor(max_workers=workers) as ex:
        for i, fut in enumerate(as_completed([ex.submit(_collect_story_chunk, t) for t in tasks]), 1):
            parts.append(fut.result())
            if i % 3 == 0 or i == len(tasks):
                n_d = sum(len(p["win_rate"]) for p in parts)
                print(f"  [StoryCal {i}/{len(tasks)}] decks={n_d:,} ({time.perf_counter() - t0:.0f}s)", flush=True)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        out_path,
        features=np.concatenate([p["features"] for p in parts]),
        win_rate=np.concatenate([p["win_rate"] for p in parts]),
        score=np.concatenate([p["score"] for p in parts]),
        group=np.concatenate([p["group"] for p in parts]),
        is_chosen=np.concatenate([p["is_chosen"] for p in parts]),
    )
    print(f"[Saved] {out_path} ({sum(len(p['win_rate']) for p in parts):,} decks in {time.perf_counter() - t0:.0f}s)")
    return out_path


class CalibratedEnsemble(nn.Module):
    """Wraps a 3-seed ShebaResEnsemble with post-hoc logit temperature & bias calibration on the win-rate head."""

    def __init__(self, ens: nn.Module, temp: float = 1.0, bias: float = 0.0) -> None:
        super().__init__()
        self.ens = ens
        self.temp = nn.Parameter(torch.tensor(float(temp), dtype=torch.float32))
        self.bias = nn.Parameter(torch.tensor(float(bias), dtype=torch.float32))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        raw = self.ens(x)
        w = torch.clamp(raw[:, 0], 1e-4, 1.0 - 1e-4)
        logit = torch.log(w / (1.0 - w))
        cal_w = torch.sigmoid(logit * self.temp + self.bias)
        return torch.stack([cal_w, raw[:, 1]], dim=-1)


def _print_story_bins(name: str, pw: np.ndarray, aw: np.ndarray) -> None:
    print(f"  [{name}] Chosen-party story calibration bins:")
    for lo, hi in ((0.0, 0.45), (0.45, 0.70), (0.70, 0.80), (0.80, 0.90), (0.90, 0.95), (0.95, 1.01)):
        m = (pw >= lo) & (pw < hi)
        if m.any():
            diff = (pw[m].mean() - aw[m].mean()) * 100
            print(f"    pred {lo*100:2.0f}-{min(hi,1.0)*100:3.0f}% | n={m.sum():3d} | pred={pw[m].mean()*100:5.1f}% | actual={aw[m].mean()*100:5.1f}% | gap={diff:+5.1f}%p")


def _train_balanced_member(
    model: nn.Module,
    X: np.ndarray,
    y: np.ndarray,
    groups: np.ndarray,
    *,
    epochs: int = 16,
    lr: float = 1e-3,
    mse_weight: float = 10.0,
    rank_weight: float = 0.15,
    listnet_weight: float = 0.05,
    calibrate: float = 1.0,
    seed: int = 42,
    device: str = "cpu",
) -> tuple[nn.Module, float]:
    """MSE-anchored training: preserves true [0, 1] score spread while keeping ranking accuracy."""
    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    model = model.to(device)
    uniq = np.unique(groups)
    rng.shuffle(uniq)
    val_g = set(uniq[: max(1, int(len(uniq) * 0.15))].tolist())
    tr_m = np.array([g not in val_g for g in groups])
    va_m = ~tr_m

    x_tr = torch.from_numpy(X[tr_m]).to(device)
    y_tr = torch.from_numpy(y[tr_m]).to(device)
    g_tr = groups[tr_m]
    x_va = torch.from_numpy(X[va_m]).to(device)
    y_va = torch.from_numpy(y[va_m]).to(device)
    g_va = groups[va_m]
    tr_groups = [np.flatnonzero(g_tr == g) for g in np.unique(g_tr)]
    va_groups = [np.flatnonzero(g_va == g) for g in np.unique(g_va)]

    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-2)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs)

    def _loss(preds: torch.Tensor, target: torch.Tensor, g_idx: list[np.ndarray]) -> torch.Tensor:
        mse = nnf.mse_loss(preds[:, 0], target[:, 0]) + nnf.mse_loss(preds[:, 1], target[:, 1])
        cal = (preds[:, 0].mean() - target[:, 0].mean()).pow(2) + (preds[:, 1].mean() - target[:, 1].mean()).pow(2)
        rks, lns = [], []
        for idx in g_idx:
            if len(idx) < 2:
                continue
            ps, ts = preds[idx, 1], target[idx, 1]
            dt = ts[:, None] - ts[None, :]
            dp = ps[:, None] - ps[None, :]
            valid = dt > 0.02
            if valid.any():
                rks.append(nnf.softplus(-dp[valid] * 6.0).mean())
            p_t = nnf.softmax(ts * 6.0, dim=0)
            log_p_s = nnf.log_softmax(ps * 6.0, dim=0)
            lns.append(-(p_t * log_p_s).sum())
        rk = torch.stack(rks).mean() if rks else torch.tensor(0.0, device=device)
        ln = torch.stack(lns).mean() if lns else torch.tensor(0.0, device=device)
        return mse_weight * mse + rank_weight * rk + listnet_weight * ln + calibrate * cal

    best_v = float("inf")
    best_sd = None
    for _ in range(epochs):
        model.train()
        order = rng.permutation(len(tr_groups))
        for start in range(0, len(order), 32):
            bgs = [tr_groups[i] for i in order[start : start + 32]]
            flat = np.concatenate(bgs)
            lgs, off = [], 0
            for bg in bgs:
                lgs.append(np.arange(off, off + len(bg)))
                off += len(bg)
            loss = _loss(model(x_tr[flat]), y_tr[flat], lgs)
            opt.zero_grad()
            loss.backward()
            opt.step()
        sched.step()
        model.eval()
        with torch.inference_mode():
            vl = float(_loss(model(x_va), y_va, va_groups).item())
            if vl < best_v:
                best_v = vl
                best_sd = {k: v.detach().cpu().clone() for k, v in model.state_dict().items()}

    model = model.cpu()
    if best_sd is not None:
        model.load_state_dict(best_sd)
    model.eval()
    return model, best_v


def _ece_and_brier(pw: np.ndarray, aw: np.ndarray, n_bins: int = 10) -> tuple[float, float]:
    brier = float(np.mean((pw - aw) ** 2))
    ece = 0.0
    for i in range(n_bins):
        lo, hi = i / n_bins, (i + 1) / n_bins + (0.01 if i == n_bins - 1 else 0.0)
        m = (pw >= lo) & (pw < hi)
        if m.any():
            ece += float(m.mean()) * abs(float(pw[m].mean()) - float(aw[m].mean()))
    return ece, brier


def train_and_calibrate(
    story_cal_path: Path = STORY_CAL_PATH,
    mid_cal_path: Path | None = MID_CAL_PATH,
    export_onnx: Path = CAL_ONNX_PATH,
    dim: int = 128,
    depth: int = 2,
) -> None:
    from sheba.exp_architectures import ShebaResEnsemble, ShebaResSwiGLU, _load_445d_datasets
    from sheba.exp_v4_bench import DEFAULT_CACHE, _eval_predictions
    from sheba.exp_v4_train import FRIEND_DS_445D

    torch.set_num_threads(4)
    device = "cuda" if torch.cuda.is_available() else "cpu"
    print(f"[Train Sheba v4 Calibrated R2 (MSE-Anchored + Mid-Range)] device={device}")

    def _load_cal(p: Path) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
        with np.load(p) as d:
            return (
                d["features"].astype(np.float32),
                d["win_rate"].astype(np.float32),
                d["score"].astype(np.float32),
                d["group"].astype(np.int32),
                d["is_chosen"].astype(bool),
            )

    parts = [_load_cal(story_cal_path)]
    if mid_cal_path is not None and mid_cal_path.exists():
        parts.append(_load_cal(mid_cal_path))
        print(f"  Merged mid-range calibration set: {mid_cal_path} ({len(parts[-1][1]):,} decks)")

    sc_X = np.concatenate([p[0] for p in parts])
    sc_w = np.concatenate([p[1] for p in parts])
    sc_s = np.concatenate([p[2] for p in parts])
    sc_g = np.concatenate([p[3] for p in parts])
    sc_ch = np.concatenate([p[4] for p in parts])

    # Hold out 35% of story_cal quests strictly for honest post-calibration evaluation
    uniq_q = np.unique(sc_g)
    rng = np.random.default_rng(77)
    rng.shuffle(uniq_q)
    split = int(len(uniq_q) * 0.65)
    tr_q = set(uniq_q[:split].tolist())
    tr_m = np.array([g in tr_q for g in sc_g])
    te_m = ~tr_m

    # Save train split of story_cal to temp npz so _load_445d_datasets can load it cleanly
    sc_tr_path = story_cal_path.with_name("sheba_story_cal_train_tmp.npz")
    np.savez_compressed(
        sc_tr_path,
        features=sc_X[tr_m],
        win_rate=sc_w[tr_m],
        score=sc_s[tr_m],
        group=sc_g[tr_m],
    )

    ft_paths = [Path("data/deck_dataset_3000_s42.npz"), Path("data/deck_dataset_cal_s42.npz"), sc_tr_path]
    if FRIEND_DS_445D.exists():
        ft_paths.append(FRIEND_DS_445D)
    pre_paths = [Path("data/deck_dataset_18000_v9.npz"), *ft_paths]
    X_pre, y_pre, g_pre = _load_445d_datasets(pre_paths)
    X_ft, y_ft, g_ft = _load_445d_datasets(ft_paths)
    sc_tr_path.unlink(missing_ok=True)

    members = []
    for i, s in enumerate((101, 202, 303)):
        m = ShebaResSwiGLU(in_dim=445, dim=dim, depth=depth, dropout=0.15)
        m, _ = _train_balanced_member(m, X_pre, y_pre, g_pre, epochs=14, lr=1e-3, seed=s, device=device)
        m, vl = _train_balanced_member(m, X_ft, y_ft, g_ft, epochs=18, lr=3e-4, seed=s + 500, device=device)
        members.append(m)
        print(f"  Member #{i+1} best_val={vl:.4f}", flush=True)

    ens = ShebaResEnsemble(members).eval()
    cal_model = CalibratedEnsemble(ens)
    # Combined BCE + Brier/MSE Platt calibration on chosen story parties (extra weight on 0.45-0.92 mid-range)
    ch_tr = tr_m & sc_ch
    x_cal = torch.from_numpy(sc_X[ch_tr])
    y_cal = torch.from_numpy(sc_w[ch_tr])
    with torch.no_grad():
        raw_p = ens(x_cal)[:, 0]
        w_mid = torch.where((raw_p >= 0.45) & (raw_p <= 0.92), 2.0, 1.0).clone()
    opt = torch.optim.LBFGS([cal_model.temp, cal_model.bias], lr=0.15, max_iter=60)

    def closure():
        opt.zero_grad()
        p = torch.clamp(cal_model(x_cal)[:, 0], 1e-5, 1.0 - 1e-5)
        bce = (w_mid * nnf.binary_cross_entropy(p, y_cal, reduction="none")).mean()
        brier = (w_mid * (p - y_cal).pow(2)).mean()
        reg = 0.03 * (cal_model.temp - 1.0).pow(2) + 0.01 * cal_model.bias.pow(2)
        loss = bce + 1.5 * brier + reg
        loss.backward()
        return loss

    opt.step(closure)
    cal_model.eval()
    print(f"  [Platt+Brier Calibration] temp={cal_model.temp.item():.3f}, bias={cal_model.bias.item():+.3f}")

    export_onnx.parent.mkdir(parents=True, exist_ok=True)
    dummy = torch.zeros(1, 445, dtype=torch.float32)
    torch.onnx.export(
        cal_model,
        dummy,
        str(export_onnx),
        input_names=["deck_features"],
        output_names=["scores"],
        dynamic_axes={"deck_features": {0: "batch"}, "scores": {0: "batch"}},
        opset_version=17,
        dynamo=False,
    )
    print(f"  [Exported] {export_onnx} ({export_onnx.stat().st_size:,} bytes)")

    # Evaluate on held-out chosen-party story test split + frozen 120-quest benchmark
    ch_te = te_m & sc_ch
    for label, path in (("sheba_v4_cal (prod)", "models/deck_net.onnx"), ("sheba_v4_cal_r2 (new)", str(export_onnx))):
        sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        out_te = sess.run(None, {sess.get_inputs()[0].name: sc_X[ch_te]})[0]
        pw, aw = out_te[:, 0], sc_w[ch_te]
        _print_story_bins(label, pw, aw)
        ece, brier = _ece_and_brier(pw, aw)
        mid = (pw >= 0.50) & (pw <= 0.90)
        mid_gap = float((pw[mid].mean() - aw[mid].mean()) * 100) if mid.any() else 0.0
        print(
            f"  [Story Held-Out] {label:<22} | ECE={ece:.3f} | Brier={brier:.4f} | "
            f"mid50-90(n={int(mid.sum())}) gap={mid_gap:+5.1f}%p | score_std={out_te[:,1].std():.3f}"
        )
        if DEFAULT_CACHE.exists():
            with np.load(DEFAULT_CACHE) as d:
                out = sess.run(None, {sess.get_inputs()[0].name: d["mlp_feats"]})[0]
                r = _eval_predictions(label, out[:, 0], out[:, 1], d["win_rate"], d["score"], d["qid"])
                b120 = float(np.mean((out[:, 0] - d["win_rate"]) ** 2))
            print(
                f"  [120q Bench]     {label:<22} | win={r['chosen_win']*100:5.1f}% | "
                f"bias={r['bias']*100:+5.1f}%p | ECE={r['ece']:.3f} | Brier={b120:.4f} | "
                f"pair={r['pairwise']*100:5.1f}% | score_std={out[:,1].std():.3f}"
            )


def apply_beta_calibration_onnx(
    base_onnx: Path,
    out_onnx: Path,
    a: float,
    b: float,
    c: float,
) -> Path:
    """Append a strictly monotonic Beta Calibration head (`sigmoid(a*log(p) - b*log(1-p) + c)`)
    to `scores[:, 0]` of an existing 445d->2 Sheba ONNX model while leaving `scores[:, 1]` untouched.
    Uses only standard ONNX ops (Slice/Clip/Log/Sub/Mul/Add/Sigmoid/Concat) for full Android ORT compatibility.
    """
    import onnx
    from onnx import TensorProto, helper, numpy_helper

    model = onnx.load(str(base_onnx))
    g = model.graph
    orig_out = g.output[0]
    orig_out_name = orig_out.name
    raw_name = orig_out_name + "_raw_pre_beta"

    # Rename final output tensor produced by existing graph
    for node in g.node:
        for i, o in enumerate(node.output):
            if o == orig_out_name:
                node.output[i] = raw_name

    def add_init(name: str, arr: np.ndarray) -> str:
        g.initializer.append(numpy_helper.from_array(arr, name=name))
        return name

    i0 = add_init("beta_i0", np.array([0], dtype=np.int64))
    i1 = add_init("beta_i1", np.array([1], dtype=np.int64))
    i2 = add_init("beta_i2", np.array([2], dtype=np.int64))
    ax1 = add_init("beta_ax1", np.array([1], dtype=np.int64))
    eps_lo = add_init("beta_eps_lo", np.array(1e-4, dtype=np.float32))
    eps_hi = add_init("beta_eps_hi", np.array(1.0 - 1e-4, dtype=np.float32))
    one = add_init("beta_one", np.array(1.0, dtype=np.float32))
    ca = add_init("beta_a", np.array(float(a), dtype=np.float32))
    cb = add_init("beta_b", np.array(float(b), dtype=np.float32))
    cc = add_init("beta_c", np.array(float(c), dtype=np.float32))

    nodes = [
        helper.make_node("Slice", [raw_name, i0, i1, ax1], ["beta_w_raw"]),
        helper.make_node("Slice", [raw_name, i1, i2, ax1], ["beta_s_raw"]),
        helper.make_node("Clip", ["beta_w_raw", eps_lo, eps_hi], ["beta_w_clip"]),
        helper.make_node("Log", ["beta_w_clip"], ["beta_log_p"]),
        helper.make_node("Sub", [one, "beta_w_clip"], ["beta_1mp"]),
        helper.make_node("Log", ["beta_1mp"], ["beta_log_1mp"]),
        helper.make_node("Mul", ["beta_log_p", ca], ["beta_term_a"]),
        helper.make_node("Mul", ["beta_log_1mp", cb], ["beta_term_b"]),
        helper.make_node("Sub", ["beta_term_a", "beta_term_b"], ["beta_diff"]),
        helper.make_node("Add", ["beta_diff", cc], ["beta_logit"]),
        helper.make_node("Sigmoid", ["beta_logit"], ["beta_w_cal"]),
        helper.make_node("Concat", ["beta_w_cal", "beta_s_raw"], [orig_out_name], axis=1),
    ]
    g.node.extend(nodes)

    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    onnx.checker.check_model(model)
    onnx.save(model, str(out_onnx))
    return out_onnx


def beta_calibrate_prod(
    base_onnx: Path = Path("models/deck_net.onnx"),
    story_cal_path: Path = STORY_CAL_PATH,
    mid_cal_path: Path = MID_CAL_PATH,
    export_onnx: Path = CAL_ONNX_PATH,
    reg_w: float = 0.005,
    mid_weight: float = 2.5,
) -> dict[str, float]:
    """Fit post-hoc Beta Calibration on held-out-split story chosen parties and export ONNX."""
    from sheba.exp_v4_bench import DEFAULT_CACHE, _eval_predictions

    torch.set_num_threads(4)
    sess = ort.InferenceSession(str(base_onnx), providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name

    def _load_cal(p: Path):
        with np.load(p) as d:
            return d["features"].astype(np.float32), d["win_rate"].astype(np.float32), d["group"].astype(np.int32), d["is_chosen"].astype(bool)

    parts = [_load_cal(story_cal_path)]
    if mid_cal_path.exists():
        parts.append(_load_cal(mid_cal_path))
    sc_X = np.concatenate([p[0] for p in parts])
    sc_w = np.concatenate([p[1] for p in parts])
    sc_g = np.concatenate([p[2] for p in parts])
    sc_ch = np.concatenate([p[3] for p in parts])

    uniq_q = np.unique(sc_g)
    rng = np.random.default_rng(77)
    rng.shuffle(uniq_q)
    tr_q = set(uniq_q[: int(len(uniq_q) * 0.65)].tolist())
    tr_m = np.array([g in tr_q for g in sc_g]) & sc_ch
    te_m = np.array([g not in tr_q for g in sc_g]) & sc_ch

    out_tr = sess.run(None, {in_name: sc_X[tr_m]})[0]
    p_tr = torch.from_numpy(np.clip(out_tr[:, 0], 1e-4, 1.0 - 1e-4))
    y_tr = torch.from_numpy(sc_w[tr_m])
    w_mid = torch.where((p_tr >= 0.45) & (p_tr <= 0.92), mid_weight, 1.0)

    a = torch.tensor(1.0, requires_grad=True)
    b = torch.tensor(1.0, requires_grad=True)
    c = torch.tensor(0.0, requires_grad=True)
    opt = torch.optim.LBFGS([a, b, c], lr=0.2, max_iter=100)

    def closure():
        opt.zero_grad()
        aa = nnf.softplus(a) + 0.1
        bb = nnf.softplus(b) + 0.1
        z = aa * torch.log(p_tr) - bb * torch.log(1.0 - p_tr) + c
        pc = torch.clamp(torch.sigmoid(z), 1e-5, 1.0 - 1e-5)
        loss = (w_mid * nnf.binary_cross_entropy(pc, y_tr, reduction="none")).mean()
        loss = loss + reg_w * ((aa - 1.0).pow(2) + (bb - 1.0).pow(2) + c.pow(2))
        loss.backward()
        return loss

    opt.step(closure)
    aa = float((nnf.softplus(a) + 0.1).item())
    bb = float((nnf.softplus(b) + 0.1).item())
    cc = float(c.item())
    print(f"[Beta Calibration] a={aa:.4f}, b={bb:.4f}, c={cc:+.4f} (reg={reg_w}, mid_weight={mid_weight})")

    apply_beta_calibration_onnx(base_onnx, export_onnx, aa, bb, cc)
    print(f"[Exported] {export_onnx} ({export_onnx.stat().st_size:,} bytes)")

    # Verify batch invariance and compare against prod
    new_sess = ort.InferenceSession(str(export_onnx), providers=["CPUExecutionProvider"])
    b16 = new_sess.run(None, {new_sess.get_inputs()[0].name: sc_X[te_m][:16]})[0]
    b1 = np.concatenate([new_sess.run(None, {new_sess.get_inputs()[0].name: sc_X[te_m][i : i + 1]})[0] for i in range(16)], axis=0)
    max_batch_diff = float(np.max(np.abs(b16 - b1)))
    print(f"  [Batch Invariance] max |batch16 - batch1| = {max_batch_diff:.2e}")
    assert max_batch_diff < 1e-5, f"Batch invariance violated: {max_batch_diff}"

    for label, path in (("sheba_v4_cal (prod)", str(base_onnx)), ("sheba_v4_cal_r2 (beta)", str(export_onnx))):
        s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        out_te = s.run(None, {s.get_inputs()[0].name: sc_X[te_m]})[0]
        pw, aw = out_te[:, 0], sc_w[te_m]
        _print_story_bins(label, pw, aw)
        ece, brier = _ece_and_brier(pw, aw)
        mid = (pw >= 0.50) & (pw <= 0.90)
        mid_gap = float((pw[mid].mean() - aw[mid].mean()) * 100) if mid.any() else 0.0
        print(
            f"  [Story Held-Out] {label:<24} | ECE={ece:.3f} | Brier={brier:.4f} | "
            f"mid50-90(n={int(mid.sum())}) gap={mid_gap:+5.1f}%p | score_std={out_te[:,1].std():.3f}"
        )
        if DEFAULT_CACHE.exists():
            with np.load(DEFAULT_CACHE) as d:
                out = s.run(None, {s.get_inputs()[0].name: d["mlp_feats"]})[0]
                r = _eval_predictions(label, out[:, 0], out[:, 1], d["win_rate"], d["score"], d["qid"])
                b120 = float(np.mean((out[:, 0] - d["win_rate"]) ** 2))
            print(
                f"  [120q Bench]     {label:<24} | win={r['chosen_win']*100:5.1f}% | "
                f"bias={r['bias']*100:+5.1f}%p | ECE={r['ece']:.3f} | Brier={b120:.4f} | "
                f"pair={r['pairwise']*100:5.1f}% | score_std={out[:,1].std():.3f}"
            )
    return {"a": aa, "b": bb, "c": cc, "max_batch_diff": max_batch_diff}


def main() -> None:
    parser = argparse.ArgumentParser(description="Sheba v4 Story Calibration")
    parser.add_argument("--quests", type=int, default=320)
    parser.add_argument("--mid-quests", type=int, default=180)
    parser.add_argument("--n-eval", type=int, default=6)
    parser.add_argument("--workers", type=int, default=3)
    parser.add_argument("--skip-collect", action="store_true")
    parser.add_argument("--collect-mid", action="store_true")
    parser.add_argument("--collect-only", action="store_true")
    parser.add_argument("--beta-calibrate", action="store_true", help="Apply monotonic Beta Calibration to prod deck_net.onnx")
    parser.add_argument("--export-onnx", type=Path, default=CAL_ONNX_PATH)
    args = parser.parse_args()

    if not args.skip_collect and not STORY_CAL_PATH.exists():
        collect_story_cal(n_quests=args.quests, n_eval=args.n_eval, workers=min(4, args.workers))
    if args.collect_mid or (not args.skip_collect and not MID_CAL_PATH.exists()):
        collect_mid_cal(n_quests=args.mid_quests, n_eval=args.n_eval, workers=min(4, args.workers))
    if not args.collect_only:
        if args.beta_calibrate:
            beta_calibrate_prod(export_onnx=args.export_onnx)
        else:
            train_and_calibrate(export_onnx=args.export_onnx)


if __name__ == "__main__":
    main()
