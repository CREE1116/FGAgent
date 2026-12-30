"""What the table of the engine leaves out of a skill, by the rows of `book.npz`.

    marks    the traits of a buff itself. Only they tell sleep, stun, charm and petrification apart: all are "cannot act"
    inside   the skills that a buff sets off later (after some turns, when hit, ...). The table has only their number
"""
from __future__ import annotations

import json
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import numpy as np

import chaldeas as ce

MARKS, INSIDE = 6, 2


def _buffs(doc: Any) -> Iterator[dict[str, Any]]:
    todo = [doc]
    while todo:
        x = todo.pop()
        if isinstance(x, list):
            todo += x
        elif isinstance(x, dict):
            yield from (b for b in x.get("buffs") or () if isinstance(b, dict) and "vals" in b)
            todo += x.values()


def build(folder: Path) -> dict[str, np.ndarray]:
    """`inside` counts from 1 in the list of all skills by row and level, as the encoder has it. 0 = nothing"""
    phases = [json.loads(f.read_text(encoding="utf-8")) for f in sorted(folder.glob("questPhases.*.json"))]
    files = [folder / "baseFunctions.json", *sorted((folder / "atlas").glob("*/*.json"))]
    marks: dict[int, list[int]] = {}
    for doc in (*phases, *(json.loads(f.read_text(encoding="utf-8")) for f in files)):
        for b in _buffs(doc):
            marks.setdefault(b["id"], [t["id"] if isinstance(t, dict) else t for t in b["vals"]][:MARKS])
    book = ce.SkillBook(folder, folder / "atlas")
    book.add(phases)
    with np.load(folder / "book.npz") as f:
        ids = {kind: f[f"{kind}_ids"] for kind in ("skill", "np")}
        levels = {kind: f[f"{kind}_effects"].shape[1] for kind in ids}
        effects = f["skill_effects"].shape[3]
    row = {int(id): r for r, id in enumerate(ids["skill"]) if r}
    out = {"buff_ids": np.array(sorted(marks)), "buff_marks": np.zeros((len(marks), MARKS), np.int32)}
    for r, id in enumerate(out["buff_ids"]):
        out["buff_marks"][r, :len(marks[id])] = marks[id]
    for kind in ids:
        m = np.zeros((len(ids[kind]), effects, MARKS), np.int32)
        inside = np.zeros((len(ids[kind]), levels[kind], INSIDE), np.int32)
        for r, id in enumerate(ids[kind][1:].tolist(), 1):
            found = book.of(kind)[id]["effects"]
            for i, e in enumerate(found[:effects]):
                got = marks.get(e["buffId"], ())
                m[r, i, :len(got)] = got
            for lv in range(levels[kind]):
                n = 0
                for e in found:
                    v = e["values"][0] if "function" in e["buff"].lower() and e["values"] else None
                    v = v[min(lv, len(v) - 1)] if v else {}
                    if (at := row.get(v.get("Value"))) and n < INSIDE:
                        inside[r, lv, n] = 1 + at * levels["skill"] + min(max(int(v.get("Value2", 1)), 1), levels["skill"]) - 1
                        n += 1
        out |= {f"{kind}_marks": m, f"{kind}_inside": inside}
    return out


def load(folder: Path) -> dict[str, np.ndarray]:
    file, book = folder / "gimmicks.npz", folder / "book.npz"
    if not file.exists() or file.stat().st_mtime < book.stat().st_mtime:
        part = folder / "gimmicks.part.npz"
        np.savez_compressed(part, **build(folder))
        part.replace(file)
    with np.load(file) as f:
        return {k: f[k] for k in f.files}
