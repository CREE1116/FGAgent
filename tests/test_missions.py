"""What the app needs for the weekly missions."""
import json
from pathlib import Path

from harness import missions
from harness.materials import ITEM_KEYS, LORE

ASSETS = Path(__file__).resolve().parent.parent / "android/app/src/main/assets"


def mission(name, kind=missions.KILLED_TRAIT, ids=(2000,)):
    return {"type": "weekly", "name": name, "conds": [{"details": [{"missionCondType": kind, "targetIds": list(ids)}]}]}


def test_words_and_sentences_that_are_new():
    groups = [{"missions": [
        mission("“천공” 특성을 가진 적을 3마리 처치", ids=(9999,)),
        mission("“세이버” 클래스의 적을 3마리 처치", missions.KILLED_CLASS, (1,)),
        mission("적을 놓아주기"),
        mission("“어둠” 특성을 가진 적을 3마리 처치", ids=(1, 2)),  # not clear which one it is
        {**mission("“다른” 특성을 가진 적을 3마리 처치"), "type": "event"},
    ]}]
    words, strange = missions.learn(groups, {"신성": 2000})

    assert words == {"신성": 2000, "천공": 9999}
    assert strange == ["적을 놓아주기"]


def test_enemies_without_those_that_are_called():
    def enemy(name, *traits, deck="enemy"):
        return {"deck": deck, "svt": {"className": name}, "traits": [{"id": t} for t in traits]}

    battle = {"stages": [{"enemies": [enemy("saber", 1002, 5), enemy("saber", 1002)]},
                         {"enemies": [enemy("rider", 2000), enemy("lancer", 2000, deck="call")]}]}
    assert missions.enemies(battle, {1002, 2000}) == ({"rider": 1, "saber": 2}, {"1002": 2, "2000": 1})


def test_materials_that_a_quest_brings():
    def drop(number, count, kind="item", runs=1000, num=1):
        return {"type": kind, "objectId": number, "num": num, "dropCount": count, "runs": runs}

    battle = {"drops": [drop(6516, 200), drop(6516, 50, num=2), drop(6001, 1000), drop(1, 900), drop(6516, 9, "servant"),
                        drop(6512, 5, runs=10)]}  # QP is no material, and ten runs say nothing
    assert missions.drops(battle) == {"bone": 0.3, "skill_blue_saber": 1.0}
    assert missions.drops({}) == {}


def test_daily_quests_that_are_open_now():
    def quest(number, name, level="40", closed=100):
        return {"id": number, "name": name, "recommendLv": level, "openedAt": 0, "closedAt": closed}

    wars = [{"id": missions.GATE, "spots": [{"quests": [
        quest(1, "검의 수련장《상급》"), quest(2, "보물창고의 문을 열어라《상급》"), quest(3, "궁의 수련장《상급》", closed=5),
        quest(4, "씨앗을 모아라《상급》")]}]}]
    assert [q[:3] for q in missions.daily_quests(wars, 10)] == [("Training", "saber", 40), ("Qp", None, 40)]


def test_free_quests_that_stay():
    quest = {"type": "free", "afterClear": "repeatLast", "name": "집터"}
    wars = [{"id": 100, "spots": [{"quests": [quest, {**quest, "type": "main"}, {**quest, "afterClear": "close"},
                                              {**quest, "name": "[행사] 집터"}]}]},
            {"id": 9999, "spots": [{"quests": [quest]}]}]
    assert [(war["id"], q["name"]) for war, _, q in missions.free_quests(wars)] == [(100, "집터")]


def test_the_files_of_the_app():
    table = json.loads((ASSETS / "quests/missions.json").read_text(encoding="utf-8"))
    atlas = json.loads((ASSETS / "quests/free_quests.json").read_text(encoding="utf-8"))

    assert missions.TRAITS.items() <= table["traits"].items()
    assert all(place["quests"] for war in atlas for place in war["places"])
    drops = {key for war in atlas for place in war["places"] for quest in place["quests"] for key in quest["drops"]}
    assert drops | {key for quest in table["daily"] for key in quest["drops"]} == set(ITEM_KEYS.values()) - {LORE}
    assert all((ASSETS / f"Kr/banners/{war['war']}.png").exists() for war in atlas)
