"""The names that the app reads below the servants in a battle."""
import json
import struct
from pathlib import Path

import pytest

from harness import battle_names, quest_row

ASSETS = Path(__file__).resolve().parent.parent / "android/app/src/main/assets"


def servant(number, name, others=None, kind="normal"):
    return {"type": kind, "collectionNo": number, "battleName": name, "ascensionAdd": {"overWriteServantBattleName": others or {}}}


def test_names():
    servants = [
        servant(2, "알트리아"), servant(119, "알트리아"),
        servant(312, "멜뤼진", {"ascension": {"0": "요정기사 랜슬롯"}, "costume": {"11": "요정기사 랜슬롯"}}),
        servant(1, "마슈", kind="heroine"),
        # Nobody can have these in the party
        servant(240, "티아마트", kind="enemyCollectionDetail"), servant(0, "마네킹"),
    ]
    assert battle_names.names(servants) == {"마슈": [1], "멜뤼진": [312], "알트리아": [2, 119], "요정기사 랜슬롯": [312]}


@pytest.mark.skipif(not Path(quest_row.FONT).exists(), reason="the font is not on this PC")
def test_letters():
    data = battle_names.pack_letters("아 : 아")
    count, height = struct.unpack(">HB", data[4:7])
    assert (data[:4], count, height) == (battle_names.LETTER_MAGIC, 2, 2 * battle_names.CELL_H * battle_names.THIRDS)
    at = 7
    for char in ":아":
        code, _, ink, advance, width = struct.unpack(">HfffB", data[at : at + 15])
        picture = data[at + 15 : at + 15 + width * height]
        # The corner has nothing of the letter: black in the upper half, white in the lower one
        assert (chr(code), picture[0], picture[-1]) == (char, 0, 255)
        assert 0 < ink < advance
        assert width == round(ink * battle_names.SIZE * battle_names.TO_720) + 2 * battle_names.EDGE
        at += 15 + width * height
    assert at == len(data)


def test_the_app_has_a_picture_of_every_letter():
    names = json.loads((ASSETS / battle_names.NAMES).read_text(encoding="utf-8"))
    data, at = (ASSETS / battle_names.LETTERS).read_bytes(), 7
    count, height = struct.unpack(">HB", data[4:7])
    letters = set()
    for _ in range(count):
        letters.add(chr(struct.unpack(">H", data[at : at + 2])[0]))
        at += 15 + data[at + 14] * height
    assert {char for name in names for char in name} - {" "} == letters
