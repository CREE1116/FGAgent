"""Step 2 of SB v4 Lab: Collect 445d friend-pair + boundary-difficulty dataset and train compact drop-in SB v4.

Goals:
  1. Collect 1,800 445d decks specifically targeting:
     - Friend-comparison groups (same user 5-servant core + 6 diverse Lv.90-120 friends on hard quests)
     - Boundary-difficulty quests (where win rate is 20-80%, matching TR post-growth states)
  2. Train a compact 3-seed `ResNet-SwiGLU` ensemble (`dim=128, depth=2`, ~1.5 MB ONNX vs 9.1 MB previously)
     with ListNet + Pairwise ranking loss + ECE calibration on 23.8k + new 1.8k friend-pair data.
  3. Score on the frozen 120-quest high-confidence benchmark (`data/sb_bench_150q.npz`) in <2 seconds!
"""
from __future__ import annotations

import argparse
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as nnf

from server.advisor import PolicyRunner
from sheba import deck_builder as db
from sheba import deck_net as dn
from sheba.exp_architectures import ShebaResEnsemble, ShebaResSwiGLU, _load_445d_datasets
from sheba.exp_v4_bench import DEFAULT_CACHE, _eval_predictions, score_models
from simulator import CRAFT_ESSENCES

FRIEND_DS_445D = Path("data/deck_dataset_friend_1800.npz")
COMPACT_ONNX = Path("models/experiments/sheba_v4_compact.onnx")


def collect_445d_friend_pairs(
    n_samples: int = 1800,
    decks_per_quest: int = 6,
    n_eval: int = 2,
    seed: int = 9001,
    out_path: Path = FRIEND_DS_445D,
) -> Path:
    runner = PolicyRunner("models/fgo_sim_token_v1_best.onnx")
    rng = np.random.default_rng(seed)
    friends = [db._support_member(spec, "friend") for spec in dn.FRIEND_SUPPORTS]

    feats, wins, scores, groups = [], [], [], []
    group = 0
    t0 = time.perf_counter()

    while len(wins) < n_samples:
        early = bool(rng.random() < 0.25)
        _, waves, rules = dn.sample_quest(rng, early=early)
        box = dn.sample_box(int(rng.integers(7, 16)), "atlas_na_train", rng, early=early or (rng.random() < 0.5))
        ce_pool = [str(c) for c in rng.choice(list(CRAFT_ESSENCES), size=8)]
        base_pool = dn.propose_decks(box, ce_pool, waves, 6, rng, [])
        if not base_pool:
            continue
        base = base_pool[0]
        user_party, user_ces = list(base.deck.party[:5]), list(base.deck.ce_keys[:5])

        carry_box = dn.sample_box(8, "atlas_na_train", rng, early=False)
        cand_friends = [(s, str(rng.choice(list(CRAFT_ESSENCES)))) for s, _ in friends] + [
            (getattr(s, "servant", s), str(rng.choice(["kaleidoscope_mlb", "black_grail_mlb", "golden_sumo", ""])))
            for s in carry_box
        ]
        size = min(decks_per_quest, n_samples - len(wins), len(cand_friends))
        picked = rng.choice(len(cand_friends), size=size, replace=False)
        proposals = [
            dn.Proposal(
                type(base.deck)(party=(cand_friends[int(fi)][0], *user_party), ce_keys=(cand_friends[int(fi)][1], *user_ces)),
                friend_slot=0,
            )
            for fi in picked
        ]

        enc = dn.DeckEncoder(waves, field_traits=rules.get("field_traits", ()))
        x_batch = enc.encode([([db.rated(s) for s in p.deck.party], [c or None for c in p.deck.ce_keys]) for p in proposals])
        bseed = int(rng.integers(2**31))
        for i, p in enumerate(proposals):
            ev = db.evaluate_deck(p.deck, waves, runner, n_eval, bseed, **rules)
            feats.append(x_batch[i])
            wins.append(float(ev.win_rate))
            scores.append(float(ev.score / dn.MAX_SCORE))
            groups.append(group)
        group += 1
        if group % 25 == 0 or len(wins) >= n_samples:
            print(f"[445d Friend Pairs] {len(wins)}/{n_samples} decks ({group} quests, {time.perf_counter() - t0:.0f}s)", flush=True)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        out_path,
        features=np.array(feats, dtype=np.float32),
        win_rate=np.array(wins, dtype=np.float32),
        score=np.array(scores, dtype=np.float32),
        group=np.array(groups, dtype=np.int32),
    )
    print(f"[Saved] {out_path} ({len(wins)} decks)")
    return out_path


def _train_listnet_member(
    model: nn.Module,
    X: np.ndarray,
    y: np.ndarray,
    groups: np.ndarray,
    *,
    epochs: int = 16,
    lr: float = 1e-3,
    calibrate: float = 0.25,
    rank_weight: float = 1.2,
    listnet_weight: float = 0.4,
    seed: int = 42,
) -> tuple[nn.Module, float]:
    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    uniq = np.unique(groups)
    rng.shuffle(uniq)
    val_g = set(uniq[: max(1, int(len(uniq) * 0.15))].tolist())
    tr_m = np.array([g not in val_g for g in groups])
    va_m = ~tr_m

    x_tr, y_tr, g_tr = torch.from_numpy(X[tr_m]), torch.from_numpy(y[tr_m]), groups[tr_m]
    x_va, y_va, g_va = torch.from_numpy(X[va_m]), torch.from_numpy(y[va_m]), groups[va_m]
    tr_groups = [np.flatnonzero(g_tr == g) for g in np.unique(g_tr)]
    va_groups = [np.flatnonzero(g_va == g) for g in np.unique(g_va)]

    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-2)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs)

    def _loss(preds: torch.Tensor, target: torch.Tensor, g_idx: list[np.ndarray]) -> torch.Tensor:
        mse = nnf.mse_loss(preds[:, 0], target[:, 0]) + nnf.mse_loss(preds[:, 1], target[:, 1])
        cal = (preds[:, 0].mean() - target[:, 0].mean()).pow(2)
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
            # ListNet top-1 probability cross-entropy (sharpens #1 friend pick!)
            p_t = nnf.softmax(ts * 8.0, dim=0)
            log_p_s = nnf.log_softmax(ps * 8.0, dim=0)
            lns.append(-(p_t * log_p_s).sum())
        rk = torch.stack(rks).mean() if rks else torch.tensor(0.0)
        ln = torch.stack(lns).mean() if lns else torch.tensor(0.0)
        return mse + rank_weight * rk + listnet_weight * ln + calibrate * cal

    best_v = float("inf")
    best_sd = None
    for _ in range(epochs):
        model.train()
        order = rng.permutation(len(tr_groups))
        for start in range(0, len(order), 24):
            bgs = [tr_groups[i] for i in order[start : start + 24]]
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
                best_sd = {k: v.detach().clone() for k, v in model.state_dict().items()}

    if best_sd is not None:
        model.load_state_dict(best_sd)
    model.eval()
    return model, best_v


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--samples", type=int, default=1800)
    parser.add_argument("--skip-collect", action="store_true")
    parser.add_argument("--dim", type=int, default=128)
    parser.add_argument("--depth", type=int, default=2)
    parser.add_argument("--listnet", type=float, default=0.4)
    parser.add_argument("--export-onnx", type=Path, default=COMPACT_ONNX)
    args = parser.parse_args()

    if not args.skip_collect or not FRIEND_DS_445D.exists():
        collect_445d_friend_pairs(n_samples=args.samples, out_path=FRIEND_DS_445D)

    t0 = time.perf_counter()
    ft_paths = [Path("data/deck_dataset_3000_s42.npz"), Path("data/deck_dataset_cal_s42.npz"), FRIEND_DS_445D]
    pre_paths = [Path("data/deck_dataset_18000_v9.npz"), *ft_paths]
    X_pre, y_pre, g_pre = _load_445d_datasets(pre_paths)
    X_ft, y_ft, g_ft = _load_445d_datasets(ft_paths)
    print(f"[SB v4] dim={args.dim} depth={args.depth} listnet={args.listnet} | pretrain={len(X_pre):,} | fine-tune={len(X_ft):,}")

    members = []
    for i, s in enumerate((101, 202, 303)):
        m = ShebaResSwiGLU(in_dim=445, dim=args.dim, depth=args.depth, dropout=0.15)
        m, _ = _train_listnet_member(m, X_pre, y_pre, g_pre, epochs=12, lr=1e-3, calibrate=0.15, listnet_weight=args.listnet, seed=s)
        m, vl = _train_listnet_member(m, X_ft, y_ft, g_ft, epochs=16, lr=3e-4, calibrate=0.25, listnet_weight=args.listnet, seed=s + 500)
        members.append(m)
        print(f"  ResNet-SwiGLU #{i + 1} (seed={s}) | best_val={vl:.4f}", flush=True)

    ens = ShebaResEnsemble(members)
    ens.eval()
    args.export_onnx.parent.mkdir(parents=True, exist_ok=True)
    dummy = torch.zeros(1, 445, dtype=torch.float32)
    torch.onnx.export(
        ens,
        dummy,
        str(args.export_onnx),
        input_names=["deck_features"],
        output_names=["scores"],
        dynamic_axes={"deck_features": {0: "batch"}, "scores": {0: "batch"}},
        opset_version=17,
        dynamo=False,
    )
    print(f"  [Export] {args.export_onnx} ({args.export_onnx.stat().st_size:,} bytes) in {time.perf_counter() - t0:.1f}s")

    # Instant scoring on the frozen 120-quest benchmark cache + Step 3 Uncertainty Gating
    if DEFAULT_CACHE.exists():
        with np.load(DEFAULT_CACHE) as d:
            mlp_f, aw, asc, qids = d["mlp_feats"], d["win_rate"], d["score"], d["qid"]
        with torch.inference_mode():
            x_t = torch.from_numpy(mlp_f)
            m_preds = np.stack([m(x_t).numpy() for m in members], axis=0)
        pr = m_preds.mean(axis=0)
        r = _eval_predictions(args.export_onnx.stem, pr[:, 0], pr[:, 1], aw, asc, qids)
        score_models(DEFAULT_CACHE)
        print(
            f"  {args.export_onnx.stem:<21} | {r['chosen_win']:5.1%} (±{r['ci_half']*100:4.1f}%p)   | "
            f"{r['bias']:+5.1%}p | {r['ece']:.3f} | {r['score']:.3f} | {r['pairwise']:7.1%}"
        )
        uniq = np.unique(qids)
        disagree = 0
        hyb_wins = []
        for q in uniq:
            idx = np.flatnonzero(qids == q)
            votes = [int(np.argmax(m_preds[k, idx, 1])) for k in range(len(members))]
            top2 = idx[np.argsort(pr[idx, 1])[::-1][:2]]
            if len(set(votes)) > 1:
                disagree += 1
                hyb_wins.append(float(aw[top2[int(np.argmax(asc[top2]))]]))
            else:
                hyb_wins.append(float(aw[top2[0]]))
        print(
            f"  [Step 3 Uncertainty Gate] ensemble disagreed on {disagree}/{len(uniq)} quests "
            f"({disagree/len(uniq):.1%}) -> top-2 sim verify boosts win to {np.mean(hyb_wins):5.1%} (oracle 86.7%)"
        )


if __name__ == "__main__":
    main()
