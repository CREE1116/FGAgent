"""Finds habits of the battle model that cost turns or wins, without knowing beforehand what to look for.

The model plays battles in the simulator. At some of its decisions everything else that it could have done is tried as well, and each
time the model plays the battle to its end, several times with other dice. If the same kind of action is better again and again where
the model did something else, that is a habit worth a look: "never brings in the sixth servant", or "uses this skill too early".

Half of the battles choose the best alternative and the other half say how good it is, and then the other way round. Otherwise
luck alone would always find something better.
"""
from __future__ import annotations

import itertools
import json
import os
import time
from collections import defaultdict
from collections.abc import Iterator, Sequence
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

import numpy as np

ROOT = Path(__file__).resolve().parent.parent.parent
MODEL = ROOT / "android/app/src/main/assets/ai/fgo_sim_token_v1_best.onnx"  # the one that is in the app

MASTER, CHANGE, TARGET, CARD, NP, ACTIONS = 27, 36, 45, 48, 53, 56
FRONT = 3
TURN_COST = 0.03  # a turn more is as bad as winning 3% less often
MIN_BATTLES = 6  # fewer say nothing about a habit
KINDS = ("supports", "front", "story", "newbie", "normal", "farm")


# -- battles ----------------------------------------------------------------------------------------

def scenario(kind: str, number: int) -> dict[str, Any]:
    """What to make the `FGOSimEnv` of a battle with. The same number is always the same battle."""
    from laplace import bench_double_support as double
    from simulator import equip_ce
    from simulator.quests import STORY_QUESTS, load_quest, load_quest_rules

    rng = np.random.default_rng(70_000 + number)
    if kind in ("supports", "front"):
        # The benchmark always has the useful one in the same place, which hides what the model does with the others. "front" has
        # the one from the reserve in the front line, where a friend stands
        _, kwargs = double.make_double_support_battle(rng, mc_key=double.OC_MYSTIC_CODES[number % 3])
        party = kwargs["custom_party"]
        if kind == "front":
            party[FRONT - 1], party[FRONT] = party[FRONT], party[FRONT - 1]
        kwargs["custom_party"] = party[:FRONT] + [party[FRONT + i] for i in rng.permutation(len(party) - FRONT)]
        return kwargs
    if kind == "story":
        from laplace.exp_distill_probe import _draft_sheba_party

        key = list(STORY_QUESTS)[number % len(STORY_QUESTS)]
        rules = load_quest_rules(key)
        party, ces = _draft_sheba_party(key, seed=900 + number)
        return dict(
            custom_party=[equip_ce(s, ce) if ce else s for s, ce in zip(party, ces, strict=True)],
            custom_waves=load_quest(key), custom_field_traits=rules["field_traits"],
            disable_order_change=rules["disable_order_change"], rich_obs=True,
        )
    common = dict(rich_obs=True, mystic_code_key=double.OC_MYSTIC_CODES[number % 3])
    if kind == "newbie":
        return common | dict(pool_mode="atlas_na_train", newbie_prob=1.0)
    return common | dict(pool_mode="atlas_na_unseen", fixed_total_waves=3, ce_prob=0.8, farming_prob=float(kind == "farm"))


# -- the model, as the app asks it ------------------------------------------------------------------

class AppPolicy:
    """@param votes whether an Order Change is decided over all orders of the reserve, as `AiBattleDecider.orderChange` does it"""

    def __init__(self, model: str | Path = MODEL, votes: bool = True) -> None:
        import onnxruntime as ort

        options = ort.SessionOptions()
        options.intra_op_num_threads = options.inter_op_num_threads = 1  # there is one process for each core
        self.session = ort.InferenceSession(str(model), options, providers=["CPUExecutionProvider"])
        self.votes = votes

    def logits(self, observations: Sequence[np.ndarray], masks: Sequence[np.ndarray]) -> np.ndarray:
        return self.session.run(["masked_logits"], {
            "obs": np.stack(observations).astype(np.float32), "action_mask": np.stack(masks).astype(np.float32)})[0]

    def choose(self, envs: Sequence[Any], masks: Sequence[np.ndarray]) -> list[int]:
        actions = [int(a) for a in self.logits([e.observe() for e in envs], masks).argmax(1)]
        if not self.votes:
            return actions
        return [self._change(e, m) if CHANGE <= a < TARGET and len(e.eng.reserve) > 1 else a
                for e, m, a in zip(envs, masks, actions, strict=True)]

    def _change(self, env: Any, mask: np.ndarray) -> int:
        reserve = list(env.eng.reserve)
        orders = list(itertools.permutations(range(len(reserve))))
        observations, masks = [], []
        for order in orders:
            env.eng.reserve[:] = [reserve[i] for i in order]
            observations.append(env.observe())
            now = np.zeros(ACTIONS, dtype=bool)
            now[CHANGE:TARGET] = env.action_masks()[CHANGE:TARGET]
            masks.append(now)
        env.eng.reserve[:] = reserve
        votes = np.zeros(ACTIONS)
        for order, now, logits in zip(orders, masks, self.logits(observations, masks), strict=True):
            chances = np.where(now, np.exp(logits - logits[now].max()), 0)
            best = int(chances.argmax())
            front, place = divmod(best - CHANGE, FRONT)
            votes[CHANGE + front * FRONT + order[place]] += chances[best] / chances.sum()
        return int(np.where(mask, votes, -1).argmax())


# -- what an action is ------------------------------------------------------------------------------

def tags(env: Any, action: int) -> list[str]:
    """What this action has in common with others, from the kind to the very servant. Habits are looked for in each of these."""
    eng = env.eng

    def skill(who: str, it: Any) -> list[str]:
        effects = sorted({e.effect_type.name for e in it.effects})
        return [f"effect {e}" for e in effects] + [who]

    if action < MASTER:
        slot, number = action // 9, action % 9 // 3
        servant = eng.party[slot]
        ready = ["with NP ready" if servant.np >= 100 else "with NP not ready"]
        name = f"{servant.name}: skill {number + 1}"
        return ["servant skill", f"skill at place {slot + 1}", f"{name} {ready[0]}", *skill(name, servant.skills[number])]
    if action < CHANGE:
        number = (action - MASTER) // 3
        return ["master skill", *skill(f"{eng.mystic_code.name}: skill {number + 1}", eng.mystic_code.skills[number])]
    if action < TARGET:
        front, place = divmod(action - CHANGE, FRONT)
        return ["Order Change", f"Order Change with place {place + 4}", f"Order Change brings {eng.reserve[place].name}",
                f"Order Change removes place {front + 1}"]
    if action < CARD:
        return ["target"]
    if action < NP:
        return ["card"]
    slot = action - NP
    return ["Noble Phantasm", f"Noble Phantasm at place {slot + 1}", f"Noble Phantasm of {eng.party[slot].name}"]


def kind_of(action: int) -> str:
    starts = ((NP, "NP"), (CARD, "card"), (TARGET, "target"), (CHANGE, "change"), (MASTER, "master"), (0, "skill"))
    return next(name for start, name in starts if action >= start)


def _some_of_each(kinds: Sequence[str], count: int, rng: np.random.Generator) -> list[int]:
    """In turns one of each kind: an Order Change comes once in a battle and would hardly ever be among a few random ones"""
    left = defaultdict(list)
    for i in rng.permutation(len(kinds)):
        left[kinds[i]].append(int(i))
    names = [str(n) for n in rng.permutation(sorted(left))]
    if "change" in names:  # the rarest first
        names.insert(0, names.pop(names.index("change")))
    turns = [i for row in itertools.zip_longest(*(left[n] for n in names)) for i in row if i is not None]
    return sorted(turns[:count])


def same_use(action: int) -> set[int]:
    """The action with every target that it can have: to hold back a skill means none of them."""
    if action < CHANGE:
        first = action - action % 3
        return {first, first + 1, first + 2}
    return set(range(CHANGE, TARGET)) if action < TARGET else {action}


# -- trying everything else -------------------------------------------------------------------------

@dataclass
class Decision:
    """One of the decisions of the model. @param gains of each alternative, once from each half of the battles"""
    kind: str
    number: int
    turn: int
    step: int
    did: list[str]
    value: float
    options: list[tuple[list[str], tuple[float, float]]] = field(default_factory=list)


def outcome(env: Any) -> float:
    eng = env.eng
    if eng.state == "win":
        return 1.0 - TURN_COST * eng.turn
    waves = [sum(e.max_hp + sum(e.break_bars) for e in w) for w in eng.waves]
    left = sum(waves[eng.wave_idx + 1:]) + sum(
        e.hp + sum(e.break_bars[e.bars_broken:]) for e in eng.enemies if e.alive)
    return 0.2 * (1 - min(left / max(sum(waves), 1), 1.0))


class Run:
    """@param action first, `None` = what the model wants. @param without actions that are left out for the rest of this turn"""

    def __init__(self, env: Any, action: int | None, without: set[int]) -> None:
        self.env, self.action, self.without, self.turn = env, action, without, env.eng.turn

    def mask(self) -> np.ndarray:
        mask = self.env.action_masks()
        if self.without and self.env.eng.turn == self.turn:
            some = mask.copy()
            some[list(self.without)] = False
            if some.any():
                return some
        return mask


def play(policy: AppPolicy, runs: list[Run]) -> None:
    """All side by side, so that the model answers for all of them at once"""
    for run in runs:
        if run.action is not None:
            run.env.step(run.action)
    while going := [r for r in runs if not r.env.over]:
        masks = [r.mask() for r in going]
        for run, action in zip(going, policy.choose([r.env for r in going], masks), strict=True):
            run.env.step(action)


def examine(policy: AppPolicy, kind: str, number: int, decisions: int, battles: int) -> tuple[list[Decision], bool, int]:
    """One battle. @return some of its decisions with all that could have been done instead, whether it was won, and its turns"""
    from env.fgo_sim_env import FGOSimEnv
    from laplace.lookahead import _PlanEnv

    real = FGOSimEnv(enable_logging=False, **scenario(kind, number))
    real.reset(seed=70_000 + number)
    real.damage_roll_floor = None  # fair dice, also for all copies
    env = _PlanEnv.fork(real, (number, 0))
    seen: list[tuple[Any, int, np.ndarray]] = []
    while not env.over:
        mask = env.action_masks()
        action = policy.choose([env], [mask])[0]
        # Which of the cards comes first says little, but whether a Noble Phantasm goes does
        if (mask[:CARD].any() or mask[NP:].any()) and not (action >= CARD and env.selected_cards):
            seen.append((_PlanEnv.fork(env, (number, 0)), action, mask))
        env.step(action)
    chosen = _some_of_each([kind_of(action) for _, action, _ in seen], decisions, np.random.default_rng(number))
    found = []
    for step in chosen:
        root, action, mask = seen[step]
        futures = []
        for k in range(battles):
            future = _PlanEnv.fork(root, (number, int(step), k + 1))
            deck = future.eng._deck
            future.eng._deck = [deck[i] for i in future.eng.rng.permutation(len(deck))]
            futures.append(future)
        first: list[tuple[list[str], int | None, set[int]]] = [(tags(root, action), action, set())]
        for other in np.flatnonzero(mask):
            if other != action and not (CARD <= other < NP):
                first.append((tags(root, int(other)), int(other), set()))
        if action < TARGET:
            first.append((["hold it back"], None, same_use(action)))
        elif action >= NP:
            first.append((["hold it back"], None, {action}))
        runs = [Run(_PlanEnv.fork(future, future.scenario), start, without)
                for _, start, without in first for future in futures]
        play(policy, runs)
        values = np.array([outcome(r.env) for r in runs]).reshape(len(first), battles)
        gains = values - values[0]
        half = battles // 2
        found.append(Decision(kind, number, root.eng.turn, int(step), first[0][0], float(values[0].mean()), [
            (names, (float(g[:half].mean()), float(g[half:].mean()))) for (names, _, _), g in zip(first[1:], gains[1:], strict=True)]))
    return found, env.eng.state == "win", env.eng.turn


# -- habits -----------------------------------------------------------------------------------------

@dataclass
class Habit:
    """
    @param gain how much better the best alternative is on average, in wins (a turn is `TURN_COST`), and [error] of that
    @param used how often it was done where it could be
    """
    name: str
    gain: float
    error: float
    decisions: int
    battles: int
    used: float
    instead: str
    example: str
    cases: frozenset[tuple[str, int, int]] = frozenset()

    @property
    def certainty(self) -> float:
        return self.gain / max(self.error, 1e-9)


Option = tuple[list[str], tuple[float, float]]


def _best(options: Sequence[Option], half: int) -> Option:
    """Where nothing looks better the model would be left alone, so that brings nothing"""
    return max([*options, ([], (0.0, 0.0))], key=lambda option: option[1][half])


def _habit(name: str, cases: list[tuple[Decision, float, str]], used: float) -> Habit | None:
    by_battle = defaultdict(list)
    for decision, gain, _ in cases:
        by_battle[decision.kind, decision.number].append(gain)
    if len(by_battle) < MIN_BATTLES:
        return None
    # Decisions of one battle are no independent ones
    means = np.array([np.mean(v) for v in by_battle.values()])
    instead: dict[str, float] = defaultdict(float)
    for _, gain, other in cases:
        instead[other] += gain
    worst = max(cases, key=lambda case: case[1])[0]
    return Habit(name, float(means.mean()), float(means.std(ddof=1) / len(means) ** 0.5), len({(d.kind, d.number, d.step) for d, _, _ in cases}), len(means),
                 used, max(instead, key=instead.__getitem__), f"{worst.kind} {worst.number}, turn {worst.turn}",
                 frozenset((d.kind, d.number, d.step) for d, _, _ in cases))


def habits(decisions: Sequence[Decision]) -> tuple[list[Habit], list[Habit]]:
    """@return what it does though something else is better, and what would have been the best but was not done. The most certain
    first.

    The best one is chosen by one half of the battles and measured by the other half. What was not done is only judged where it
    looks best, as an Order Change in any odd moment is of course a bad one, and against the best of all that is not called the same.
    Otherwise one of two that are equally good would look like a mistake that is made again and again."""
    done, left = defaultdict(list), defaultdict(list)
    could, did = defaultdict(int), defaultdict(int)
    for decision in decisions:
        there = {name for names, _ in decision.options for name in names}
        for name in decision.did:
            did[name] += 1
        for name in there.union(decision.did):
            could[name] += 1
        for half, other in ((0, 1), (1, 0)):
            for name in decision.did:
                names, gains = _best([o for o in decision.options if name not in o[0]], half)
                done[name].append((decision, gains[other], names[-1] if names else "the same"))
            names, gains = _best(decision.options, half)
            for name in set(names).difference(decision.did):
                rival, its_gains = _best([o for o in decision.options if name not in o[0]], half)
                left[name].append((decision, gains[other] - its_gains[other], rival[-1] if rival else decision.did[-1]))

    def rank(cases: dict[str, list]) -> list[Habit]:
        all_ = [_habit(name, case, did[name] / could[name]) for name, case in cases.items()]
        return sorted((h for h in all_ if h and h.gain > 0), key=lambda h: -h.certainty)
    return rank(done), rank(left)


def _work(job: tuple[str, int, int, int, str, bool]) -> tuple[str, list[Decision], bool, int]:
    kind, number, decisions, battles, model, votes = job
    global _policy
    if _policy is None:
        _policy = AppPolicy(model, votes)
    return kind, *examine(_policy, kind, number, decisions, battles)


_policy: AppPolicy | None = None


def search(kinds: Sequence[str] = KINDS, *, minutes: float = 1.0, decisions: int = 4, battles: int = 8, model: str | Path = MODEL,
           votes: bool = True, first: int = 0, workers: int | None = None) -> tuple[list[Decision], dict[str, list[tuple[bool, int]]]]:
    """Plays until the time is over. @return the decisions, and of each kind of battle how they ended"""
    workers = workers or max((os.cpu_count() or 2) - 2, 1)
    end = time.monotonic() + minutes * 60
    found: list[Decision] = []
    ends: dict[str, list[tuple[bool, int]]] = defaultdict(list)

    def jobs() -> Iterator[tuple]:
        for number in itertools.count(first):
            for kind in kinds:
                yield kind, number, decisions, battles, str(model), votes

    with ProcessPoolExecutor(workers) as pool:
        more, going = jobs(), []
        while going or time.monotonic() < end:
            while len(going) < workers + 2 and time.monotonic() < end:
                going.append(pool.submit(_work, next(more)))
            kind, some, won, turns = going.pop(0).result()
            found += some
            ends[kind].append((won, turns))
    return found, dict(ends)


def _once(found: Sequence[Habit]) -> list[Habit]:
    """Without those that say the same again, e.g. the effect of a skill that is there already"""
    kept: list[Habit] = []
    for habit in found:
        if not any(len(habit.cases & other.cases) >= 0.8 * len(habit.cases | other.cases) for other in kept):
            kept.append(habit)
    return kept


def report(decisions: Sequence[Decision], ends: dict[str, list[tuple[bool, int]]], *, certainty: float = 2.5, gain: float = 0.01,
           count: int = 15) -> str:
    """For people. A gain is given in turns."""
    lines = ["전투 " + ", ".join(
        f"{kind} {len(e)}판(승률 {np.mean([w for w, _ in e]):.0%}, {np.mean([t for _, t in e]):.1f}턴)" for kind, e in ends.items())
        + f". 고른 순간 {len(decisions)}번"]
    usual = [gains[b] for d in decisions if d.options for a, b in ((0, 1), (1, 0)) for _, gains in [_best(d.options, a)]]
    lines.append(f"한 번 고를 때마다 평균 {np.mean(usual or [0]) / TURN_COST:.1f}턴을 놓침. 이보다 훨씬 큰 것이 버릇입니다")
    done, left = habits(decisions)
    for title, word, some in (("하지 않는 게 나았던 행동", "더 나은 것", done), ("안 했지만 하는 게 나았던 행동", "그다음으로 좋은 것", left)):
        sure = _once([h for h in some if h.certainty >= certainty and h.gain >= gain])
        lines += ["", f"## {title}: {len(sure)}가지"]
        lines += [f"- {h.name}: 평균 {h.gain / TURN_COST:.1f}턴 이득(±{h.error / TURN_COST:.1f}), {h.battles}판 {h.decisions}번, "
                  f"할 수 있을 때 {h.used:.0%} 함. {word}: {h.instead}. 예: {h.example}" for h in sure[:count]]
    return "\n".join(lines)


def load(path: Path) -> list[Decision]:
    rows = (json.loads(line) for line in path.read_text(encoding="utf-8").splitlines())
    return [Decision(**row | {"options": [(names, tuple(gains)) for names, gains in row["options"]]}) for row in rows]


def save(path: Path, decisions: Sequence[Decision]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(json.dumps(asdict(d), ensure_ascii=False) for d in decisions), encoding="utf-8")
