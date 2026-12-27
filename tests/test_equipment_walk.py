"""The Master Equipment. No account that could be tried has more than one Mystic Code, so the others are only drawn."""
import json

import cv2
import numpy as np
import pytest

from harness import equipment_walk as ew, mystic_codes as mc
from harness.account_walk import CLOSE, PLACES, _sample
from harness.executor import ScreenLost
from harness.party_setup import PARTY_ENTRY

SOME = ["arctic+male", "chaldea+male", "atlas_50+male", "combat_uniform+male", "mages_association+male"]
KEYS = [name.split("+")[0] for name in SOME]
BUTTON = 160, 985


class Phone:
    def __init__(self, codes=SOME, worn=0, is_round=False, ignored=lambda n: False):
        self.codes, self.at, self.round, self.ignored = codes, worn, is_round, ignored
        self.screen, self.swipes = "party", 0

    @property
    def worn(self):
        return self.codes[self.at]

    def screenshot(self):
        image = np.full((1080, 1920, 3), (120, 90, 40), np.uint8)
        name = f"title_{self.screen}"
        (x, y), sample = PLACES[name], _sample(name)
        image[y : y + sample.shape[0], x : x + sample.shape[1]] = sample[..., None]
        if self.screen == "equipment":
            icon = cv2.resize(mc.samples()[self.worn], (225, 225), interpolation=cv2.INTER_LINEAR)
            part = image[241:466, 894:1119]
            part[icon > 0] = icon[icon > 0][:, None]
        return image

    def tap(self, x, y):
        def on(point):
            return abs(x - point[0]) < 40 and abs(y - point[1]) < 40

        if on(CLOSE):
            self.screen = {"equipment": "party", "party": "formation"}[self.screen]
        elif self.screen == "party" and on(BUTTON):
            self.screen = "equipment"
        elif self.screen == "formation" and on(PARTY_ENTRY):
            self.screen = "party"
        else:
            raise AssertionError(f"There is nothing at {x}, {y}")

    def swipe(self, x1, y1, x2, y2, duration_ms):
        assert self.screen == "equipment" and y1 == y2
        self.swipes += 1
        if not self.ignored(self.swipes):
            at = self.at + (1 if x2 < x1 else -1)
            self.at = at % len(self.codes) if self.round else min(max(at, 0), len(self.codes) - 1)


@pytest.fixture
def walk(monkeypatch):
    def make(phone):
        found = ew.EquipmentWalk(phone, sleep=lambda s: None, say=lambda text: None)
        monkeypatch.setattr(found, "_button", lambda image: BUTTON if phone.screen == "party" else None)
        return found
    return make


@pytest.mark.parametrize("is_round", [False, True])
@pytest.mark.parametrize("worn", range(5))
def test_all_that_there_are(walk, worn, is_round):
    phone = Phone(worn=worn, is_round=is_round, ignored=lambda n: n % 3 == 1)
    assert set(walk(phone).owned()) == set(KEYS) and (phone.worn, phone.screen) == (SOME[worn], "party")


@pytest.mark.parametrize("wanted", range(5))
def test_another_one_is_put_on(walk, wanted):
    phone = Phone(worn=2)
    walk(phone).wear(KEYS[wanted])
    assert (phone.worn, phone.screen) == (SOME[wanted], "party")


def test_the_one_of_before_stays_if_there_is_no_such_one(walk):
    phone = Phone(worn=3)
    assert set(walk(phone).wear("decisive_battle")) == set(KEYS) and phone.worn == SOME[3]


def test_nothing_is_opened_without_the_button(walk, monkeypatch):
    phone = Phone()
    lost = walk(phone)
    monkeypatch.setattr(lost, "_button", lambda image: None)
    with pytest.raises(ScreenLost):
        lost.wear("chaldea")
    assert phone.screen == "party"


# -- which one -----------------------------------------------------------------------------------
@pytest.mark.parametrize("there, known, worn, wears, notes, visits", [
    (["mages_association", "arctic", "combat_uniform", "chaldea"], ["arctic", "combat_uniform"], "arctic", "combat_uniform",
     {"arctic", "combat_uniform", "mages_association"}, 1),
    (["chaldea", "combat_uniform"], [], "chaldea", "combat_uniform", {"chaldea", "combat_uniform"}, 2),  # never read
    (["chaldea"], [], "chaldea", "chaldea", {"chaldea"}, 1),
    (["chaldea", "decisive_battle"], ["chaldea"], "decisive_battle", "decisive_battle", {"chaldea", "decisive_battle"}, 0),
    (["chaldea", "arctic"], ["decisive_battle", "chaldea"], "chaldea", "arctic", {"chaldea", "arctic"}, 2),  # not there any more
    (["chaldea", "arctic"], ["chaldea", "arctic"], None, "arctic", {"chaldea", "arctic"}, 1),  # our button covers it
])
def test_the_best_one_is_put_on(tmp_path, there, known, worn, wears, notes, visits):
    class Walk:
        worn, visits = None, 0

        def wear(self, key):
            self.visits += 1
            if key in there:
                self.worn = key
                return there[: there.index(key) + 1]
            return there

    roster, fake = tmp_path / "roster.json", Walk()
    roster.write_text(json.dumps({"servants": [], "mystic_codes": known}), encoding="utf-8")
    ew.wear_best(fake, roster, worn, lambda text: None)
    assert (fake.worn or worn, fake.visits) == (wears, visits)
    assert set(json.loads(roster.read_text(encoding="utf-8"))["mystic_codes"]) == notes
    ew.wear_best(fake, roster, wears, lambda text: None)
    assert fake.visits == visits  # that was enough


def test_the_simulator_knows_all_that_can_be_chosen():
    from simulator import MYSTIC_CODES

    assert set(mc.PRIORITY) == set(mc.KEYS.values()) == set(mc.NAMES) <= set(MYSTIC_CODES)
    assert mc.best_of(["chaldea", "atlas_50", "combat_uniform"]) == "combat_uniform" and mc.best_of(["atlas_50"]) is None
    assert mc.owned({"mystic_codes": {"chaldea": 6, "atlas_50": 1}}) == ["chaldea"] and mc.owned({}) == []


def test_every_picture_is_recognised():
    for name, sample in mc.samples().items():
        assert mc.which(sample) == name.split("+")[0]
