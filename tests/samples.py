"""Crops of real screenshots of the game (`harness/assets/samples`).

They stay on the PC where they were made and are not in git, so a test that needs one is skipped everywhere else.
"""
from __future__ import annotations

import cv2
import numpy as np
import pytest

from harness.geometry import SCRIPT_TO_IMAGE, Point
from harness.party_reader import COST_Y
from harness.vision import ASSETS, load_template

SAMPLES = ASSETS / "samples"
HERE = any(SAMPLES.glob("*.png"))
needs_samples = pytest.mark.skipif(not HERE, reason="the crops of real screenshots are not on this PC")


def sample_picture(name: str, flags: int = cv2.IMREAD_COLOR) -> np.ndarray:
    if not HERE:
        pytest.skip("the crops of real screenshots are not on this PC")
    return cv2.imdecode(np.fromfile(SAMPLES / name, np.uint8), flags)


def draw_costs(image: np.ndarray, loc, slots=range(6)) -> None:
    """The word COST on the cards of the party screen, from which their places are measured."""
    word = load_template("marks/party_cost", "Kr")
    scale = loc.geo.scale / SCRIPT_TO_IMAGE
    word = cv2.resize(word, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA if scale < 1 else cv2.INTER_CUBIC)
    for slot in slots:
        x, y = loc.geo.to_screen(Point(loc._party_card(slot, 6, 0, 0, 0).x, COST_Y - loc.party_up))
        image[y : y + word.shape[0], x : x + word.shape[1]] = word.reshape(*word.shape, *[1] * (image.ndim - 2))
