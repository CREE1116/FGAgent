"""The training environment on the Chaldeas engine: laplace/stages.py and laplace/battles.py"""
import numpy as np
import pytest

if pytest.importorskip("chaldeas", exc_type=ImportError).__file__ is None:
    # The folder of the submodule is there, but empty
    pytest.skip("no engine, run git submodule update --init", allow_module_level=True)
import chaldeas as ce  # noqa: E402
from laplace import accounts as A  # noqa: E402
from laplace import battles as B  # noqa: E402
from laplace import stages as S  # noqa: E402

pytestmark = [pytest.mark.skipif(not (S.FOLDER / "stages.json").exists(), reason="no quests, run python -m laplace.stages"),
              pytest.mark.filterwarnings("ignore:enemies will not act quite")]


@pytest.fixture(scope="module")
def pool():
    return S.Pool.load()


def pick(rng, mask):
    """Random, but mostly skills before cards"""
    out = []
    for m in mask:
        allowed = np.flatnonzero(m)
        skills = allowed[(allowed >= 336) & (allowed < 450)]
        out.append(rng.choice(skills if len(skills) and rng.random() < 0.5 else allowed))
    return np.array(out)


def play(env, rng, steps):
    return [end for _ in range(steps) for end in env.step(pick(rng, env.mask))]


def test_quests_that_nobody_could_train_on_are_left_out(pool):
    story = [s for s in pool.stages if s.kind == "story"]
    assert len(story) > 900 and not S.NEEDS_SOMEBODY & {s.key for s in story}
    assert all(1 <= s.own <= s.places <= A.PARTY and s.hp and all(s.hp) for s in pool.stages)
    assert all(s.held_out == S.is_held_out(s.key[0]) for s in story) and not any(s.held_out for s in pool.stages if s.kind != "story")


def test_sampled_stages_suit_the_account(pool):
    rng = np.random.default_rng(0)
    for _ in range(100):
        account = A.sample_account(rng, int(rng.integers(40, 161)))
        stage, test = pool.sample(rng, account), pool.sample(rng, account, held_out=True)
        assert 0.4 <= A.main_level(account) / stage.level <= 1.1
        assert not stage.held_out and test.held_out and test.kind == "story"


def test_a_mixed_batch_is_the_same_as_single_battles(pool):
    env, rng = B.Battles(B.Sampler(pool), 24, seed=3), np.random.default_rng(3)
    assert len({s.stage.key for s in env.starts}) > 12
    alone = [b.clone() for b in env.battles]
    going = np.ones(24, bool)
    for _ in range(40):
        actions = pick(rng, env.mask)
        for i in np.flatnonzero(going):
            alone[i].play(int(actions[i]))
        for end in env.step(actions):
            going[end.index] = False
        for i in np.flatnonzero(going):
            assert alone[i].state() == env.battles[i].state()
    assert not going.all()


def test_same_seed_same_battles(pool):
    a, b = (B.Battles(B.Sampler(pool), 8, seed=5) for _ in range(2))
    for env in (a, b):
        play(env, np.random.default_rng(1), 30)
    assert all(np.array_equal(getattr(a, k), getattr(b, k)) for k in ("obs", "mask", "codes", "later"))


def test_ends_have_the_score_of_the_old_models(pool):
    env = B.Battles(B.Sampler(pool), 64, seed=0, max_turns=12)
    ends = play(env, np.random.default_rng(0), 200)
    won, lost = ([e for e in ends if e.won == w] for w in (True, False))
    assert won and lost and any(e.turns == 12 for e in lost)
    assert all(e.score == B.battle_score(e.won, e.turns, e.survivors, len(e.start.stage.hp), e.progress) / 140 for e in ends)
    assert all(100 / 140 < e.score <= 1 and e.progress == 1 and e.survivors for e in won)
    assert all(0 <= e.score <= 20 / 140 and 0 <= e.progress <= 1 and e.turns <= 12 for e in lost)
    assert len({round(e.progress, 3) for e in lost}) > len(lost) / 2


def test_one_turn_battle_and_progress(pool):
    stage = next(s for s in pool.stages if s.kind == "story" and len(s.hp) == 1 and s.boss and s.hp[0][0] > 1000)
    battle = ce.Battle(stage.key, [100100, 501900, 504500], seed=0)
    state = battle.state()
    assert state["total"] == 1 and B.progress(state, stage) == pytest.approx(0)
    state["enemies"][0]["hp"] = 0
    rest = sum(stage.bars[0][str(state["enemies"][0]["deck"])][1:])
    others = sum(stage.hp[0]) - sum(stage.bars[0][str(state["enemies"][0]["deck"])])
    assert B.progress(state, stage) == pytest.approx(1 - (rest + others) / sum(stage.hp[0]))


def test_later_waves_are_those_that_come(pool):
    env, rng, seen = B.Battles(B.Sampler(pool), 64, seed=1), np.random.default_rng(1), 0
    for _ in range(150):
        before, wave, starts = env.later.copy(), ce.view(env.obs)["wave"].copy(), list(env.starts)
        env.step(pick(rng, env.mask))
        v = ce.view(env.obs)
        for i in np.flatnonzero((v["wave"] == wave + 1) & [a is b for a, b in zip(starts, env.starts)]):
            now = v["enemies"][i].view(np.int32).reshape(6, -1)[:, :ce.UNIT]
            assert np.array_equal(before[i, 0][:, [0, 1, 3, 5, 10, 11, 19, 35, 38]], now[:, [0, 1, 3, 5, 10, 11, 19, 35, 38]])
            assert np.array_equal(before[i, 1], env.later[i, 0])
            seen += 1
    assert seen > 10


def test_command_codes_reach_the_battle_and_the_cards(pool):
    stage = next(s for s in pool.stages if s.kind == "story" and len(s.hp) == 1 and s.own == 5)
    code = next(i for i, c in A.command_codes().items() if "聖夜の極光" in c["name"])
    team = [A.make_servant(i, 90, 4, [10] * 3, codes=[code if n == card else None for n in range(5)])
            for card, i in enumerate((100100, 500800, 501900, 102900))]

    class One(B.Sampler):
        def __call__(self, rng):
            return B.Start(stage, [*team, None, None], (20, 10))
    env = B.Battles(One(pool), 32, seed=0)
    own, fired = pool.code_skills[code]
    assert "commandcodeattack" in pool.book.text("skill", own) and pool.book.of("skill")[fired]["effects"]
    assert (env.codes[:, range(4), range(4)] == (own, fired)).all() and (env.codes > 0).sum() == 32 * 4 * 2

    def check():
        hand, got = ce.view(env.obs)["hand"], B.hand_codes(env.obs, env.codes)
        uid = ce.view(env.obs)["allies"]["uid"][np.arange(32)[:, None], hand["servant"].clip(0)]
        assert np.array_equal(got[..., 1] > 0, (hand["servant"] >= 0) & (hand["card"] == uid - 1)) and (got > 0).any()

    check()
    swap = 417 + 2 * 9 + 0 * 3 + 0  # the first in front with the first behind
    assert env.mask[:, swap].all()
    env.step(np.full(32, swap))
    assert (ce.view(env.obs)["allies"]["uid"][:, 0] == 4).all()
    check()


def test_a_code_changes_the_damage(pool):
    """One that adds 1000 to its card, with the same luck"""
    code = next(i for i, skills in pool.code_skills.items() if "addDamage 1000" in pool.book.text("skill", skills[0]))
    stage = next(s for s in pool.stages if s.kind == "story" and len(s.hp) == 1 and min(s.hp[0]) > 200_000 and not s.boss)
    hp = [sum(stage.hp[0])]
    for codes in ([None] * 5, [code] * 5):
        battle = ce.Battle(stage.key, [A.make_servant(100100, 90, 4, [10] * 3, codes=codes)], seed=0)
        battle.play(ce.cards(0, 1, 2))
        hp.append(sum(e["hp"] for e in battle.state()["enemies"] if e))
    assert hp[0] > hp[1] > hp[2]


def test_pointing_at_enemies_comes_to_an_end(pool):
    env = B.Battles(B.Sampler(pool), 32, seed=0)
    targets = env.mask[:, B.TARGETS].argmax(1) + B.TARGETS.start
    able = env.mask[:, B.TARGETS].any(1)
    assert able.any()
    env.step(np.where(able, targets, [np.flatnonzero(m)[0] for m in env.mask]))
    assert not env.mask[able][:, B.TARGETS].any() and env.mask.any(1).all()


def test_every_code_can_be_looked_up(pool):
    assert len(pool.code_skills) > 180
    pool.book.rows("skill", [i for pair in pool.code_skills.values() for i in pair])


def test_a_wrong_action_says_why(pool):
    env = B.Battles(B.Sampler(pool), 4, seed=0)
    actions = np.array([np.flatnonzero(m)[0] for m in env.mask])
    actions[2] = np.flatnonzero(env.mask[2] == 0)[0]
    with pytest.raises(ValueError):
        env.step(actions)
