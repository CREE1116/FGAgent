"""The account that the app exports, as a roster of the PC"""
import json

import pytest

from harness import app_account
from harness.app_account import CATALOG, main, to_roster
from trismegistus.orchestrator import load_account

# As the app writes it: what has its default value is left out
ACCOUNT = {
    "servants": [
        {"number": 2, "level": 80, "maxLevel": 80, "np": 2, "skills": [10, 4, 1], "lockedSkills": [3], "appends": [0, 10, 0, 0, 6], "cards": 3},
        {"number": 37},
    ],
    "craftEssences": [
        {"number": 34, "copies": 3, "limitBreaks": 4, "level": 100, "fullCopies": 1},
        {"number": 261, "copies": 2, "limitBreaks": 1, "level": 1, "fullCopies": 0},  # the simulator only knows the full one
        {"number": 31, "copies": 1, "limitBreaks": 0, "level": 1, "fullCopies": 0},
    ],
    "items": [{"key": "golden_apple", "count": 7}, {"key": "sq_fragment", "count": 3}],
    "qp": 1000,
    "materials": {"embers": {"5*/ALL": 4}, "npUp": {"2": 1}, "ceExp": {"4*": 2}},
    "mystic_codes": ["chaldea"],
    "partyLimit": 60,
    "newest": [37, 2],
    "readAt": {"Servants": 1767000000},
}


@pytest.fixture
def catalog():
    return json.loads(CATALOG.read_text(encoding="utf-8"))


def test_a_roster_with_everything(catalog):
    roster = to_roster(ACCOUNT, catalog)

    saber, new = roster["servants"]
    assert saber | {"name": ""} == {
        "name": "", "_name_kr": "알트리아 펜드래곤", "level": 80, "_max_level": 80, "np_level": 2, "skill_levels": [10, 4, 1],
        "_locked_skills": [3], "append2": 10, "append5": 6, "_append_skills": [0, 10, 0, 0, 6], "_cards": 3}
    assert (new["level"], new["np_level"], new["skill_levels"], new["append2"]) == (1, 1, [1, 1, 1], 0)
    assert roster["ces"] == ["kaleidoscope_mlb", "kaleidoscope", "kaleidoscope"]
    assert [(c["collection_no"], c["copies"], c["mlb_copies"]) for c in roster["_ces"]] == [(34, 3, 1), (261, 2, 0), (31, 1, 0)]
    assert roster["_resources"] == {"qp": 1000, "apples": {"gold": 7, "silver": 0, "cobalt": 0, "bronze": 0}}
    assert roster["_items"][1] == {"key": "sq_fragment", "name": "성정편", "count": 3}
    assert roster["_materials"] == {"embers": {"5*/ALL": 4}, "fous": {}, "np_up": {"2": 1}}
    assert (roster["_ce_exp"], roster["_newest"]) == ({"4*": 2}, [37, 2])


def test_the_programs_of_the_pc_can_read_it(catalog, tmp_path):
    account, roster = tmp_path / "account.json", tmp_path / "roster.json"
    account.write_text(json.dumps(ACCOUNT), encoding="utf-8")

    assert main([str(account), str(roster)]) == 0
    assert [o.level for o in load_account(roster)[0]] == [80, 1]


def test_another_roster_is_not_overwritten(tmp_path):
    account, roster = tmp_path / "account.json", tmp_path / "roster.json"
    account.write_text(json.dumps(ACCOUNT), encoding="utf-8")
    roster.write_text("of another account", encoding="utf-8")

    assert main([str(account), str(roster)]) == 1
    assert roster.read_text(encoding="utf-8") == "of another account"


@pytest.mark.parametrize("text", ["{", "{}", '{"servants": [{"number": 99999}]}'])
def test_says_what_is_wrong(text, tmp_path, capsys):
    account = tmp_path / "account.json"
    account.write_text(text, encoding="utf-8")

    assert app_account.main([str(account), str(tmp_path / "roster.json")]) == 1
    assert "바꾸지 못했습니다" in capsys.readouterr().err
    assert not (tmp_path / "roster.json").exists()


def test_append_skills_that_the_app_leaves_out(catalog):
    account = ACCOUNT | {"servants": [{"number": 2, "level": 80, "maxLevel": 80, "unread": ["AppendSkills"]}]}
    entry = to_roster(account, catalog)["servants"][0]
    assert "append2" not in entry and "_append_skills" not in entry
