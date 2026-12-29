"""What makes the files of the app and checks its logs stays in Python. The code that plays the game here will go, so nothing that
stays may need it."""
import subprocess
import sys

import pytest

STAYS = ("game_data", "missions", "side_quests", "story_battles", "quest_row", "face_cache", "port_menus", "port_account", "port_decks",
         "port_growth", "app_account", "mock_battle", "checks.run_log", "checks.missed")
PLAYS = {"device", "executor", "policy", "account_walk", "party_setup", "raising", "summons", "menus", "daily_quests", "equipment_walk",
         "list_scroll", "loop", "navigator", "story_run", "screens", "formation", "tools", "mcp_server", "app", "overlay"}


@pytest.mark.parametrize("name", STAYS)
def test_it_does_not_need_what_plays_the_game(name):
    code = f"import sys, harness.{name}; print(*(m for m in sys.modules if m.startswith('harness.')))"
    loaded = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, check=True).stdout.split()

    assert f"harness.{name}" in loaded
    assert {m.removeprefix("harness.") for m in loaded} & PLAYS == set()
