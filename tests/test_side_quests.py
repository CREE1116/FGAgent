"""The quests outside the main story that the party model of the app gets to know."""
from __future__ import annotations

import json

from harness import port_decks as pd
from harness import quest_row
from harness import side_quests as sq
from test_missions import ASSETS

NOW = 1_800_000_000
OPEN = {"openedAt": 0, "closedAt": NOW * 2, "phases": [1]}


def quest(number, name="Q", kind="event", level="40", **more):
    return {"id": number, "name": name, "type": kind, "recommendLv": level, **OPEN, **more}


def war(number, *quests):
    return {"id": number, "spots": [{"id": 1, "name": "", "quests": list(quests)}]}


def test_interludes_rank_up_quests_and_embers(monkeypatch):
    monkeypatch.setattr(sq.missions, "free_quests", lambda wars: [])
    monkeypatch.setattr(sq.missions, "daily_quests", lambda wars, now: [("Training", "saber", 90, daily)])
    daily = quest(7, "검의 수련장《극급》", level="80")
    embers = quest(5, "종화 수집<검・기 편>《극급》", level="60")
    wars = [war(100, quest(1, kind="friendship"), quest(2, kind="main")),
            war(sq.RANK_UPS, quest(3, level="90+")),
            war(sq.missions.GATE, quest(4), embers, daily, quest(6, "종화 수집<검・기 편>", closedAt=NOW - 1))]
    found = sq.listed(wars, NOW)

    assert [(q.kind, q.id, q.level) for q in found] == [
        ("Interlude", 1, 40), ("RankUp", 3, 90), ("Training", 7, 80), ("Embers", 5, 60)]
    assert found[2].class_name == "saber"


def test_only_quests_whose_enemies_are_known_are_written_down():
    some = [sq.SideQuest("Free", quest(1, "가", phases=[1, 2, 3])), sq.SideQuest("Free", quest(2)),
            sq.SideQuest("Training", quest(3, "나"), "saber")]
    assert sq.rows(some, {1: [2, 3], 2: [], 3: [1]}) == [
        {"id": 1, "kind": "Free", "name": "가", "level": 40, "phases": 3, "battles": [2, 3]},
        {"id": 3, "kind": "Training", "name": "나", "level": 40, "className": "saber", "phases": 1, "battles": [1]}]



def test_what_the_app_gets(monkeypatch, tmp_path):
    rows = [{"id": 1, "kind": "Free", "name": "가", "level": 40, "phases": 2, "battles": [1, 2]},
            {"id": 2, "kind": "RankUp", "name": "나", "level": 90, "phases": 1, "battles": [1]},
            {"id": 3, "kind": "RankUp", "name": "다", "level": 90, "phases": 1, "battles": [1]}]
    (tmp_path / quest_row.SIDE_QUESTS).write_text(json.dumps(rows), encoding="utf-8")
    monkeypatch.setattr(quest_row, "FOLDER", tmp_path)
    only = {"restrictions": [{"restriction": {"type": "individuality"}}]}
    monkeypatch.setattr(sq, "battle", lambda number, phase: {"id": number, **(only if number == 2 else {})})
    monkeypatch.setattr(pd, "load_quest_field", lambda battle: {"b", "a"} if battle["id"] == 1 else set())

    def load(battle):
        if battle["id"] == 3:
            raise ValueError("unsupported enemy class")
        return battle

    monkeypatch.setattr(pd, "load_quest", load)
    monkeypatch.setattr(pd, "_waves", lambda battle, field, traits: [[{"hp": 5}, {"hp": 5}], [{"hp": battle["id"]}]])

    assert pd.others(set()) == {
        "quests": [
            {"kind": "Free", "name": "가", "level": 40, "phases": 2, "battles": [
                {"key": "1/1", "title": "가 1/2", "field": ["a", "b"], "waves": [[0, 0], [1]]},
                {"key": "1/2", "title": "가 2/2", "field": ["a", "b"], "waves": [[0, 0], [1]]}]},
            {"kind": "RankUp", "name": "나", "level": 90, "phases": 1, "battles": [
                {"key": "2/1", "title": "나", "restricted": True, "waves": [[0, 0], [2]]}]}],
        "enemies": [{"hp": 5}, {"hp": 1}, {"hp": 2}]}


def test_the_file_of_the_app():
    listed = json.loads((quest_row.FOLDER / quest_row.SIDE_QUESTS).read_text(encoding="utf-8"))
    app = json.loads((ASSETS / "decks" / "quests.json").read_text(encoding="utf-8"))
    kinds = {q["kind"] for q in app["quests"]}

    assert kinds == {"Free", "Interlude", "RankUp", "Embers", "Training", "Qp"}
    # A few have an enemy that the simulator does not know
    assert len(listed) - 5 <= len(app["quests"]) <= len(listed)
    used = {e for q in app["quests"] for b in q["battles"] for wave in b["waves"] for e in wave}
    assert used == set(range(len(app["enemies"])))
    # Every letter can be read
    known = set(quest_row.letters())
    assert {c for q in app["quests"] for c in q["name"]} - {" "} <= known


def test_only_interludes_have_rules_for_the_party():
    app = json.loads((ASSETS / "decks" / "quests.json").read_text(encoding="utf-8"))
    limited = {q["kind"] for q in app["quests"] for b in q["battles"] if b.get("restricted")}
    assert limited == {"Interlude"}


def test_japan_is_asked_for_what_na_does_not_have(monkeypatch, tmp_path):
    fights, asked = {"stages": [{"enemies": [{}]}]}, []
    there = {"NA/quest/1/1": fights, "JP/quest/1/1": {}, "NA/quest/2/1": {"stages": []}, "JP/quest/2/1": fights | {"id": 2}}

    def download(url):
        asked.append(url.split("/nice/")[1])
        return json.dumps(there[asked[-1]]).encode() if asked[-1] in there else None

    monkeypatch.setattr(sq, "FOLDER", tmp_path)
    monkeypatch.setattr(sq.missions, "download", download)
    assert sq.battle(1, 1) == fights and sq.battle(2, 1)["id"] == 2 and sq.battle(3, 1) is None
    assert asked == ["NA/quest/1/1", "NA/quest/2/1", "JP/quest/2/1", "NA/quest/3/1", "JP/quest/3/1"]
    # What came from Japan does not stand in the way of NA
    assert sorted(p.name for p in tmp_path.iterdir()) == ["1_1.json.gz", "2_1_JP.json.gz"]


def test_the_quests_of_the_third_ordeal_call_are_known():
    names = {row["name"] for row in json.loads((sq.quest_row.FOLDER / sq.quest_row.SIDE_QUESTS).read_text(encoding="utf-8"))}
    assert {"판타즘 퍼레이드", "탑 오브 더 문"} <= names
