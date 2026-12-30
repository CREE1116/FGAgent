"""Random accounts of the Korean server, and parties of them for `chaldeas.Battle`.

    rng = np.random.default_rng(0)
    account = sample_account(rng)
    team, mystic_code = sample_party(rng, account, sample_friend(rng))
    battle = ce.Battle(quest, team, mystic_code)

What exists on the Korean server, what it costs and which skills are out there comes from the game data of the engine
(chaldeas/tools/fetch_data.py). How far a player of some level has got (`MAIN_LEVEL`, the odds in `sample_account`) are
guesses, to be corrected with real accounts. Command codes are on the servants as "commandCodeIds", one place for each of the
five cards. Card enhancements and class boards are left out: the account reader does not know them.
"""
from __future__ import annotations

import json
import zlib
from collections import Counter
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path
from typing import Any

import numpy as np

DATA = Path(__file__).resolve().parents[1] / "chaldeas" / "data"
REGION = "KR"
MASH = 800100  # every account has her
STARTER_MYSTIC_CODE = 1
FRONT, PARTY = 3, 6
CARDS = 5  # of a servant, each with a place for a command code
MAX_USER_LEVEL = 160  # above it the party cost hardly grows
MAIN_LEVEL = (1, 30, 60, 100, 150), (10, 38, 58, 78, 90)  # user level -> usual level of the main servants
SERVANT_RARITY = {0: 0.02, 1: 0.12, 2: 0.14, 3: 0.37, 4: 0.25, 5: 0.10}
CE_RARITY = {1: 0.05, 2: 0.10, 3: 0.55, 4: 0.20, 5: 0.10}
CODE_RARITY = {1: 0.05, 2: 0.05, 3: 0.50, 4: 0.25, 5: 0.15}
# The others are fodder, or portraits, bond and Valentine's craft essences. So are those that stay at Lv.1.
CE_KINDS = {None, "svtEquipEvent", "svtEquipEventReward", "svtEquipManaExchange"}

Servant = dict[str, Any]  # as chaldeas.servant gives it


@dataclass(frozen=True)
class Account:
    user_level: int
    cost_limit: int
    servants: list[Servant]  # the main ones first
    ces: list[dict[str, Any]]  # as "equip1" of a servant
    mystic_codes: list[tuple[int, int]]  # (id, level)


def _rows(name: str) -> list[dict[str, Any]]:
    files = sorted(DATA.glob(f"{name}.*.json")) or [DATA / f"{name}.json"]
    return [row for f in files for row in json.loads(f.read_text(encoding="utf-8"))]


@lru_cache(maxsize=1)
def _data() -> dict[str, Any]:
    maps = [json.loads(f.read_text(encoding="utf-8")) for f in (*sorted(DATA.glob("mappingData.*.json")), DATA / "mappingPatch.json")]
    released = lambda key: {i for m in maps for i in m.get(key, {}).get(REGION, ())}  # noqa: E731

    def priorities(key: str) -> dict[int, dict[int, int]]:
        out: dict[int, dict[int, int]] = {}
        for m in maps:  # the patch is last and wins
            for svt, regions in m.get(key, {}).items():
                out.setdefault(int(svt), {}).update({int(i): p for i, p in regions.get(REGION, {}).items()})
        return out

    const, entities, codes = json.loads((DATA / "constData.json").read_text(encoding="utf-8")), released("entity_release"), released("mc_release")
    return {
        "servants": {s["id"]: s for s in _rows("servants")
                     if s["id"] in entities and s["collectionNo"] and s.get("type") != "enemyCollectionDetail"},
        "ces": {c["id"]: c for c in _rows("craftEssences") if c["id"] in entities and c.get("flag") in CE_KINDS and c["lvMax"] > 1},
        "mystic_codes": sorted(m["id"] for m in _rows("mysticCodes") if m["id"] in codes),
        "codes": {c["id"]: c for c in _rows("commandCodes") if c["id"] in released("cc_release")},
        "relation": {int(a): {int(b): x / 1000 for b, x in row.items()} for a, row in const["classRelation"].items()},
        "np_flags": {t["id"]: t.get("effectFlags", ()) for t in _rows("baseTds")},
        "skills": priorities("skill_priority"), "nps": priorities("td_priority"),
        "cost": {int(level): row["maxCost"] for level, row in const["userLevel"].items()},
        "hidden": {int(i): h for i, h in const["svtLimitHides"].items()},
    }


@lru_cache(maxsize=3)
def servant_pool(held_out: bool | None = None) -> tuple[int, ...]:
    """The servants of the Korean server. A tenth is held out: True gives those, False the others, None all.

    Mash is never held out."""
    return tuple(i for i in sorted(_data()["servants"])
                 if held_out is None or (i != MASH and zlib.crc32(str(i).encode()) % 10 == 0) == held_out)


def party_cost(team: Sequence[Servant | None]) -> int:
    """What a party costs. A friend is free, with the craft essence."""
    d = _data()
    return sum(d["servants"][s["svtId"]]["cost"] + (d["ces"][s["equip1"]["id"]]["cost"] if s.get("equip1") else 0)
               for s in team if s and s.get("supportType") != "friend")


def _newest(options: list[dict[str, Any]], priority: dict[int, int], hidden: set[int], limit: int, quests: int) -> int | None:
    """The best skill or noble phantasm that is out and unlocked, after `quests` of the quests that upgrade it."""
    usable = sorted((o for o in options if o["id"] in priority and o["id"] not in hidden and o.get("condLimitCount", 0) <= limit),
                    key=lambda o: priority[o["id"]])
    found = None
    for o in usable:
        if o.get("condQuestId"):
            if quests <= 0:
                break
            quests -= 1
        found = o["id"]
    return found


def make_servant(id: int, level: int, limit: int, skill_levels: Sequence[int], np_level: int = 1, *,
                 quests: Sequence[int] = (9, 9, 9, 9), fou: int = 0, appends: Sequence[int] = (0,) * 5,
                 codes: Sequence[int | None] = (None,) * CARDS) -> Servant:
    """A servant as on the Korean server. `limit`: ascensions, 0 to 4. `quests`: how many of the quests that upgrade
    skill 1, 2, 3 and the noble phantasm are done. A locked skill is None. `codes`: ids of the command codes on the cards."""
    d = _data()
    svt = d["servants"][id]
    hides = [h for h in d["hidden"].get(id, ()) if limit in h["limits"] or -1 in h["limits"]]
    skills = [_newest([s for s in svt["skills"] if s["num"] == n], d["skills"][id],
                      {i for h in hides for i in h.get("activeSkills", {}).get(str(n), ())}, limit, quests[n - 1]) for n in (1, 2, 3)]
    np_id = _newest([t for t in svt["noblePhantasms"] if t.get("num", 1) == 1], d["nps"][id],
                    {i for h in hides for i in h.get("tds", ())}, limit, quests[3])
    return {"svtId": id, "limitCount": limit, "lv": level, "skillIds": skills, "skillLvs": [int(n) for n in skill_levels],
            "tdId": np_id, "tdLv": np_level, "atkFou": fou, "hpFou": fou, "appendLvs": [int(n) for n in appends],
            "commandCodeIds": list(codes)}


def servants() -> dict[int, dict[str, Any]]:
    """Of the Korean server, by id"""
    return _data()["servants"]


def command_codes() -> dict[int, dict[str, Any]]:
    """The command codes of the Korean server by id"""
    return _data()["codes"]


def _choose(rng: np.random.Generator, rows: dict[int, dict[str, Any]], ids: Sequence[int], n: int, share: dict[int, float], *,
            replace: bool = False) -> list[int]:
    """`n` ids, where each rarity comes up by its share, however many of it there are."""
    rarity = [rows[i]["rarity"] for i in ids]
    many = Counter(rarity)
    p = np.array([share[r] / many[r] for r in rarity])
    return [int(i) for i in rng.choice(ids, size=n if replace else min(n, len(ids)), replace=replace, p=p / p.sum())]


def _codes(rng: np.random.Generator, odds: float) -> list[int | None]:
    """Most servants have none. The others have them on about half of their cards."""
    if rng.random() >= odds:
        return [None] * CARDS
    codes = _data()["codes"]
    return [i if rng.random() < 0.5 else None for i in _choose(rng, codes, list(codes), CARDS, CODE_RARITY)]


def _grown(rng: np.random.Generator, id: int, level: float, main: bool, user_level: int) -> Servant:
    svt = _data()["servants"][id]
    lv = int(np.clip(level, 1, svt["lvMax"]))
    caps = svt["ascensionAdd"]["lvMax"]["ascension"]
    limit = next(i for i in range(5) if lv <= caps[str(i)])  # the least it takes for this level
    if limit < 4 and lv == caps[str(limit)]:
        limit += int(rng.random() < 0.5)
    trained = 9 * lv / svt["lvMax"] * rng.uniform(0.3, 1.1)
    skill_levels = np.clip(np.round(rng.normal(trained, 1.0, 3)), 1, 10)
    # Most of these quests want the last ascension. Those of Mash come with the story.
    done = min(user_level / 120, 0.95) if limit == 4 or id == MASH else 0.0
    odds = [0.8, 0.12, 0.05, 0.03] if svt["rarity"] > 3 else [0.35, 0.25, 0.15, 0.25]
    appends = [int(rng.integers(1, 11)) if main and user_level > 80 and rng.random() < p else 0 for p in (0.05, 0.3, 0.05, 0.05, 0.1)]
    return make_servant(id, lv, limit, skill_levels, 1 if id == MASH else int(rng.choice([1, 2, 3, 5], p=odds)),
                        quests=rng.binomial(2, done, 4), fou=min(int(lv * rng.uniform(0, 12)) // 10 * 10, 1000), appends=appends,
                        codes=_codes(rng, user_level / 400 if main else 0))


def _craft_essence(rng: np.random.Generator, id: int, user_level: int) -> dict[str, Any]:
    ce = _data()["ces"][id]
    full = bool(rng.random() < (0.3 if ce["rarity"] < 4 else 0.1))
    cap = ce["ascensionAdd"]["lvMax"]["ascension"]["4" if full else "0"]
    return {"id": id, "limitBreak": full, "lv": int(np.clip(round(cap * rng.uniform(0.2, 0.3 + user_level / 100)), 1, cap))}


def sample_account(rng: np.random.Generator, user_level: int | None = None, pool: Sequence[int] | None = None) -> Account:
    """A player of the Korean server, by default of any level and without the servants that are held out for tests."""
    d = _data()
    user = int(rng.integers(1, MAX_USER_LEVEL + 1)) if user_level is None else user_level
    level, main = float(np.interp(user, *MAIN_LEVEL)), int(rng.integers(5, 9))
    others = [i for i in (servant_pool(False) if pool is None else pool) if i != MASH]
    ids = _choose(rng, d["servants"], others, int(rng.integers(8, 15 + user // 10)), SERVANT_RARITY)
    ids.insert(int(rng.integers(0, len(ids) + 1)), MASH)
    servants = [_grown(rng, i, rng.normal(level, 0.12 * level) if n < main else level * rng.uniform(0.05, 0.8), n < main, user)
                for n, i in enumerate(ids)]
    ces = _choose(rng, d["ces"], list(d["ces"]), int(rng.integers(1, 6 + user // 6)), CE_RARITY, replace=True)
    codes = [(m, int(np.clip(round(rng.normal(user / 12, 1.5)), 1, 10))) for m in d["mystic_codes"]
             if m == STARTER_MYSTIC_CODE or rng.random() < user / 250]
    return Account(user, d["cost"][user], servants, [_craft_essence(rng, i, user) for i in ces], codes)


def sample_friend(rng: np.random.Generator, pool: Sequence[int] | None = None) -> Servant:
    """A servant of a friend: 4 or 5 stars, Lv.80 to 120, everything upgraded, mostly with a craft essence."""
    d = _data()
    ids = [i for i in (servant_pool(False) if pool is None else pool) if d["servants"][i]["rarity"] >= 4 and i != MASH]
    level = int(rng.choice([80, 90, 100, 110, 120], p=[0.15, 0.25, 0.2, 0.1, 0.3]))
    friend = make_servant(int(rng.choice(ids)), level, 4, [min((level + 5) // 10, 10)] * 3, int(rng.integers(1, 6)),
                          fou=1000, appends=(0, 10, 0, 0, 0), codes=_codes(rng, 0.3)) | {"supportType": "friend"}
    if rng.random() < 0.8:
        ces = [i for i, ce in d["ces"].items() if ce["rarity"] >= 4]
        friend["equip1"] = _craft_essence(rng, int(rng.choice(ces)), 160)
    return friend


def main_level(account: Account) -> float:
    """How far the servants are who do the fighting"""
    return float(np.mean(sorted(s["lv"] for s in account.servants)[-5:]))


Team = tuple[list[Servant | None], tuple[int, int]]  # six places, mystic code


def _fill(account: Account, servants: Iterable[Servant], ces: Iterable[dict[str, Any]], places: int, order: Callable[[int], Sequence[int]]) -> list[Servant]:
    """The first ones that fit into the party cost. `order(n)`: which of n servants get the craft essences, the first one first."""
    party: list[Servant] = []
    left = account.cost_limit
    for servant in servants:
        if len(party) < places and (cost := party_cost([servant])) <= left:
            party.append(dict(servant))  # a copy, which can take a craft essence
            left -= cost
    free = list(order(len(party)))
    for ce in ces:
        if free and (cost := _data()["ces"][ce["id"]]["cost"]) <= left:
            party[free.pop(0)]["equip1"] = ce
            left -= cost
    return party


def sample_party(rng: np.random.Generator, account: Account, friend: Servant | None = None, places: int = PARTY) -> Team:
    """A random party within the party cost. Raised servants come up more often.

    The friend is somewhere in the front line. `places`: how many servants the quest allows, with the friend."""
    levels = np.array([s["lv"] for s in account.servants], float)
    order = rng.choice(len(levels), size=len(levels), replace=False, p=levels / levels.sum())
    party = _fill(account, (account.servants[i] for i in order), (account.ces[i] for i in rng.permutation(len(account.ces))),
                  places - (friend is not None), rng.permutation)
    if friend is not None:
        party.insert(int(rng.integers(0, min(FRONT, len(party) + 1))), friend)
    return [*party, *[None] * (PARTY - len(party))], account.mystic_codes[int(rng.integers(len(account.mystic_codes)))]


def strength(servant: Servant, enemies: Sequence[tuple[int, float, int]]) -> float:
    """Roughly how much damage a servant does. `enemies`: (class id, HP, how many are in its wave) of each.

    shortcut: supporters count for nothing but their own attack. Sheba is to choose better than this."""
    d = _data()
    svt = d["servants"][servant["svtId"]]
    attack = svt["atkBase"] + (svt["atkMax"] - svt["atkBase"]) * servant["lv"] / svt["lvMax"] + servant["atkFou"]
    relation, hits = d["relation"].get(svt["classId"], {}), d["np_flags"].get(servant["tdId"], ())
    total = sum(hp for _, hp, _ in enemies) or 1
    against = sum(relation.get(c, 1.0) * hp * (1 + (0.5 * min(n, 3) if "attackEnemyAll" in hits else 0.8 if "attackEnemyOne" in hits else 0) * (1 + servant["tdLv"] / 10))
                  for c, hp, n in enemies) / total
    return attack * (against or 1.0) * (1 + sum(servant["skillLvs"]) / 60)


def best_party(account: Account, friends: Sequence[Servant], enemies: Sequence[tuple[int, float, int]], places: int = PARTY) -> Team:
    """The party of a simple rule: the strongest ones for these enemies (see `strength`), with the best one of the friends."""
    worth = lambda s: strength(s, enemies)  # noqa: E731
    ce_attack = lambda c: _data()["ces"][c["id"]]["atkMax"] * c["lv"] / _data()["ces"][c["id"]]["lvMax"]  # noqa: E731
    friend = max(friends, key=worth, default=None)
    party = _fill(account, sorted(account.servants, key=worth, reverse=True), sorted(account.ces, key=ce_attack, reverse=True),
                  places - (friend is not None), range)
    if friend is not None:
        party.insert(min(FRONT - 1, len(party)), friend)
    return [*party, *[None] * (PARTY - len(party))], max(account.mystic_codes, key=lambda m: m[1])
