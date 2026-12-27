"""The pages of the controller in the Android app are the same files."""
import json
import re
from pathlib import Path

from harness.app import UI
from harness.port_ui import copy_pages

CATALOG = Path(__file__).parents[1] / "android/app/src/main/assets/account/catalog.json"


def test_the_app_gets_the_same_pages(tmp_path):
    out = tmp_path / "laplace"
    assert {"index.html", "app.js", "app.css"} <= set(copy_pages(out))
    assert copy_pages(out) == []
    for page in out.iterdir():
        assert page.read_bytes() == (UI / page.name).read_bytes()


def test_only_what_changed_is_copied_and_what_is_gone_is_removed(tmp_path):
    copy_pages(tmp_path)
    (tmp_path / "app.js").write_text("old", encoding="utf-8")
    (tmp_path / "gone.js").write_text("old", encoding="utf-8")
    assert copy_pages(tmp_path) == ["app.js"]
    assert not (tmp_path / "gone.js").exists()


def test_every_class_has_its_icon_and_name():
    names = re.search(r"const CLASSES = \{(.*?)\};", (UI / "app.js").read_text(encoding="utf-8"), re.S)[1]
    named = set(re.findall(r"(\w+): \"", names))
    assert {path.stem.removeprefix("class-") for path in UI.glob("class-*.png")} == named | {"all", "extra"}
    # The pages take every kind of Beast for the same class
    servants = json.loads(CATALOG.read_text(encoding="utf-8"))["servants"]
    assert {re.sub("^beast.*", "beast", servant[2]) for servant in servants} <= named
