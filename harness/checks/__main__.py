"""`python -m harness.checks missed|log|play`: see the README of the harness."""
from __future__ import annotations

import argparse
import sys
from datetime import datetime
from pathlib import Path

from . import missed, play, run_log


def main() -> None:
    parser = argparse.ArgumentParser(prog="python -m harness.checks", description="Looks for what the app and its models do wrong")
    commands = parser.add_subparsers(dest="command", required=True)

    of_model = commands.add_parser("missed", help="choices of the battle model where something else was better, in the simulator")
    of_model.add_argument("--kinds", default=",".join(missed.KINDS), help=f"battles: {', '.join(missed.KINDS)}")
    of_model.add_argument("--minutes", type=float, default=5.0)
    of_model.add_argument("--model", type=Path, default=missed.MODEL)
    of_model.add_argument("--first", type=int, default=0, help="number of the first battle, to see others than the last time")
    of_model.add_argument("--plain", action="store_true", help="the model alone, without what the app does for the Order Change")
    of_model.add_argument("--save", type=Path, help="write all decisions into this file")

    of_log = commands.add_parser("log", help="what looks wrong in the log of a run")
    of_log.add_argument("file", help="output of adb logcat, or lines of the app's log. - reads them from the standard input")

    of_app = commands.add_parser("play", help="let the app play the story in the emulator, and check what it did")
    of_app.add_argument("--minutes", type=float, default=30.0)
    of_app.add_argument("--serial", default="", help="of the emulator. Without it, it is looked for")
    of_app.add_argument("--apk", type=Path, help="install this one first")

    args = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    if args.command == "missed":
        found, ends = missed.search(args.kinds.split(","), minutes=args.minutes, model=args.model, votes=not args.plain, first=args.first)
        if args.save:
            missed.save(args.save, found)
        print(f"{datetime.now():%Y-%m-%d %H:%M} {args.model.name}")
        print(missed.report(found, ends))
    elif args.command == "play":
        print(play.play(args.minutes, args.serial, args.apk, say=lambda text: print(text, flush=True))[1])
    else:
        text = sys.stdin.read() if args.file == "-" else Path(args.file).read_text(encoding="utf-8", errors="replace")
        lines = run_log.parse(text.splitlines())
        print(run_log.report(lines))
        if any(f.severity == run_log.BAD for f in run_log.check(lines)):
            sys.exit(1)


if __name__ == "__main__":
    main()
