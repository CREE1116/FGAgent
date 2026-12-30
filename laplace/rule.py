"""A simple way to play on the Chaldeas engine: the baseline of the new models, and what plays the battles out for the teacher.

It uses skills as soon as they are ready (those of the mystic code in the last wave), then plays the three cards that hit the
hardest by a rough estimate. It never uses command spells or an Order Change and never points at an enemy.
"""
from __future__ import annotations

from functools import lru_cache

import numpy as np

import chaldeas as ce

from . import accounts

CARDS, SKILLS, MASTER, SPELL = 336, slice(336, 417), slice(417, 444), 444
TRIPLES = np.array([ce.describe(i)[1:] for i in range(CARDS)])
TYPE = np.array([0.0, 1.0, 1.5, 0.8] + [1.0] * 12)  # arts, buster, quick
PLACE = np.array([1.0, 1.2, 1.4])  # the later card hits harder
NP = 5.0  # what a noble phantasm is worth in cards


@lru_cache(maxsize=1)
def _relation() -> np.ndarray:
    out = np.ones((512, 512), np.float32)
    for a, row in accounts._data()["relation"].items():
        for b, x in row.items():
            if a < 512 and b < 512:
                out[a, b] = x
    return out


def card_scores(obs: np.ndarray) -> np.ndarray:
    """(n, 336): roughly the damage of each choice of three cards, 1 being a usual one"""
    v = ce.view(obs)
    rows = np.arange(len(obs))[:, None]
    allies, enemies, hand = v["allies"], v["enemies"], v["hand"]
    alive = enemies["exists"] > 0
    aim = np.where(alive[rows[:, 0], v["enemy_target"].clip(0, 5)], v["enemy_target"].clip(0, 5), alive.argmax(1))
    power = allies["atk"] * _relation()[allies["class"].clip(0, 511), enemies["class"][rows[:, 0], aim].clip(0, 511)[:, None]] + 1.0
    power = power / power.max(1, keepdims=True)
    owner = np.concatenate([hand["servant"].clip(0, 2), np.tile(np.arange(3), (len(obs), 1))], 1)
    kind = np.concatenate([hand["type"], allies["np_card"]], 1).clip(0, 15)
    worth = TYPE[kind] * power[rows, owner]
    worth[:, :5] *= 1 + hand["crit"] / 100
    worth[:, 5:] *= NP * (1 + 0.25 * (allies["np_all"] > 0) * (alive.sum(1, keepdims=True) - 1))
    own, col = owner[:, TRIPLES], kind[:, TRIPLES]
    chain = lambda x: (x[..., 0] == x[..., 1]) & (x[..., 1] == x[..., 2])  # noqa: E731
    bonus = 1.0 * chain(own) + 0.6 * chain(col) + 0.3 * (col[..., 0] == 2)
    return (worth[:, TRIPLES] * PLACE).sum(-1) + bonus


def _skill_scores(obs: np.ndarray) -> np.ndarray:
    """(n, 81): the first skill first, on the ally who hits hardest"""
    atk = ce.view(obs)["allies"]["atk"]
    target = atk / (atk.max(1, keepdims=True) + 1.0)
    order = -np.arange(9).repeat(9) * 10.0
    return order + target[:, np.tile(np.arange(3).repeat(3), 9)] * 5 - np.tile(np.arange(3), 27)


def act(obs: np.ndarray, mask: np.ndarray, rng: np.random.Generator, noise: float = 0.0) -> np.ndarray:
    """One action for each battle. `noise`: 0 always takes the best one by the rule."""
    v, ok = ce.view(obs), mask > 0
    out = np.where(ok[:, :CARDS], card_scores(obs) + (noise * rng.gumbel(size=(len(obs), CARDS)) if noise else 0), -np.inf).argmax(1)
    no_cards = ~ok[:, :CARDS].any(1)
    out[no_cards] = ok[no_cards].argmax(1)
    last = v["wave"] >= v["waves"]
    master = ok[:, MASTER].copy()
    master[:, 18:] &= ~_is_order_change(ok)[:, None]
    use = last & master.any(1)
    out[use] = MASTER.start + master[use].argmax(1)
    use = ok[:, SKILLS].any(1)
    out[use] = SKILLS.start + np.where(ok[use, SKILLS], _skill_scores(obs[use]), -np.inf).argmax(1)
    return out


def _is_order_change(ok: np.ndarray) -> np.ndarray:
    """Whether the third skill of the mystic code swaps servants: then it has a choice for each servant behind."""
    return ok[:, MASTER.start + 18:MASTER.stop].reshape(-1, 3, 3)[:, :, 1:].any((1, 2))
