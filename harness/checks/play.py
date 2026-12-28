"""Lets the app play the story in an emulator, keeps the whole log and pictures of where it got stuck, and checks the log.

Only an emulator is ever touched, never a phone. A defeat ends the run at once, before the app could spend Saint Quartz on summons:
the emulator itself looks for it too, so that this also holds if this program or its connection dies.
"""
from __future__ import annotations

import re
import subprocess
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path

import cv2

from ..device import AdbDevice, DeviceError, is_emulator, open_device
from . import run_log

APP = "io.github.fate_grand_automata.test"
GAME = "com.netmarble.fgok"
SERVICE = f"{APP}/io.github.fate_grand_automata.accessibility.TapperService"
KEY_HOME = 3
OVERLAY = "ScriptRunnerService"  # the service that runs while the button lies over the game
RUNS = Path("debug_run_checks")  # pictures of a real account, so git leaves this folder out

STUCK = 150  # seconds without a line until a picture is taken
DEAD = 420  # ... until the run is given up
LATE = 420  # how long a battle may still go on after the time is over
DEFEAT = "FGAgent: Lost [0-9]"
GUARDED = "/data/local/tmp/laplace_checks"  # holds the name of the run that the guards in the emulator belong to

# Where to tap, on a screen of 1920x1080. The app itself is upright. (x, y, seconds to wait after it)
START_APP = ((340, 710, 3), (540, 905, 2), (340, 1125, 2), (872, 1497, 4))
START_GAME = ((960, 700, 25),)
START_RUN = ((96, 565, 4), (1620, 940, 0))


@dataclass
class Run:
    folder: Path
    lines: list[str] = field(default_factory=list)
    pictures: list[Path] = field(default_factory=list)
    end: str = ""


class Player:
    def __init__(self, device: AdbDevice, folder: Path, say: Callable[[str], None] = print, clock: Callable[[], float] = time.monotonic,
                 sleep: Callable[[float], None] = time.sleep) -> None:
        if not is_emulator(device.serial):
            raise DeviceError(f"에뮬레이터가 아니라서 건드리지 않습니다: {device.serial}")
        self.device, self.say, self.clock, self.sleep = device, say, clock, sleep
        self.run = Run(folder)
        self.last = clock()

    def shell(self, *command: str) -> str:
        return self.device._run("shell", *command).decode(errors="replace").strip()

    def picture(self, name: str) -> None:
        path = self.run.folder / f"{datetime.now():%H%M%S}_{name}.png"
        try:
            cv2.imencode(".png", self.device.screenshot())[1].tofile(str(path))
        except (DeviceError, cv2.error) as e:
            self.say(f"화면을 찍지 못함: {e}")
            return
        self.run.pictures.append(path)

    # -- start and end --

    def start(self) -> None:
        self.shell("am", "force-stop", APP)
        self.shell("am", "force-stop", GAME)
        # Stopping the app takes its right to tap away
        self.shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
        self.shell("settings", "put", "secure", "accessibility_enabled", "1")
        # After the game the screen still lies on its side, and the app would too. The home screen turns it upright
        self.device.keyevent(KEY_HOME)
        self.sleep(2)
        self._open(APP, 6)
        self._tap(START_APP)
        if OVERLAY not in self.shell("dumpsys", "activity", "services", APP):
            self.picture("start")
            raise DeviceError(f"앱을 시작하지 못했습니다. 그림을 보고 play.py의 START_APP을 고치세요: {self.run.folder}")
        self._open(GAME, 45)
        self._tap(START_GAME)
        self._tap(START_RUN)

    def _open(self, package: str, wait: float) -> None:
        self.shell("monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1")
        self.sleep(wait)

    def _tap(self, places: tuple[tuple[int, int, float], ...]) -> None:
        for x, y, wait in places:
            self.device.tap(x, y)
            self.sleep(wait)

    def stop(self) -> None:
        self.shell("am", "force-stop", APP)

    def guard(self, seconds: float) -> None:
        """Runs inside the emulator: ends the app at a defeat, and when the time is long over"""
        name = self.run.folder.name
        self.shell(f"echo {name} > {GUARDED}")
        stop = f"[ \\\"\\$(cat {GUARDED})\\\" = {name} ] && am force-stop {APP}"
        for wait in (f"logcat -T 1 -m 1 -e '{DEFEAT}' ScriptMessages:I '*:S'", f"sleep {int(seconds)}"):
            self.shell(f"nohup sh -c \"{wait} > /dev/null; {stop}\" > /dev/null 2>&1 &")

    def unguard(self) -> None:
        """Guards of this run that still wait do nothing any more, so that they can't end a later one"""
        self.shell(f"rm -f {GUARDED}")

    # -- watching --

    def watch(self, minutes: float) -> None:
        """Until the time is over, or a defeat, or nothing happens any more"""
        end = self.clock() + minutes * 60
        shown, is_pictured, self.last = 0, False, self.clock()
        while True:
            self.sleep(1)
            now = self.clock()
            new = self.run.lines[shown:]
            shown += len(new)
            for line in run_log.parse(new):
                self.last, is_pictured = now, False
                self._tell(line)
                if re.match(r"Lost \d", line.text):
                    self.stop()
                    self.run.end = "져서 바로 멈춤"
                    return
                if line.text.startswith("Won in ") and now >= end:
                    self.run.end = "시간이 다 됨"
                    return
            quiet = now - self.last
            if quiet >= STUCK and not is_pictured:
                self.picture("silence")
                is_pictured = True
            if quiet >= DEAD:
                self.run.end = f"{DEAD}초 동안 아무 일도 없어서 멈춤"
                return
            if now >= end + LATE:
                self.run.end = "시간이 다 됨 (전투 중)"
                return

    def _tell(self, line: run_log.Line) -> None:
        if line.text.startswith(("Next battle", "Won in", "Lost", "Raised", "Ascended", "Putting the chosen")):
            self.say(f"{line.time:%H:%M:%S} {line.text}")
        if any(f.severity == run_log.BAD for f in run_log.trouble([line])):
            self.say(f"{line.time:%H:%M:%S} [!] {line.text}")
            self.picture("trouble")


def _follow(device: AdbDevice, run: Run) -> subprocess.Popen:
    """The log goes into the file and the list as it comes: the buffer of the emulator only holds the last minutes"""
    process = subprocess.Popen(
        [*device._base, "logcat", "-v", "time", "-T", "1", "ScriptMessages:I", "AccessibilityGestures:W", "AndroidRuntime:E", "*:S"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, encoding="utf-8", errors="replace")

    def read() -> None:
        with (run.folder / "log.txt").open("a", encoding="utf-8") as file:
            for line in process.stdout:
                file.write(line)
                file.flush()
                run.lines.append(line)

    threading.Thread(target=read, daemon=True).start()
    return process


def play(minutes: float = 30, serial: str = "", apk: Path | None = None, say: Callable[[str], None] = print) -> tuple[Run, str]:
    """@return the run and its report, which also is in its folder"""
    device = open_device(serial, auto_connect=True)
    folder = RUNS / f"{datetime.now():%Y%m%d_%H%M%S}"
    player = Player(device, folder, say)
    folder.mkdir(parents=True)
    if apk:
        subprocess.run([*device._base, "install", "-r", str(apk)], check=True, capture_output=True, timeout=180)
    follower = _follow(device, player.run)
    try:
        player.guard(minutes * 60 + LATE + 300)
        player.start()
        player.watch(minutes)
        player.picture("end")
    finally:
        player.stop()
        player.unguard()
        follower.terminate()
    text = f"끝난 이유: {player.run.end}\n" + run_log.report(run_log.parse(player.run.lines))
    if player.run.pictures:
        text += "\n\n그림\n" + "\n".join(f"- {p}" for p in player.run.pictures)
    (folder / "report.txt").write_text(text, encoding="utf-8")
    return player.run, text
