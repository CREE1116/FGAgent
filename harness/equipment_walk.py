"""Looks at the Mystic Codes on the screen of the Master Equipment, and changes the one of a party.

That screen shows one Mystic Code, and has a strip with small pictures of all below, where a tap brings another one. The one that
is there when the screen is closed is worn: there is no button for it. The FGAgent app does the same in `account/EquipmentWalk.kt` and `party/MysticCodeChoice.kt`.
"""
from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np

from . import mystic_codes
from .account_walk import CLOSE, FORMATION, LOOK_S, LOOKS, MenuWalk, find
from .executor import ScreenLost
from .party_cards import mystic_code_place
from .party_setup import GEOMETRY, PARTY_ENTRY
from .roster_scanner import load_roster, remember
from .vision import Frame, locations_for

TITLE = "title_equipment"
ICON, ICON_SIZE, ICON_WIDTH = (870, 217), 273, 225  # a little more than the icon, which is so wide
SIDE = round(ICON_SIZE * mystic_codes.SIZE / ICON_WIDTH)
BADGE, EDGE = 12, 3  # rows with the word that only the one has that is worn, and what the picture may be off
MIN_SAME = 0.93  # the two most alike have 0.77
FROM, SWIPE, SWIPE_MS = (1323, 450), 474, 700  # between the text and the skills, where nothing can be tapped
TRIES = 4  # the game ignores a touch now and then
RIGHT, LEFT = 1, -1
# The strip goes from 832 to 1815, and the worn one is in its middle at first. These are the places where its frame is whole
# On a screen that is longer than 16:9, as in the app, all of it is 28 further up
STRIP, STRIP_X, STRIP_Y, PITCH = range(887, 1761), 1323, 976, 120
SCROLL, STILL = 3 * PITCH, 4
MIN_GLOW = 60  # the light blue frame is 96 more green than red, and anything else in the strip 29 at most
MAX_CODES = 60  # there are 27 now


@dataclass(frozen=True)
class Code:
    key: str | None  # None if nobody knows it, e.g. as it is new
    look: np.ndarray
    place: int | None = None  # the middle of its small picture in the strip. None if that is not seen

    def same(self, other: Code) -> bool:
        return _same(self.look, other.look)


def _same(a: np.ndarray, b: np.ndarray) -> bool:
    return float(cv2.matchTemplate(b, a[BADGE:-EDGE, EDGE:-EDGE], cv2.TM_CCOEFF_NORMED).max()) >= MIN_SAME


def place_in_strip(image: np.ndarray) -> int | None:
    """Where the one that is worn has its frame in the strip. The frame is 110 wide."""
    glow = image[..., 1].astype(float) - image[..., 2]
    sides, top = (np.concatenate([[0], glow[rows].mean(axis=0).cumsum()]) for rows in (slice(933, 1024), slice(923, 927)))
    x = np.arange(STRIP.start, STRIP.stop)
    scores = np.min([(line[x + b] - line[x + a]) / (b - a) for line, a, b in ((sides, -54, -51), (sides, 51, 54), (top, -45, 45))],
                    axis=0)
    return int(x[scores.argmax()]) if scores.max() >= MIN_GLOW else None


class EquipmentWalk(MenuWalk):
    """`owned` starts on any screen that is known here, and `wear` on a party screen."""

    def _button(self, image: np.ndarray) -> tuple[int, int] | None:
        frame = Frame(image, "Kr")
        if not (place := mystic_code_place(frame, locations_for(frame))):
            return None
        return GEOMETRY.to_screen(place.center)

    def _is_known(self, image: np.ndarray) -> bool:
        """The party screen before a battle has no title that is known."""
        return super()._is_known(image) or self._button(image) is not None

    def owned(self) -> list[str]:
        """The keys of all that the account has, also of those that the simulator does not know. Changes nothing."""
        self._to_menu("title_formation", FORMATION)
        self._tap(PARTY_ENTRY)
        return self._visit(lambda code: False)

    def wear(self, key: str) -> list[str]:
        """Change that of the party on the screen. If there is no such one, that of before stays. Returns all that were seen on
        the way. Without `key`, that is all there are."""
        return self._visit(lambda code: code.key == key)

    def _visit(self, wanted: Callable[[Code], bool]) -> list[str]:
        self._follow(self._open, TITLE)
        try:
            codes = self._tour(wanted)
            first = codes[0]
            # Every party has its own, and this one may be in use
            if not any(map(wanted, codes)) and not first.same(self._current()) and not any(map(first.same, self._tour(first.same))):
                raise ScreenLost("The Mystic Code of before does not come back")
        finally:
            self._leave()
        return list(dict.fromkeys(code.key for code in codes if code.key))

    def _open(self) -> None:
        for _ in range(LOOKS):
            if at := self._button(self._shot()):
                return self._tap(at)
            self._sleep(LOOK_S)
        raise ScreenLost("The button for the Master Equipment is not on the screen. Nothing more is tapped.")

    def _leave(self) -> None:
        self._wait_for(TITLE)
        self._tap(CLOSE)
        for _ in range(LOOKS):
            image = self._shot()
            if not find(image, TITLE) and (self._button(image) or find(image, "party_cancel")):
                return
            self._sleep(LOOK_S)
        raise ScreenLost("The party screen did not come back from the Master Equipment")

    def _tour(self, wanted: Callable[[Code], bool]) -> list[Code]:
        """From the one that is there to the right until there are no more, and then to the left. The one from before is first.
        It ends with the first one that is wanted, which is then on the screen."""
        codes = [self._current()]
        if wanted(codes[0]):
            return codes
        for way in (RIGHT, LEFT):
            here = self._current()
            for _ in range(MAX_CODES):  # the way back goes over those that are known already
                if (code := self._next(here, way)) is None:
                    break
                is_new = not any(map(code.same, codes))
                if is_new:
                    codes.append(code)
                if wanted(code):
                    return codes
                if not is_new and way == RIGHT:
                    if code.same(codes[0]):  # it goes round
                        return codes
                    break
                here = code
        return codes

    def _next(self, code: Code, way: int) -> Code | None:
        """None if there is nothing more this way."""
        now = code
        for count in range(1, TRIES + 1):
            if now.place is None or count == TRIES:
                self._drag(FROM, -way * SWIPE)
            elif (beside := now.place + way * PITCH) in STRIP:
                self._tap((beside, STRIP_Y))
            else:
                self._drag((STRIP_X, STRIP_Y), -way * SCROLL)
            self._sleep(1.0)
            if not (now := self._current()).same(code):
                return now
        return None

    def _drag(self, middle: tuple[int, int], by: int) -> None:
        x, y = middle
        self.device.swipe(*(round(v * self._scale) for v in (x - by // 2, y, x + by // 2, y)), SWIPE_MS)

    def _current(self) -> Code:
        """Once it stands still."""
        self._wait_for(TITLE)
        before = None
        for _ in range(LOOKS):
            image = self._shot()
            now = None
            if find(image, TITLE):
                icon = self._icon(image)
                now = Code(mystic_codes.which(icon), icon, place_in_strip(image))
            # The strip may still move. The frame in it glows, so it may be missed once
            if now and before and before.same(now) and (None in (before.place, now.place) or abs(before.place - now.place) <= STILL):
                return now
            before = now
            self._sleep(LOOK_S)
        raise ScreenLost("The Master Equipment does not stand still")

    @staticmethod
    def _icon(image: np.ndarray) -> np.ndarray:
        """As large as on the party screen at 720p."""
        x, y = ICON
        gray = cv2.cvtColor(image[y : y + ICON_SIZE, x : x + ICON_SIZE], cv2.COLOR_BGR2GRAY)
        return cv2.resize(gray, (SIDE, SIDE), interpolation=cv2.INTER_AREA)


def wear_best(walk: EquipmentWalk, roster: str | Path, worn: str | None, say: Callable[[str], None]) -> None:
    """Put on the best Mystic Code of the account, on the party screen that is open. What is seen on the way goes into the roster.

    `worn`: what the party has now, None if that is not certain."""
    known, top = mystic_codes.owned(load_roster(roster)), mystic_codes.PRIORITY[0]

    def note(keys: list[str]) -> None:
        if set(keys) != set(known):
            remember(roster, "mystic_codes", list(dict.fromkeys(keys)))

    def look_for(key: str) -> list[str]:
        seen = [k for k in walk.wear(key) if mystic_codes.is_known(k)]
        note([*known, *seen] if key in seen else seen)
        return seen

    if worn == top:
        return note([*known, worn])
    # Nobody has read them yet, so the first look is for the best one that there could be
    own = [*(known or look_for(top)), *([worn] if worn else [])]
    if (best := mystic_codes.best_of(own)) is None:
        return
    note(own)
    if best == worn:
        return
    if not known and best == top:
        return say(f"Mystic Code: {best}")
    say(f"Changing the Mystic Code from {worn or 'one that is not certain'} to {best}")
    if best not in (seen := look_for(best)):  # all of them were seen then
        say(f"The account does not have {best}: {', '.join(seen)}")
        if (best := mystic_codes.best_of(seen)) not in (None, worn):
            walk.wear(best)
