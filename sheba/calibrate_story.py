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
CAL_ONNX_PATH = Path("models/experiments/sheba_v4_cal.onnx")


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


def train_and_calibrate(
    story_cal_path: Path = STORY_CAL_PATH,
    export_onnx: Path = CAL_ONNX_PATH,
    dim: int = 128,
    depth: int = 2,
) -> None:
    from sheba.exp_architectures import ShebaResEnsemble, ShebaResSwiGLU, _load_445d_datasets
    from sheba.exp_v4_bench import DEFAULT_CACHE, _eval_predictions
    from sheba.exp_v4_train import FRIEND_DS_445D, _train_listnet_member

    device = "cuda" if torch.cuda.is_available() else "cpu"
    print(f"[Train Sheba v4 Calibrated] device={device}")

    with np.load(story_cal_path) as d:
        sc_X = d["features"].astype(np.float32)
        sc_w = d["win_rate"].astype(np.float32)
        sc_s = d["score"].astype(np.float32)
        sc_g = d["group"].astype(np.int32)
        sc_ch = d["is_chosen"].astype(bool)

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
        m, _ = _train_listnet_member(m, X_pre, y_pre, g_pre, epochs=12, lr=1e-3, calibrate=0.20, listnet_weight=0.4, seed=s)
        m, vl = _train_listnet_member(m, X_ft, y_ft, g_ft, epochs=18, lr=3e-4, calibrate=0.35, listnet_weight=0.4, seed=s + 500)
        members.append(m)
        print(f"  Member #{i+1} best_val={vl:.4f}", flush=True)

    ens = ShebaResEnsemble(members).eval()
    cal_model = CalibratedEnsemble(ens)
    # Fit temperature + bias specifically on the chosen-party train split (Platt / BCE calibration)
    ch_tr = tr_m & sc_ch
    x_cal = torch.from_numpy(sc_X[ch_tr])
    y_cal = torch.from_numpy(sc_w[ch_tr])
    opt = torch.optim.LBFGS([cal_model.temp, cal_model.bias], lr=0.2, max_iter=60)

    def closure():
        opt.zero_grad()
        p = cal_model(x_cal)[:, 0]
        loss = nnf.binary_cross_entropy(torch.clamp(p, 1e-5, 1.0 - 1e-5), y_cal)
        loss.backward()
        return loss

    opt.step(closure)
    cal_model.eval()
    print(f"  [Platt Calibration] temp={cal_model.temp.item():.3f}, bias={cal_model.bias.item():+.3f}")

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
    for label, path in (("sheba_mlp_v3 (prod)", "models/deck_net.onnx"), ("sheba_v4_cal (new)", str(export_onnx))):
        sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        pw = sess.run(None, {sess.get_inputs()[0].name: sc_X[ch_te]})[0][:, 0]
        _print_story_bins(label, pw, sc_w[ch_te])
        if DEFAULT_CACHE.exists():
            with np.load(DEFAULT_CACHE) as d:
                out = sess.run(None, {sess.get_inputs()[0].name: d["mlp_feats"]})[0]
                r = _eval_predictions(label, out[:, 0], out[:, 1], d["win_rate"], d["score"], d["qid"])
            print(
                f"  [120q Bench] {label:<20} | win={r['chosen_win']*100:5.1f}% | "
                f"bias={r['bias']*100:+5.1f}%p | ECE={r['ece']:.3f} | pair={r['pairwise']*100:5.1f}%"
            )


def main() -> None:
    parser = argparse.ArgumentParser(description="Sheba v4 Story Calibration")
    parser.add_argument("--quests", type=int, default=320)
    parser.add_argument("--n-eval", type=int, default=4)
    parser.add_argument("--workers", type=int, default=max(1, min(6, (os.cpu_count() or 4) // 2)))
    parser.add_argument("--skip-collect", action="store_true")
    parser.add_argument("--collect-only", action="store_true")
    parser.add_argument("--export-onnx", type=Path, default=CAL_ONNX_PATH)
    args = parser.parse_args()

    if not args.skip_collect or not STORY_CAL_PATH.exists():
        collect_story_cal(n_quests=args.quests, n_eval=args.n_eval, workers=args.workers)
    if not args.collect_only:
        train_and_calibrate(export_onnx=args.export_onnx)


if __name__ == "__main__":
    main()
