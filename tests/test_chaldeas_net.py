"""The nets for the Chaldeas engine, the rule and the teacher (laplace/chaldeas_net.py, rule.py, teacher.py)"""
import numpy as np
import pytest

torch = pytest.importorskip("torch")
ce = pytest.importorskip("chaldeas")

from laplace import rule, stages, teacher, train_chaldeas  # noqa: E402
from laplace.battles import SPELLS, Battles, Sampler  # noqa: E402

if not (stages.FOLDER / "book.npz").exists():
    pytest.skip("no pool: python -m laplace.stages", allow_module_level=True)

from laplace import chaldeas_net as cn  # noqa: E402


@pytest.fixture(scope="module")
def env():
    env = Battles(Sampler(stages.Pool.load()), 48, seed=3, threads=2)
    rng = np.random.default_rng(0)
    for _ in range(12):
        env.step(rule.act(env.obs, env.mask, rng, 0.5))
    return env


@pytest.fixture(scope="module")
def encoder():
    return cn.Encoder()


def test_the_rule_does_only_what_is_allowed_and_no_spells(env):
    a = rule.act(env.obs, env.mask, np.random.default_rng(1))
    assert env.mask[np.arange(len(env)), a].all() and not np.isin(a, np.r_[SPELLS]).any()


def test_all_skills_are_in_the_table(env, encoder):
    encoder.arrays(env.obs, env.codes, env.later)
    assert encoder.unknown == 0


@pytest.mark.parametrize("special", [False, True])
def test_a_net_learns_and_is_the_same_after_loading(env, encoder, special, tmp_path):
    torch.manual_seed(0)
    x, mask = encoder(env.obs, env.codes, env.later, "cpu"), torch.as_tensor(env.mask > 0)
    net = cn.Net(encoder, special)
    goal = torch.nn.functional.one_hot(torch.as_tensor(rule.act(env.obs, env.mask, np.random.default_rng(1))), ce.ACTIONS).float()
    half = torch.arange(len(env)) % 2
    opt = torch.optim.AdamW(net.parameters(), 1e-3)
    seen = []
    for _ in range(60):
        loss = sum(train_chaldeas.losses(net, x, mask, goal, half.float(), half.float()))
        opt.zero_grad()
        loss.backward()
        opt.step()
        seen.append(loss.item())
    print(seen[::10], seen[-1])
    assert seen[-1] < seen[0] * 0.6
    cn.save(tmp_path / "n.pt", net)
    again = cn.load(tmp_path / "n.pt", encoder)
    with torch.no_grad():
        assert torch.allclose(net.eval()(x)[0], again(x)[0], atol=1e-5)


def test_sheba_does_not_see_the_hand(env, encoder):
    net = cn.Net(encoder, True, sees_hand=False).eval()
    x = encoder(env.obs, env.codes, env.later, "cpu")
    other = x | {"color": x["color"].flip(1), "card": x["card"] + 1, "owner": x["owner"].flip(1)}
    with torch.no_grad():
        assert torch.allclose(net.judge(x), net.judge(other), atol=1e-5)


def test_strength_of_enemy_buffs_is_hidden(env, encoder):
    obs = env.obs.copy()
    ce.view(obs)["enemies"]["buffs"]["value"] += 500
    a, b = (encoder.arrays(o, env.codes, env.later) for o in (env.obs, obs))
    assert all(np.array_equal(a[k], b[k]) for k in a)


def test_the_teacher_labels_without_touching_the_battles(env):
    before = [b.state() for b in env.battles[:4]]
    rows = teacher.label(env, np.arange(4), np.random.default_rng(2))
    assert all(x == b.state() for x, b in zip(before, env.battles, strict=False))
    for i in range(4):
        there = rows["actions"][i] >= 0
        assert env.mask[i, rows["actions"][i][there]].all() and rows["best"][i] in rows["actions"][i][there]
        assert set(rows["tries"][i][there]) <= {teacher.FIRST, teacher.FIRST + teacher.MORE}
    goal = train_chaldeas.targets(rows)
    assert np.allclose(goal.sum(1), 1) and not goal[env.mask[:4] == 0].any()


def test_gimmicks_with_the_same_effect_are_told_apart(encoder):
    """Sleep, stun, charm and petrification are all "cannot act" in the table of the engine."""
    marks = dict(zip(encoder.buff_ids.tolist(), map(frozenset, encoder.buff_marks.tolist()), strict=True))
    for trait in (3066, 3014, 3012, 3013):
        assert any(trait in m for m in marks.values()), trait
    assert (encoder.inside > 0).any() and encoder.inside.max() <= len(encoder.kinds)


def test_unknown_servants_are_judged_by_their_skills_alone(env, encoder):
    x = encoder(env.obs, env.codes, env.later, "cpu")
    assert (x["who"][:, :3] > 0).any()
    net = cn.Net(encoder, True).eval()
    with torch.no_grad():
        assert torch.equal(net.judge(x), net.judge(x | {"who": x["who"] * 0}))  # nobody has learned anything yet
        net.who.weight[1:] = 1
        assert not torch.equal(net.judge(x), net.judge(x | {"who": x["who"] * 0}))
