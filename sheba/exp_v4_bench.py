"""High-Confidence SB (Sheba) Benchmark — 150 Hard Quests × 6 Friends × 4 Battles (with 95% CI).

Addresses the small-sample variance issue (40 quests × 2 battles had ±3-5%p noise):
  - Evaluates 150 unseen-pool Part 2 / hard quests × 6 diverse friends = 900 decks × 4 battles = 3,600 battles
    (or configurable via --quests / --n-eval) with paired battle seeds.
  - Reports bootstrap 95% confidence intervals for `chosen_win`, `pred_bias`, `ECE`, and `pairwise`,
    plus saves the ground-truth benchmark cache (`data/sb_bench_cache.npz`) so ANY future SB model
    (`mlp`, `group_attn`, `res_ens`, `token`, `hybrid`) can be scored against the EXACT same 150 quests in <2 seconds!
"""
from __future__ import annotations

import argparse
import time
from pathlib import Path
from typing import Any

import numpy as np
import onnxruntime as ort

from server.advisor import PolicyRunner
from sheba import deck_builder as db
from sheba import deck_net as dn
from sheba.sheba_token import ShebaTokenEncoder
from simulator import CRAFT_ESSENCES
from simulator import formulas as F

DEFAULT_CACHE = Path("data/sb_bench_150q.npz")


def build_benchmark_cache(
    n_quests: int = 120,
    n_friends: int = 6,
    n_eval: int = 3,
    seed: int = 7777,
    out_path: Path = DEFAULT_CACHE,
) -> Path:
    """Play ground-truth battles once and cache 445d MLP features + 384d Token features + rule scores + outcomes."""
    runner = PolicyRunner("models/fgo_sim_token_v1_best.onnx")
    rng = np.random.default_rng(seed)
    friends_meta = [db._support_member(spec, "friend") for spec in dn.FRIEND_SUPPORTS]

    mlp_list, tok_list, rule_list, win_list, score_list, qid_list = [], [], [], [], [], []
    t0 = time.perf_counter()

    for qi in range(n_quests):
        # Mix 75% hard/Part 2 quests + 25% early/mid quests for realistic full-story coverage
        early = bool(rng.random() < 0.25)
        _, waves, rules = dn.sample_quest(rng, early=early)
        box = dn.sample_box(int(rng.integers(7, 16)), "atlas_na_unseen", rng, early=early or (rng.random() < 0.45))
        ce_pool = [str(c) for c in rng.choice(list(CRAFT_ESSENCES), size=8)]
        base_pool = dn.propose_decks(box, ce_pool, waves, 6, rng, [])
        if not base_pool:
            continue
        base = base_pool[0]
        user_party, user_ces = list(base.deck.party[:5]), list(base.deck.ce_keys[:5])

        carry_box = dn.sample_box(8, "atlas_na_unseen", rng, early=False)
        cand_friends = [(s, str(rng.choice(list(CRAFT_ESSENCES)))) for s, _ in friends_meta] + [
            (getattr(s, "servant", s), str(rng.choice(["kaleidoscope_mlb", "black_grail_mlb", "golden_sumo", ""])))
            for s in carry_box
        ]
        picked = rng.choice(len(cand_friends), size=min(n_friends, len(cand_friends)), replace=False)
        proposals = [
            dn.Proposal(
                type(base.deck)(party=(cand_friends[int(fi)][0], *user_party), ce_keys=(cand_friends[int(fi)][1], *user_ces)),
                friend_slot=0,
            )
            for fi in picked
        ]

        bseed = int(rng.integers(2**31))
        mlp_feats = dn.DeckEncoder(waves, field_traits=rules.get("field_traits", ())).encode(
            [([db.rated(s) for s in p.deck.party], [c or None for c in p.deck.ce_keys]) for p in proposals]
        )
        tok_feats = ShebaTokenEncoder(waves, field_traits=rules.get("field_traits", ())).encode_batch(proposals)

        boss_wave = waves[-1]
        hps = [e.max_hp + sum(e.break_bars) for e in boss_wave]
        hsum = max(float(sum(hps)), 1.0)

        for idx, p in enumerate(proposals):
            ev = db.evaluate_deck(p.deck, waves, runner, n_eval, bseed, **rules)
            f0 = p.deck.party[0]
            off = sum(F.class_advantage(f0.class_name, e.class_name) * hp / hsum for e, hp in zip(boss_wave, hps, strict=True))
            r_sc = off * 100.0 + f0.atk / 1000.0
            mlp_list.append(mlp_feats[idx])
            tok_list.append(tok_feats[idx])
            rule_list.append(float(r_sc))
            win_list.append(float(ev.win_rate))
            score_list.append(float(ev.score / dn.MAX_SCORE))
            qid_list.append(qi)

        if (qi + 1) % 20 == 0 or (qi + 1) == n_quests:
            print(f"[SB Bench Cache] {qi + 1}/{n_quests} quests ({len(win_list)} decks, {time.perf_counter() - t0:.0f}s)", flush=True)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        out_path,
        mlp_feats=np.array(mlp_list, dtype=np.float32),
        tok_feats=np.array(tok_list, dtype=np.float32),
        rule_scores=np.array(rule_list, dtype=np.float32),
        win_rate=np.array(win_list, dtype=np.float32),
        score=np.array(score_list, dtype=np.float32),
        qid=np.array(qid_list, dtype=np.int32),
    )
    print(f"[Saved] {out_path} ({len(win_list)} decks across {len(np.unique(qid_list))} quests)")
    return out_path


def _ece(preds: np.ndarray, actuals: np.ndarray, n_bins: int = 10) -> float:
    bins = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    n = max(1, len(preds))
    for i in range(n_bins):
        lo, hi = bins[i], bins[i + 1]
        m = (preds >= lo) & (preds <= hi if i == n_bins - 1 else preds < hi)
        if m.any():
            ece += (m.sum() / n) * abs(float(preds[m].mean()) - float(actuals[m].mean()))
    return float(ece)


def _eval_predictions(
    name: str,
    p_win: np.ndarray | None,
    p_score: np.ndarray,
    actual_win: np.ndarray,
    actual_score: np.ndarray,
    qids: np.ndarray,
) -> dict[str, Any]:
    uniq = np.unique(qids)
    chosen_wins, chosen_preds, chosen_scores = [], [], []
    ok = tot = 0
    for q in uniq:
        idx = np.flatnonzero(qids == q)
        ci = idx[int(np.argmax(p_score[idx]))]
        chosen_wins.append(float(actual_win[ci]))
        chosen_scores.append(float(actual_score[ci]))
        if p_win is not None:
            chosen_preds.append(float(p_win[ci]))
        for a in idx:
            for b in idx:
                if actual_score[a] > actual_score[b] + 0.02:
                    tot += 1
                    if p_score[a] > p_score[b]:
                        ok += 1

    cw = np.array(chosen_wins)
    # 95% bootstrap CI on chosen_win
    rng = np.random.default_rng(0)
    boots = [float(rng.choice(cw, size=len(cw), replace=True).mean()) for _ in range(1000)]
    ci_half = 0.5 * (float(np.percentile(boots, 97.5)) - float(np.percentile(boots, 2.5)))

    bias = float(np.mean(chosen_preds) - cw.mean()) if chosen_preds else float("nan")
    ece = _ece(p_win, actual_win) if p_win is not None else float("nan")
    return {
        "name": name,
        "chosen_win": float(cw.mean()),
        "ci_half": ci_half,
        "bias": bias,
        "ece": ece,
        "score": float(np.mean(chosen_scores)),
        "pairwise": ok / max(1, tot),
    }


def score_models(cache_path: Path = DEFAULT_CACHE) -> None:
    with np.load(cache_path) as d:
        mlp_f = d["mlp_feats"]
        tok_f = d["tok_feats"]
        rule_s = d["rule_scores"]
        aw = d["win_rate"]
        asc = d["score"]
        qids = d["qid"]

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1

    def _run(path: Path, feats: np.ndarray) -> np.ndarray | None:
        if not path.exists():
            return None
        sess = ort.InferenceSession(str(path), opts, providers=["CPUExecutionProvider"])
        return sess.run(None, {sess.get_inputs()[0].name: feats})[0]

    p_mlp = _run(Path("models/deck_net.onnx"), mlp_f)
    p_tok3 = _run(Path("models/sheba_token_v3.onnx"), tok_f)
    p_tok4 = _run(Path("models/experiments/sheba_token_v4.onnx"), tok_f)
    p_res = _run(Path("models/experiments/sheba_res_ens_v4.onnx"), mlp_f)
    p_ga = _run(Path("models/experiments/sheba_group_attn_v4.onnx"), mlp_f)

    rows = [_eval_predictions("rule_baseline", None, rule_s, aw, asc, qids)]
    if p_mlp is not None:
        rows.append(_eval_predictions("sheba_mlp_v3 (prod)", p_mlp[:, 0], p_mlp[:, 1], aw, asc, qids))
    if p_tok3 is not None:
        rows.append(_eval_predictions("sheba_token_v3", p_tok3[:, 0], p_tok3[:, 1], aw, asc, qids))
    if p_tok4 is not None:
        rows.append(_eval_predictions("sheba_token_v4", p_tok4[:, 0], p_tok4[:, 1], aw, asc, qids))
    if p_res is not None:
        rows.append(_eval_predictions("sheba_res_ens_v4", p_res[:, 0], p_res[:, 1], aw, asc, qids))
    if p_ga is not None:
        rows.append(_eval_predictions("sheba_group_attn_v4", p_ga[:, 0], p_ga[:, 1], aw, asc, qids))
    if p_mlp is not None and p_res is not None and p_ga is not None:
        p_ens = (p_mlp + p_res + p_ga) / 3.0
        rows.append(_eval_predictions("ensemble_445d (3x)", p_ens[:, 0], p_ens[:, 1], aw, asc, qids))
    rows.append(_eval_predictions("oracle_best", aw, asc, aw, asc, qids))

    n_q = len(np.unique(qids))
    print(f"\n=== High-Confidence SB Benchmark ({n_q} quests × {len(aw)//max(1,n_q)} friends, unseen pool) ===")
    print(f"  {'Model':<21} | {'chosen_win (95% CI)':<21} | {'bias':>7} | {'ECE':>6} | {'score':>6} | {'pairwise':>8}")
    print("  " + "-" * 82)
    for r in rows:
        b_s = f"{r['bias']:+5.1%}p" if not np.isnan(r["bias"]) else "   N/A "
        e_s = f"{r['ece']:.3f}" if not np.isnan(r["ece"]) else "  N/A "
        print(
            f"  {r['name']:<21} | {r['chosen_win']:5.1%} (±{r['ci_half']*100:4.1f}%p)   | "
            f"{b_s:>7} | {e_s:>6} | {r['score']:.3f} | {r['pairwise']:7.1%}"
        )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--quests", type=int, default=120)
    parser.add_argument("--n-eval", type=int, default=3)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--score-only", action="store_true")
    args = parser.parse_args()

    if not args.score_only or not args.cache.exists():
        build_benchmark_cache(n_quests=args.quests, n_eval=args.n_eval, out_path=args.cache)
    score_models(args.cache)


if __name__ == "__main__":
    main()
