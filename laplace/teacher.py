"""The engine as a teacher: plays out about ten possible actions of a turn to the end, and keeps which one was best.

    python -m laplace.teacher --hours 8            # shards into data/chaldeas_teacher/train (not in git)
    python -m laplace.teacher --held-out --states 4000

For each labelled state: every candidate is played out FIRST times with the same dice for all, then the best SECOND_BEST ones
MORE times with new dice. The rule (laplace/rule.py) plays what comes after. The result of the second round is not chosen by luck, so it
is also what Sheba learns. The battle goes on with the best action or, in part, with what the rule does.
"""
from __future__ import annotations

import argparse
import os
import time
from pathlib import Path

import numpy as np

import chaldeas as ce

from . import rule
from .battles import MAX_TURNS, TARGETS, Battles, Sampler, chaldeas_score, hide_spells, progress
from .stages import Pool, Stage

FOLDER = Path(__file__).resolve().parents[1] / "data" / "chaldeas_teacher"
CANDIDATES, FIRST, SECOND_BEST, MORE = 8, 2, 2, 4
LABEL_ODDS = 0.25  # of the states of a battle. Those next to each other hardly differ
NOISE = 0.5  # of the rule in the battles, for more different states
SHARD = 512
FLAT_KEEP_ODDS = 0.30  # keep 100% of contested/high-spread states, 30% of flat states for unbiased calibration


def play_out(battles: list[ce.Battle], stages: list[Stage], first: np.ndarray, may_spell: np.ndarray, rng: np.random.Generator,
             threads: int) -> tuple[np.ndarray, np.ndarray]:
    """Does `first` in each of these battles and plays on by the rule. @return (won, score)"""
    n = len(battles)
    won, score = np.zeros(n, bool), np.zeros(n)
    going, actions = np.arange(n), np.asarray(first, np.int32)
    may_spell = np.asarray(may_spell, bool)
    pointers = np.array([b._p for b in battles], np.uintp)
    steps = 0
    max_steps = MAX_TURNS * 12  # guard against zero-turn skill/target loops
    while len(going):
        steps += 1
        ptr, results = pointers[going], np.zeros(len(going), np.int32)
        obs, mask = np.empty((len(going), ce.OBS), np.int32), np.empty((len(going), ce.ACTIONS), np.uint8)
        actions = np.ascontiguousarray(actions, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, len(going), actions.ctypes.data, None, results.ctypes.data, obs.ctypes.data, mask.ctypes.data, threads)
        # What was allowed before the dice changed is still allowed, so a refusal is a mistake here
        if (results < 0).any():
            i = int(np.flatnonzero(results < 0)[0])
            battles[going[i]].clone().play(int(actions[i]))
            raise ValueError(f"action {actions[i]} was refused")
        pointed = (actions >= TARGETS.start) & (actions < TARGETS.stop)
        mask[pointed, TARGETS] = 0
        v = ce.view(obs)
        over = (results > 0) | (v["total_turn"] > MAX_TURNS) | (steps >= max_steps)
        for i in np.flatnonzero(over):
            k, win = going[i], bool(results[i] == 1)
            won[k] = win
            spells_used = max(0, 3 - int(v["spells"][i])) if may_spell[k] else 0
            if win:
                turns = min(int(v["total_turn"][i]), MAX_TURNS)
                score[k] = chaldeas_score(True, turns, len(stages[k].hp), 1.0, spells_used)
            else:
                state = battles[k].state()
                score[k] = chaldeas_score(False, min(state["total"], MAX_TURNS), len(stages[k].hp), progress(state, stages[k]), spells_used)
        going = going[~over]
        if len(going):
            sub_obs, sub_mask = obs[~over], mask[~over]
            hide_spells(sub_obs, sub_mask, may_spell[going])
            actions = rule.act(sub_obs, sub_mask, rng)
    return won, score


def candidates(obs: np.ndarray, mask: np.ndarray, rng: np.random.Generator) -> list[np.ndarray]:
    """What the rule would do first, then other good cards, and skills and the rest at random"""
    favourite = rule.act(obs, mask, rng)
    cards = np.where(mask[:, :rule.CARDS] > 0, rule.card_scores(obs) + 0.4 * rng.gumbel(size=(len(obs), rule.CARDS)), -np.inf)
    out = []
    for i in range(len(obs)):
        best = [int(c) for c in np.argsort(-cards[i])[:CANDIDATES] if np.isfinite(cards[i, c])]
        rest = rng.permutation(np.flatnonzero(mask[i, rule.CARDS:]) + rule.CARDS)
        rest = [int(a) for a in rest][:max(CANDIDATES // 2, CANDIDATES - 1 - len(best))]
        chosen = dict.fromkeys([int(favourite[i]), *rest, *best])
        out.append(np.array(list(chosen)[:CANDIDATES]))
    return out


def label(env: Battles, which: np.ndarray, rng: np.random.Generator) -> dict[str, np.ndarray]:
    """What the teacher finds out about these battles"""
    options = candidates(env.obs[which], env.mask[which], rng)
    n = len(which)
    actions, wins, scores, tries = (np.zeros((n, CANDIDATES), t) for t in (np.int16, np.float32, np.float32, np.int16))
    actions[:] = -1

    def run(chosen: list[np.ndarray], times: int) -> None:
        jobs = [(s, int(c), d) for s, cs in enumerate(chosen) for c in cs for d in range(times)]
        dice = rng.integers(2**63, size=(n, times))
        battles = []
        for s, _, d in jobs:
            battles.append(env.battles[which[s]].clone())
            battles[-1].reseed(int(dice[s, d]))  # else it would see the dice of the real battle
        won, score = play_out(
            battles,
            [env.starts[which[s]].stage for s, _, _ in jobs],
            np.array([options[s][c] for s, c, _ in jobs]),
            np.array([env.spells[which[s]] for s, _, _ in jobs], dtype=bool),
            rng,
            env.threads,
        )
        for (s, c, _), w, x in zip(jobs, won, score, strict=True):
            wins[s, c] += w
            scores[s, c] += x
            tries[s, c] += 1

    for s, o in enumerate(options):
        actions[s, :len(o)] = o
    run([np.arange(len(o)) for o in options], FIRST)
    top = [np.argsort(-scores[s, :len(o)])[:SECOND_BEST] for s, o in enumerate(options)]
    first = wins.copy(), scores.copy()
    run(top, MORE)
    # Only the second round says how good the best one really is
    late = [(wins - first[0]) / MORE, (scores - first[1]) / MORE]
    best = np.array([t[np.argmax(late[1][s, t])] for s, t in enumerate(top)])
    rows, many = np.arange(n), np.maximum(tries, 1)
    # The action by the first round's favourite, the value by the second: no luck is counted twice
    lead = np.array([t[0] for t in top])
    return {"actions": actions, "q": scores / many, "tries": tries, "best": actions[rows, best],
            "win": late[0][rows, lead], "score": late[1][rows, lead]}


def collect(env: Battles, rng: np.random.Generator, at_once: int, greedy: float = 0.5, filter_flat: bool = False):
    """Yields the labels of a few states at a time, with what the models see of them."""
    while True:
        actions = rule.act(env.obs, env.mask, rng, NOISE)
        which = np.sort(rng.choice(len(env), at_once, replace=False))
        rows = label(env, which, rng)
        first = env.starts
        pack = {"obs": env.obs[which].copy(), "mask": np.packbits(env.mask[which], axis=1), "codes": env.codes[which].copy(),
                "later": env.later[which].copy(), "quest": np.array([first[i].stage.key[0] for i in which]),
                "level": np.array([first[i].stage.level for i in which]), "boss": np.array([first[i].stage.boss for i in which]), **rows}
        if filter_flat:
            there = pack["actions"] >= 0
            spread = np.where(there, pack["q"], -1.0).max(1) - np.where(there, pack["q"], 2.0).min(1)
            contested = (pack["win"] > 0.0) & (pack["win"] < 1.0)
            informative = contested | (spread >= 0.03)
            keep = informative | (rng.random(len(which)) < FLAT_KEEP_ODDS)
            if keep.any():
                yield {k: v[keep] for k, v in pack.items()}
        else:
            yield pack
        follow = rng.random(at_once) < greedy
        actions[which[follow]] = rows["best"][follow]
        env.step(actions)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--hours", type=float, default=1e9)
    parser.add_argument("--states", type=int, default=10**9)
    parser.add_argument("--held-out", action="store_true")
    parser.add_argument("--filter-flat", action="store_true", help="focus on contested/high-spread states while keeping 30% flat")
    parser.add_argument("--keep-shards", type=int, default=0, help="rolling window cap on shard files (0 = keep all)")
    parser.add_argument("--threads", type=int, default=max((os.cpu_count() or 2) - 4, 1))
    args = parser.parse_args()
    folder = FOLDER / ("test" if args.held_out else "train")
    folder.mkdir(parents=True, exist_ok=True)
    seed = int(time.time())
    rng = np.random.default_rng(seed)
    at_once = 16
    env = Battles(Sampler(Pool.load(), held_out=args.held_out), int(at_once / LABEL_ODDS), seed=seed, threads=args.threads)
    begin, done, buffered, rows = time.time(), 0, 0, []
    for part in collect(env, rng, at_once, filter_flat=args.filter_flat and not args.held_out):
        n_part = len(part["win"])
        rows.append(part)
        done += n_part
        buffered += n_part
        over = time.time() - begin > args.hours * 3600 or done >= args.states
        if buffered >= SHARD or over:
            file = folder / f"{seed}_{done:09d}.npz"
            merged = {k: np.concatenate([r[k] for r in rows]) for k in rows[0]}
            np.savez_compressed(file.with_suffix(".tmp.npz"), **merged)
            file.with_suffix(".tmp.npz").rename(file)
            if args.keep_shards > 0:
                existing = sorted(folder.glob("*[0-9].npz"))
                for old in existing[:-args.keep_shards]:
                    old.unlink(missing_ok=True)
            print(f"{done} states, {done / (time.time() - begin):.1f}/s, value {merged['score'].mean():.3f}", flush=True)
            rows, buffered = [], 0
        if over:
            return


if __name__ == "__main__":
    main()
