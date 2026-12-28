"""Many different battles of the engine at once, to train on: every one with its own party and quest.

    pool = Pool.load()
    env = Battles(Sampler(pool), 512, seed=0)
    while True:
        actions = policy(env.obs, env.mask, env.codes, env.later)
        ends = env.step(actions)          # those that are over; new battles have taken their places already

What the arrays show is the start of the next battle after an end. All of it is known in the game before a turn:

    obs    (n, OBS)                    as the engine gives it, see chaldeas/SPEC.md
    mask   (n, ACTIONS)                1 for each action that is allowed. After pointing at an enemy, something else has to come first
    codes  (n, 6, 5, 2)                the command code on each card of the party: the id of its skill in ce.SkillBook, and of the
                                       skill that it sets off. The place in the party is the "uid" of a unit minus 1, also after
                                       an Order Change: `hand_codes`
    later  (n, WAVES, PLACES, UNIT)    the enemies of the next waves, in the form of the units in `obs`, without buffs
"""
from __future__ import annotations

import os
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any

import numpy as np

import chaldeas as ce
from sheba.deck_builder import battle_score

from . import accounts
from .stages import PLACES, WAVES, Pool, Stage

MAX_TURNS = 30
FULL_SCORE = 140.0  # of battle_score
FRIENDS = 3  # to choose from
TARGETS = slice(450, 456)  # the actions that only point at another enemy
PARTIES = {"rule": 0.5, "random": 0.5}


@dataclass(frozen=True)
class Start:
    """What a battle begins with"""
    stage: Stage
    team: list[accounts.Servant | None]
    mystic_code: tuple[int, int]
    user_level: int = 0
    party: str = ""  # who has chosen the party


@dataclass(frozen=True)
class End:
    index: int
    start: Start
    won: bool
    turns: int
    survivors: int
    progress: float  # the share of all enemy HP that is gone
    score: float  # battle_score / 140


class Sampler:
    """User level -> account -> quest -> party, as in docs/SHEBA_UNIFIED_DESIGN.md.

    held_out: battles to test on, with quests of their own and only with friends and servants that were never trained."""

    def __init__(self, pool: Pool, held_out: bool = False, parties: dict[str, float] | None = None) -> None:
        self.pool, self.held_out, self.parties = pool, held_out, parties or PARTIES
        # A tenth is too few for whole accounts, so the test accounts may have all servants
        self.servants = accounts.servant_pool(None if held_out else False)

    def __call__(self, rng: np.random.Generator) -> Start:
        account = accounts.sample_account(rng, pool=self.servants)
        stage = self.pool.sample(rng, account, self.held_out)
        friends = [accounts.sample_friend(rng, self.servants) for _ in range(FRIENDS if stage.friend else 0)]
        places = stage.own + stage.friend
        party = str(rng.choice(list(self.parties), p=list(self.parties.values())))
        if party == "rule":
            team, code = accounts.best_party(account, friends, stage.enemies, places)
        else:
            team, code = accounts.sample_party(rng, account, friends[0] if friends else None, places)
        return Start(stage, team, code, account.user_level, party)


def hand_codes(obs: np.ndarray, codes: np.ndarray) -> np.ndarray:
    """The command codes of the five cards in the hand: (n, 5, 2), 0 for none."""
    v = ce.view(obs)
    hand, rows = v["hand"], np.arange(len(obs))[:, None]
    place = v["allies"]["uid"][rows, hand["servant"].clip(0, 2)] - 1
    known = (hand["servant"] >= 0) & (hand["card"] >= 0) & (place >= 0) & (place < codes.shape[1])
    return np.where(known[..., None], codes[rows, place.clip(0, codes.shape[1] - 1), hand["card"].clip(0, 4)], 0)


def progress(state: dict[str, Any], stage: Stage) -> float:
    """The share of the HP of all enemies, with all their bars, that is gone in a battle that was not won."""
    wave = state["wave"] - 1
    left = float(sum(map(sum, stage.hp[wave + 1:])))
    for e in filter(None, (*state["enemies"], *state["backupEnemies"])):
        bars = stage.bars[wave].get(str(e["deck"]), ())
        left += max(e["hp"], 0) + sum(bars[e["shift"][0] + 2:])  # it starts at -1, with the first bar
    return min(max(1.0 - left / sum(map(sum, stage.hp)), 0.0), 1.0)


class Battles:
    def __init__(self, sampler: Sampler, n: int, seed: int | None = None, max_turns: int = MAX_TURNS, threads: int = os.cpu_count() or 1) -> None:
        self.sampler, self.max_turns, self.threads = sampler, max_turns, threads
        self._rng = np.random.default_rng(seed)
        self.starts: list[Start] = [None] * n  # type: ignore[list-item]
        self.battles: list[ce.Battle] = [None] * n  # type: ignore[list-item]
        self._pointers = np.zeros(n, np.uintp)
        self.obs = np.zeros((n, ce.OBS), np.int32)
        self.mask = np.zeros((n, ce.ACTIONS), np.uint8)
        self.codes = np.zeros((n, accounts.PARTY, accounts.CARDS, 2), np.int32)
        self.later = np.zeros((n, WAVES, PLACES, ce.UNIT), np.int32)
        self._wave = np.zeros(n, np.int32)
        self._begin(np.arange(n))

    def __len__(self) -> int:
        return len(self.starts)

    def _begin(self, which: np.ndarray) -> None:
        """Puts new battles at these places."""
        for i in which:
            start = self.starts[i] = self.sampler(self._rng)
            self.codes[i] = 0
            for place, servant in enumerate(start.team):
                for card, code in enumerate((servant or {}).get("commandCodeIds", ())):
                    if code:
                        self.codes[i, place, card] = self.sampler.pool.code_skills[code]
            self.battles[i] = ce.Battle(start.stage.key, start.team, start.mystic_code, seed=int(self._rng.integers(2**63)))
            self._pointers[i] = self.battles[i]._p
        self._wave[which] = 0
        self._run(which, np.full(len(which), -1))
        self._show_waves()

    def _run(self, which: np.ndarray, actions: np.ndarray) -> np.ndarray:
        """Only these battles, so that nothing is looked at twice. @return 0 going on, 1 won, 2 lost"""
        pointers, actions = self._pointers[which], np.ascontiguousarray(actions, np.int32)
        results = np.zeros(len(which), np.int32)
        obs, mask = np.empty((len(which), ce.OBS), np.int32), np.empty((len(which), ce.ACTIONS), np.uint8)
        ce._lib.ce_step(pointers.ctypes.data, len(which), actions.ctypes.data, None, results.ctypes.data, obs.ctypes.data,
                        mask.ctypes.data, self.threads)
        self.obs[which], self.mask[which] = obs, mask
        for n in np.flatnonzero(results < 0)[:1]:
            self.battles[which[n]].clone().play(int(actions[n]))  # raises with the reason
            raise ValueError(f"battle {which[n]} refused action {actions[n]}")
        return results

    def _show_waves(self) -> None:
        wave = ce.view(self.obs)["wave"]
        for i in np.flatnonzero(wave != self._wave):
            self.later[i] = self.sampler.pool.later(self.starts[i].stage, int(wave[i]))
        self._wave[:] = wave

    def step(self, actions: Sequence[int] | np.ndarray) -> list[End]:
        """One action number for each battle, see ce.describe."""
        actions = np.asarray(actions)
        if actions.shape != (len(self),):
            raise ValueError(f"actions must have the shape {(len(self),)}")
        results = self._run(np.arange(len(self)), actions)
        # Pointing at one enemy after the other would never end
        pointed = (actions >= TARGETS.start) & (actions < TARGETS.stop)
        self.mask[pointed, TARGETS] = 0
        over = np.flatnonzero((results > 0) | (ce.view(self.obs)["total_turn"] > self.max_turns))
        ends = [self._end(int(i), bool(results[i] == 1)) for i in over]
        if len(over):
            self._begin(over)
        else:
            self._show_waves()
        return ends

    def _end(self, i: int, won: bool) -> End:
        start, state = self.starts[i], self.battles[i].state()
        turns = min(state["total"], self.max_turns)
        survivors = sum(bool(s) and s["hp"] > 0 for s in (*state["allies"], *state["backupAllies"]))
        done = 1.0 if won else progress(state, start.stage)
        score = battle_score(won, turns, survivors, len(start.stage.hp), done) / FULL_SCORE
        return End(i, start, won, turns, survivors, done, score)
