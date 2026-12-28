import collections
import json

import numpy as np
import pytest

from laplace import accounts as A

pytestmark = pytest.mark.skipif(not (A.DATA / "constData.json").exists(), reason="no game data, see chaldeas/tools/fetch_data.py")
LEVELS = (1, 20, 60, 100, 160, 200)


def many(n=40, **kwargs):
    rng = np.random.default_rng(0)
    return [A.sample_account(rng, level, **kwargs) for level in LEVELS for _ in range(n)]


def test_pool_is_the_korean_server():
    everyone, seen, unseen = (set(A.servant_pool(h)) for h in (None, False, True))
    assert 400 < len(everyone) < 477  # fewer than in Japan
    assert all(A._data()["servants"][i].get("type") != "enemyCollectionDetail" for i in everyone)
    assert seen | unseen == everyone and not seen & unseen and A.MASH in seen and 0.05 < len(unseen) / len(everyone) < 0.15


def test_party_cost_follows_the_user_level():
    limits = [A.sample_account(np.random.default_rng(0), level).cost_limit for level in LEVELS]
    assert limits == [56, 65, 85, 103, 114, 118]


def test_accounts_are_possible():
    d, unseen = A._data(), set(A.servant_pool(True))
    for account in many():
        ids = [s["svtId"] for s in account.servants]
        assert len(set(ids)) == len(ids) and A.MASH in ids and not unseen & set(ids)
        for s in account.servants:
            svt = d["servants"][s["svtId"]]
            assert 1 <= s["lv"] <= svt["ascensionAdd"]["lvMax"]["ascension"][str(s["limitCount"])]
            assert set(filter(None, s["skillIds"])) <= set(d["skills"][s["svtId"]]) and s["tdId"] in d["nps"][s["svtId"]]
            assert s["skillIds"][0] and all(1 <= n <= 10 for n in s["skillLvs"]) and 1 <= s["tdLv"] <= 5
            needs = {k["id"]: k.get("condLimitCount", 0) for k in svt["skills"]}
            assert all(needs[i] <= s["limitCount"] for i in s["skillIds"] if i)


def test_higher_users_are_further():
    mean = lambda level: np.mean([s["lv"] for a in many(20) if a.user_level == level for s in a.servants])  # noqa: E731
    assert mean(1) < mean(60) < mean(160)


def test_no_upgrade_that_only_japan_has():
    altria = A.make_servant(100100, 90, 4, [10] * 3, 5)
    assert altria["skillIds"] == [5450, 756450, 501650] and altria["tdId"] == 100102  # Japan has 2695650 for the first one
    assert A.make_servant(100100, 90, 4, [10] * 3, quests=(0,) * 4)["skillIds"] == [5450, 92550, 57550]
    assert A.make_servant(100100, 50, 0, [1] * 3)["skillIds"] == [5450, None, None]


def test_skills_behind_a_quest_and_by_form():
    assert A.make_servant(201300, 60, 4, [1] * 3, quests=(0,) * 4)["skillIds"][2] is None  # Arash gets it from an interlude
    assert A.make_servant(201300, 60, 4, [1] * 3)["skillIds"][2] == 232550
    first, last = (A.make_servant(304800, lv, limit, [1] * 3) for lv, limit in ((70, 2), (90, 4)))
    assert (first["tdId"], last["tdId"], last["skillIds"][2]) == (304801, 304802, 888575)  # Melusine


def test_parties_are_within_the_cost():
    rng, sizes = np.random.default_rng(1), collections.Counter()
    for account in many():
        friend = A.sample_friend(rng)
        team, (code, level) = A.sample_party(rng, account, friend)
        own = [s for s in team if s and s is not friend]
        assert len(team) == A.PARTY and friend in team[:A.FRONT] and own and A.party_cost(team) <= account.cost_limit
        assert len({s["svtId"] for s in own}) == len(own) and (code, level) in account.mystic_codes
        assert not any("equip1" in s for s in account.servants)  # the account stays as it was
        sizes[len(own)] += 1
    assert sizes[5] > sum(sizes.values()) / 2


def test_command_codes():
    codes, main, rest, young = set(A.command_codes()), 0, 0, 0
    for account in many():
        for n, s in enumerate(account.servants):
            on = [i for i in s["commandCodeIds"] if i]
            assert len(s["commandCodeIds"]) == A.CARDS and len(set(on)) == len(on) and codes >= set(on)
            if n < 5:
                main += bool(on) and account.user_level >= 160
                young += bool(on) and account.user_level == 1
            elif n > 8:
                rest += bool(on)
    assert main > 50 and young < 5 and rest == 0


def test_the_rule_takes_the_strongest_that_fit():
    rng = np.random.default_rng(4)
    for account in many(10):
        friends = [A.sample_friend(rng) for _ in range(3)]
        team, code = A.best_party(account, friends, [(1, 100_000, 1)], places=4)  # one saber
        own = [s for s in team if s and "supportType" not in s]
        assert len(team) == A.PARTY and sum(map(bool, team)) <= 4 and own and A.party_cost(team) <= account.cost_limit
        assert sum("supportType" in s for s in team[:A.FRONT] if s) == 1 and code in account.mystic_codes
    archer, young = (A.make_servant(201300, level, 4, [10] * 3) for level in (60, 10))
    against = lambda class_id, servant=archer: A.strength(servant, [(class_id, 1, 1)])  # noqa: E731
    assert against(1) > against(2) > against(3) and against(1) > against(1, young)
    assert A.strength(archer, [(1, 1, 3)]) > against(1)  # his noble phantasm hits everyone


def test_same_seed_same_account_and_json():
    a, b = (A.sample_party(rng, A.sample_account(rng), A.sample_friend(rng)) for rng in map(np.random.default_rng, (3, 3)))
    assert a == b and json.dumps(a)


def test_the_engine_takes_them():
    ce = pytest.importorskip("chaldeas", exc_type=ImportError)
    ce.load()
    rng = np.random.default_rng(2)
    for account in many(5, pool=A.servant_pool()):
        team, mystic_code = A.sample_party(rng, account, A.sample_friend(rng))
        battle = ce.Battle((94061640, 1), team, mystic_code, seed=0)
        for got, sent in zip(ce.view(ce.Batch(battle, 1, seed=0).obs)["allies"][0], team):
            if sent:
                assert (got["svt"], got["level"], list(got["skill"])) == (sent["svtId"], sent["lv"], [i or 0 for i in sent["skillIds"]])
