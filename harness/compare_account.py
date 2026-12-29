"""Pictures of the menus and lists with what this harness reads from them, to check the account scan of the app with.

    python -m harness.compare_account samples OUT PICTURE...
    python -m harness.compare_account party OUT PICTURE...
    python -m harness.compare_account comeback OUT PICTURE...
    python -m harness.compare_account summons OUT PICTURE...

`samples` makes the pictures as small as FGA's screenshots and writes what this harness reads from them: `lists.tsv` for the
lists of servants and craft essences, `items.tsv` for the list of items, `menus.tsv` for the titles and buttons of all other
screens, which are black outside of these. The app has to read the same.

`party` does it for the screen of a party and the lists that change it: `parties.tsv` and `party_lists.tsv`.

`comeback` does it for what the app opens after a lost battle: `daily.tsv` for the daily quests, and `levels.tsv` for the
screen that raises the level of a servant and its list.

`summons` does it for the screens of a summon and for those of a skill or an ascension: `summons.tsv` and `raises.tsv`.

This needs the Python code that walks through the game, and goes when that goes. The files that it has written stay, so the
tests of the app never call Python. `port_account` makes what the app itself needs.
"""
from __future__ import annotations

import argparse
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import cv2
import numpy as np

from . import raising, summons
from . import spirit_list as sl
from .account_scan import ScanError
from .account_walk import LETTERS, NO_SERVANT, PLACES, QP_AT, _sample, find, shows
from .daily_quests import read_quests
from .face_cache import Face, load_faces
from .item_list import read_items
from .party_setup import CARD_X, CES, SELECT_Y, SERVANTS, read_total_cost
from .port_account import _read
from .port_samples import small
from .screens import LEVEL_LIST
from .vision import Frame, fp_summon_screen, locations_for, party_dot

WORKERS = 6
CURRENCIES = summons.FRIEND_POINTS, summons.QUARTZ
# Screens longer than 16:9: what belongs to the left or right side keeps away this much more from it
INSET = 128
SIDES = {"sort_dialog": "middle", "material_dialog": "middle", "notice_close": "middle", "cancel_party": "middle", "party_cancel": "left",
         "to_terminal": "left", "close_list": "left"}
LAYOUTS = {"spirit": sl.SPIRIT_LIST, "skill": sl.SKILL_LIST, "append": sl.APPEND_LIST}
PARTY_LAYOUTS = {"title_choose_servant": ("servants", SERVANTS, 7), "title_choose_ce": ("ces", CES, 3)}  # and how far off the middle
# How much higher they are on a longer screen: Cancel, and the cards of a party
WIDE_FOOT, WIDE_CARDS = 45, 37


def _material(face: Face, materials: list[Face]) -> str:
    return f"m{materials.index(face) + 1}"


def tiles_text(tiles: list[sl.Tile], materials: list[Face], ces: bool) -> str:
    """Row, column, metal, level, skills and who. "?" = not certain."""
    out = []
    for t in tiles:
        who = "?" if t.face is None else _material(t.face, materials) if t.material in ("ember", "fou") else str(t.face.collection_no)
        if t.material and not ces:
            who += f" {t.material}{f' {t.class_name}' if t.class_name else ''}"
        out.append(f"{t.row} {t.column} {'party' if t.in_party else t.metal or 'unknown'} {t.level or '?'}/{t.max_level or '?'} "
                   f"{'-' if t.skill_levels is None else ','.join(map(str, t.skill_levels))} {who}")
    return " | ".join(out)


def _big(picture: np.ndarray) -> np.ndarray:
    return cv2.resize(picture, (round(picture.shape[1] * 1.5), 1080), interpolation=cv2.INTER_CUBIC)


def _part(picture: np.ndarray, side: str) -> tuple[np.ndarray, int]:
    """What would be on a 16:9 screen, of a longer one: (the part that is as far from this side, where it starts)."""
    more = picture.shape[1] - 1920
    left = 0 if more <= 0 else {"left": INSET, "middle": more // 2, "right": more - INSET, "origins": more // 2 + 26}[side]
    return picture[:, left : left + 1920], left


def _marks(picture: np.ndarray) -> dict[str, tuple[int, int]]:
    out = {}
    for name in PLACES:
        part, left = _part(picture, SIDES.get(name, "right"))
        up = WIDE_FOOT if name == "party_cancel" and picture.shape[1] > 1920 else 0
        if at := find(np.roll(part, up, axis=0) if up else part, name):
            out[name] = at[0] + left, at[1] - up
    return out


def _found(picture: np.ndarray) -> str:
    return " | ".join(f"{name} {x} {y}" for name, (x, y) in _marks(picture).items())


def _menu_only(picture: np.ndarray) -> np.ndarray:
    """Black outside of the titles and buttons that were found, and of what can stand left of a title."""
    out = np.zeros_like(picture)
    for name, (x, y) in _marks(_big(picture)).items():
        h, w = _sample(name).shape
        left, top = x - w // 2 - (150 if name in LETTERS else 30), y - h // 2 - 12
        part = (slice(max(round(top / 1.5), 0), round((y + h // 2 + 12) / 1.5)),
                slice(max(round(left / 1.5), 0), round((x + w // 2 + 60) / 1.5)))
        out[part] = picture[part]
    return out


def _items_text(picture: np.ndarray) -> str:
    try:
        return " | ".join(f"{i.key or '?'} {i.count}" for i in read_items(picture))
    except ScanError:
        return "?"


def _party_text(picture: np.ndarray, title: str | None) -> str:
    """Of a list: which one, the cost above it, and its cards. Of the party screen: which party, whether there is Cancel, and
    the places with SELECT and SUPPORT."""
    if title:
        name, layout, off = PARTY_LAYOUTS[title]
        left = (picture.shape[1] - 1920) // 2 + (off if picture.shape[1] > 1920 else 0)
        cost = read_total_cost(_part(picture, "left")[0])
        tiles = sl.read_page(picture[:, left : left + 1920], sl.ce_matcher() if name == "ces" else None, layout=layout)
        return f"{name}\t{'-' if cost is None else '/'.join(map(str, cost))}\t{tiles_text(tiles, [], name == 'ces')}"
    frame = Frame(picture, "Kr")
    dot = party_dot(frame, locations_for(frame))
    cards = _part(picture, "middle")[0]
    y = SELECT_Y - (WIDE_CARDS if picture.shape[1] > 1920 else 0)
    places = [f"{word}:" + ",".join(str(i) for i, x in enumerate(CARD_X) if shows(cards, f"slot_{word}", (x, y)))
              for word in ("select", "support")]
    return "\t".join([str(dot + 1) if dot is not None else "-", "cancel" if "party_cancel" in _marks(picture) else "-", " ".join(places)])


def _party_sample_of(path: Path) -> tuple[str, str, bytes]:
    whole = _read(path)
    h, w = whole.shape[:2]
    picture = small(whole) if w * 9 == h * 16 else cv2.resize(whole, (round(w * 720 / h), 720), interpolation=cv2.INTER_AREA)
    title = next((t for t in PARTY_LAYOUTS if t in _marks(whole)), None)
    text, again = (_party_text(p, title) for p in (whole, _big(picture)))
    if text != again:
        raise ValueError(f"{path} reads differently when it is small:\n{text}\n{again}")
    return "party_lists" if title else "parties", text, cv2.imencode(".png", picture)[1].tobytes()


def _sample_of(path: Path) -> tuple[str, str, bytes]:
    """The kind of a picture, its line, and the small picture"""
    materials = [face for face, _ in load_faces(kind="materials")]
    whole = _read(path)
    h, w = whole.shape[:2]
    picture = small(whole) if w * 9 == h * 16 else cv2.resize(whole, (round(w * 720 / h), 720), interpolation=cv2.INTER_AREA)
    big, found = _big(picture), _found(whole)
    is_list = any(title in found for title in ("title_card", "title_skill", "title_append"))
    sides = {"spirit": "origins"}
    layout = next((n for n, v in LAYOUTS.items() if is_list and sl.find_tiles(
        sl.tile_view(_part(big, sides.get(n, "middle"))[0], v), v)), None)
    if layout is not None:
        whole, big = (_part(p, sides.get(layout, "middle"))[0] for p in (whole, big))
        pages = [sl.read_page(big, m, layout=LAYOUTS[layout]) for m in (sl.ce_matcher(), None)]
        ces, servants = (max((t.score for t in page if not t.material), default=0) for page in pages)
        matcher = sl.ce_matcher() if ces > servants else None
        text, again = (tiles_text(sl.read_page(p, matcher, layout=LAYOUTS[layout]), materials, ces > servants) for p in (whole, big))
        kind, line = "lists", f"{layout}\t{'ces' if ces > servants else 'servants'}\t{text}"
    elif "title_items" in found:
        kind, text, again = "items", *(_items_text(_part(p, "middle")[0]) for p in (whole, big))
        line = text
    else:
        picture = _menu_only(picture)
        kind, line, text, again = "menus", found, found.split()[::4], _found(_big(picture)).split()[::4]
    if text != again:
        raise ValueError(f"{path} reads differently when it is small:\n{text}\n{again}")
    return kind, line, cv2.imencode(".png", picture)[1].tobytes()


def _comeback_text(picture: np.ndarray, is_daily: bool) -> str:
    if is_daily:
        return " | ".join(f"{q.kind} {q.level} {q.y} {q.class_name or '-'}" for q in read_quests(picture))
    is_empty = shows(picture, "no_servant", NO_SERVANT)
    return f"{'empty' if is_empty else '-'}\t{tiles_text(sl.read_page(picture, None, layout=LEVEL_LIST), [], False)}"


def _comeback_sample_of(path: Path) -> tuple[str, str, bytes]:
    whole = _read(path)
    picture, is_daily = small(whole), find(whole, "title_daily") is not None
    if not is_daily and find(whole, "title_level") is None:
        raise ValueError(f"{path} shows neither the daily quests nor the screen that raises a level")
    if is_daily:  # the rest shows the player
        picture = picture.copy()
        picture[:, :600] = picture[660:] = 0
    text, again = (_comeback_text(p, is_daily) for p in (whole, _big(picture)))
    if [w for w in text.split(" ") if not w.isdigit() or int(w) < 100] != [w for w in again.split(" ") if not w.isdigit() or int(w) < 100]:
        raise ValueError(f"{path} reads differently when it is small:\n{text}\n{again}")
    return "daily" if is_daily else "levels", text, cv2.imencode(".png", picture)[1].tobytes()


class _Seen(raising.RaiseWalk):
    """What it would see of one screen"""

    def __init__(self, picture: np.ndarray) -> None:
        self.picture = picture

    def _shot(self) -> np.ndarray:
        return self.picture

    def _sleep(self, seconds: float) -> None:
        """It does not change."""

    def text(self) -> str:
        needed, qp = map(self._read_number, (raising.NEEDED_QP_AT, QP_AT))
        return "\t".join(str(v or "-") for v in (needed, qp, self._chosen_skill(), self._dialog(raising.OK_BUTTONS, raising.OK_AREA) and "ok"))


def _summon_text(picture: np.ndarray) -> str:
    """The Friend Points and the quartz, their prices, whether each is a banner, a result or a dialog, and who is picked up"""
    frame = Frame(picture, "Kr")
    screens = fp_summon_screen(frame, locations_for(frame)), summons.quartz_screen(picture)
    is_page = summons._page_is_open(picture)
    values = (*(summons.read_counter(picture, c) if any(screens) and "dialog" not in screens else None for c in CURRENCIES),
              *(summons.read_price(picture, c) if "banner" in screens else None for c in CURRENCIES), *screens,
              ",".join(map(str, summons.read_pickup(picture) or ("?",))) if is_page else None)
    return "\t".join("-" if v is None else str(v) for v in values)


def _summon_sample_of(path: Path) -> tuple[str, str, bytes]:
    whole = _read(path)
    picture, is_raise = small(whole), find(whole, "title_skill") is not None or find(whole, "title_ascension") is not None
    text, again = ((_Seen(p).text() if is_raise else _summon_text(p)) for p in (whole, _big(picture)))
    if text != again:
        raise ValueError(f"{path} reads differently when it is small:\n{text}\n{again}")
    return "raises" if is_raise else "summons", text, cv2.imencode(".png", picture)[1].tobytes()


KINDS = {  # command -> the files that it writes, and what makes a sample of a picture
    "samples": (("lists", "items", "menus"), _sample_of), "party": (("parties", "party_lists"), _party_sample_of),
    "comeback": (("daily", "levels"), _comeback_sample_of), "summons": (("summons", "raises"), _summon_sample_of)}


def write_samples(out: Path, pictures: list[Path], command: str = "samples") -> dict[str, int]:
    """Returns how many there are of each kind. Pictures that read differently when they are small are refused."""
    out.mkdir(parents=True, exist_ok=True)
    kinds, sample_of = KINDS[command]
    lines: dict[str, list[str]] = {kind: [] for kind in kinds}
    with ProcessPoolExecutor(WORKERS) as pool:
        for kind, line, data in pool.map(sample_of, pictures):
            name = f"{kind}-{len(lines[kind]):02d}.png"
            (out / name).write_bytes(data)
            lines[kind].append(f"{name}\t{line}\n")
    for kind, rows in lines.items():
        (out / f"{kind}.tsv").write_text("".join(rows), encoding="utf-8", newline="\n")
    return {kind: len(rows) for kind, rows in lines.items()}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m harness.compare_account", description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    for name, about in (("samples", "the menus and lists"), ("party", "the screen of a party and its lists"),
                        ("comeback", "the daily quests and the screen that raises a level"),
                        ("summons", "summons, skills and ascensions")):
        command = commands.add_parser(name, help=about)
        command.add_argument("out", type=Path, help="folder; older samples in it are replaced")
        command.add_argument("pictures", type=Path, nargs="+", help="screenshots of these screens in full size")
    args = parser.parse_args(argv)
    print(write_samples(args.out, args.pictures, args.command))
    return 0


if __name__ == "__main__":
    sys.exit(main())
