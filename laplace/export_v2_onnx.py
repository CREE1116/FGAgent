"""Export ChaldeasNet v2 (GDN) to a compact, standalone mobile ONNX model + Kotlin lookup JSON.

    python -m laplace.export_v2_onnx \
        --ckpt data/chaldeas_models/v2_gdn_best.pt \
        --out android/app/src/main/assets/ai/laplace_v2_gdn.onnx \
        --lookup android/app/src/main/assets/ai/v2_gdn_lookup.json

Key optimization for mobile:
  - Precomputes `effect_table = net._read(active_rows)` in fp16 ONLY for rows referenced by KR
    servants, mystic codes, and common command codes (~15K rows -> ~3.5 MB instead of 92 MB raw
    book.npz buffers), removing `EffectReader` from mobile runtime completely.
  - Exports explicit `(16 state tensors, state_in[1,4,32,32]) -> (logits[1,457], value[1,2], state_out[1,4,32,32])`
    and verifies PyTorch vs ONNXRuntime numerical parity (< 1e-3 max diff).
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
from torch import Tensor, nn

from . import accounts
from .chaldeas_net import (
    CARD,
    GLOBAL,
    HAND,
    LATER,
    MASTER,
    SKILL,
    TOKENS,
    UNIT,
    UNITS,
    WIDTH,
    Encoder,
    GLOBAL_NUMBERS,
    UNIT_NUMBERS,
)
from .gdn_net import GDN_DIM, GDN_HEADS, NetV2, load_v2
from .rule import TRIPLES
from .stages import PLACES, WAVES


def _collect_active_rows(encoder: Encoder) -> tuple[np.ndarray, dict[str, object]]:
    """Collect only the book.npz effect rows needed by KR servants & mystic codes, returning:
      - active_old_rows: 1D int64 array mapping compact_row -> original book.npz row (row 0 = empty)
      - lookup: JSON-serializable lookup tables for Kotlin (svtId -> skill/np compact rows, etc.)
    """
    used: set[int] = {0}
    svts = accounts.servants()
    svt_lookup: dict[str, dict[str, object]] = {}

    for sid, s in svts.items():
        cno = int(s.get("collectionNo", 0))
        # Take the latest (strengthened) skill per slot num (1, 2, 3) and latest NP
        by_num: dict[int, int] = {}
        for sk in (s.get("skills") or ()):
            num = int(sk.get("num", 0))
            if 1 <= num <= 3:
                by_num[num] = int(sk["id"])
        skill_rows_lv10 = []
        skill_rows_lv1 = []
        for slot in (1, 2, 3):
            skid = by_num.get(slot, 0)
            r1 = int(encoder.rows("skill", np.array([skid]), 1)[0]) if skid else 0
            r10 = int(encoder.rows("skill", np.array([skid]), 10)[0]) if skid else 0
            used.add(r1)
            used.add(r10)
            skill_rows_lv1.append(r1)
            skill_rows_lv10.append(r10)
        nps = s.get("noblePhantasms") or []
        np_id = int(nps[-1]["id"]) if nps else 0
        np_r1 = int(encoder.rows("np", np.array([np_id]), 1)[0]) if np_id else 0
        np_r5 = int(encoder.rows("np", np.array([np_id]), 5)[0]) if np_id else 0
        used.add(np_r1)
        used.add(np_r5)
        svt_lookup[str(sid)] = {
            "cno": cno,
            "classId": int(s.get("classId", 0)),
            "attr": int(s.get("attribute", 0)) if isinstance(s.get("attribute"), int) else 0,
            "sk1": skill_rows_lv1,
            "sk10": skill_rows_lv10,
            "np1": np_r1,
            "np5": np_r5,
        }

    # Mystic codes (by numeric id) from chaldeas/data/mysticCodes.json
    mc_lookup: dict[str, list[int]] = {}
    for mc in accounts._rows("mysticCodes"):
        mc_id = int(mc.get("id", 0))
        rows = []
        for sk in (mc.get("skills") or ())[:3]:
            skid = int(sk["id"]) if isinstance(sk, dict) else int(sk)
            r10 = int(encoder.rows("skill", np.array([skid]), 10)[0])
            used.add(r10)
            rows.append(r10)
        while len(rows) < 3:
            rows.append(0)
        mc_lookup[str(mc_id)] = rows

    active_old = np.array(sorted(used), dtype=np.int64)
    old_to_new = {int(old): new for new, old in enumerate(active_old.tolist())}

    # Remap lookup rows to compact indices
    for entry in svt_lookup.values():
        entry["sk1"] = [old_to_new[r] for r in entry["sk1"]]  # type: ignore[index]
        entry["sk10"] = [old_to_new[r] for r in entry["sk10"]]  # type: ignore[index]
        entry["np1"] = old_to_new[entry["np1"]]  # type: ignore[index]
        entry["np5"] = old_to_new[entry["np5"]]  # type: ignore[index]
    for k, rows in mc_lookup.items():
        mc_lookup[k] = [old_to_new[r] for r in rows]

    lookup = {
        "n_rows": len(active_old),
        "triples": [[int(a), int(b), int(c)] for a, b, c in TRIPLES],
        "servants": svt_lookup,
        "mystic_codes": mc_lookup,
    }
    return active_old, lookup


class OnnxNetV2Wrapper(nn.Module):
    """Standalone ONNX-exportable wrapper around NetV2 with pre-baked fp16 effect_table."""

    def __init__(self, net: NetV2, active_old_rows: np.ndarray) -> None:
        super().__init__()
        self.net = net
        with torch.no_grad():
            rows_t = torch.as_tensor(active_old_rows, dtype=torch.long)
            # Chunked pre-computation to avoid peak RAM spike
            chunks = []
            for start in range(0, len(rows_t), 2048):
                chunks.append(net._read(rows_t[start:start + 2048]).half())
            emb = torch.cat(chunks, dim=0)
            emb[0].zero_()
        self.register_buffer("effect_table", emb)  # (N_compact, WIDTH) float16

    def forward(
        self,
        glob: Tensor,
        unit_numbers: Tensor,
        unit_class: Tensor,
        unit_attribute: Tensor,
        unit_exists: Tensor,
        unit_effects: Tensor,
        buffs: Tensor,
        buff_amount: Tensor,
        buff_marks: Tensor,
        who: Tensor,
        master: Tensor,
        owner: Tensor,
        color: Tensor,
        np_color: Tensor,
        card: Tensor,
        codes: Tensor,
        state_in: Tensor,
    ) -> tuple[Tensor, Tensor, Tensor]:
        net = self.net
        n = glob.shape[0]
        device = glob.device
        et = self.effect_table.float()

        skills = et[unit_effects.long()].view(n, UNITS + WAVES * PLACES, 4, WIDTH)
        master_emb = et[master.long()]
        codes_emb = et[codes.long()].view(n, HAND, 2, WIDTH)

        units = (
            net.unit(unit_numbers)
            + net.of_class(unit_class.long())
            + net.of_attribute(unit_attribute.long())
            + skills.sum(2)
        )
        buff_emb = (
            (net.buff(buffs.long()) + net.buff_amount(buff_amount) + net.buff_mark(buff_marks.long()).sum(-2))
            * (buffs > 0).float().unsqueeze(-1)
        ).sum(2)
        who_emb = net.who(who.long())
        now, later = units[:, :UNITS] + buff_emb, units[:, UNITS:]
        now = now + torch.cat([who_emb[:, :3], torch.zeros(n, 6, WIDTH, device=device), who_emb[:, 3:]], 1)

        owner_l = owner.long()
        cards = net.card(card) + net.color(color.long()) + codes_emb[:, :, 0] + net.fired(codes_emb[:, :, 1])
        cards = cards + now.gather(1, owner_l.unsqueeze(-1).expand(-1, -1, WIDTH))
        z = torch.cat(
            [net.everything(glob).unsqueeze(1), now, cards, skills[:, :3].flatten(1, 2), master_emb, later], 1
        ) + net.place

        there = torch.ones(n, TOKENS, dtype=torch.bool, device=device)
        there = torch.cat([there[:, :UNIT], unit_exists[:, :UNITS], there[:, CARD:LATER], unit_exists[:, UNITS:]], dim=1)
        bias = torch.zeros(n, 1, 1, TOKENS, device=device).masked_fill(~there[:, None, None], -1e4)
        x_dict = {
            "owner": owner,
            "color": color,
            "np_color": np_color,
            "unit_class": unit_class,
        }
        if net.special:
            bias = bias + net._relations(x_dict, owner_l)
        else:
            bias = bias.expand(-1, -1, TOKENS, -1)
        for layer in net.layers:
            z = layer(z, bias)
        z = net.last(z)

        mem, state_out = net.gdn(z, state_in, use_hand=True)
        z = net.inject_memory(z, mem, use_hand=True)
        logits = net.actions(z, x_dict)
        val = net.value(z[:, GLOBAL])
        return logits, val, state_out


INPUT_NAMES = [
    "global", "unit_numbers", "unit_class", "unit_attribute", "unit_exists",
    "unit_effects", "buffs", "buff_amount", "buff_marks", "who",
    "master", "owner", "color", "np_color", "card", "codes", "state_in",
]
OUTPUT_NAMES = ["logits", "value", "state_out"]


def export(ckpt_path: Path, out_onnx: Path, out_lookup: Path) -> None:
    encoder = Encoder()
    net = load_v2(ckpt_path, encoder, "cpu")
    net.eval()

    active_old, lookup = _collect_active_rows(encoder)
    wrapper = OnnxNetV2Wrapper(net, active_old).eval()

    n_units = UNITS + WAVES * PLACES
    dummy = (
        torch.zeros(1, GLOBAL_NUMBERS, dtype=torch.float32),
        torch.zeros(1, n_units, UNIT_NUMBERS, dtype=torch.float32),
        torch.zeros(1, n_units, dtype=torch.int32),
        torch.zeros(1, n_units, dtype=torch.int32),
        torch.ones(1, n_units, dtype=torch.bool),
        torch.zeros(1, n_units, 4, dtype=torch.int32),
        torch.zeros(1, 12, 16, dtype=torch.int32),
        torch.zeros(1, 12, 16, 3, dtype=torch.float32),
        torch.zeros(1, 12, 16, 4, dtype=torch.int32),
        torch.zeros(1, 6, dtype=torch.int32),
        torch.zeros(1, 3, dtype=torch.int32),
        torch.zeros(1, 5, dtype=torch.int32),
        torch.ones(1, 5, dtype=torch.int32),
        torch.ones(1, 3, dtype=torch.int32),
        torch.ones(1, 5, 2, dtype=torch.float32),
        torch.zeros(1, 5, 2, dtype=torch.int32),
        torch.zeros(1, GDN_HEADS, GDN_DIM, GDN_DIM, dtype=torch.float32),
    )

    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    out_lookup.parent.mkdir(parents=True, exist_ok=True)
    torch.onnx.export(
        wrapper,
        dummy,
        str(out_onnx),
        input_names=INPUT_NAMES,
        output_names=OUTPUT_NAMES,
        opset_version=17,
        do_constant_folding=True,
        dynamo=False,
    )
    out_lookup.write_text(json.dumps(lookup, separators=(",", ":")), encoding="utf-8")

    # Verify ONNXRuntime numerical parity vs PyTorch wrapper
    with torch.no_grad():
        pt_lg, pt_v, pt_s = wrapper(*dummy)
    sess = ort.InferenceSession(str(out_onnx), providers=["CPUExecutionProvider"])
    feed = {name: t.numpy() for name, t in zip(INPUT_NAMES, dummy, strict=True)}
    ort_lg, ort_v, ort_s = sess.run(OUTPUT_NAMES, feed)

    diff_lg = float(np.abs(pt_lg.numpy() - ort_lg).max())
    diff_v = float(np.abs(pt_v.numpy() - ort_v).max())
    diff_s = float(np.abs(pt_s.numpy() - ort_s).max())
    size_mb = out_onnx.stat().st_size / (1024 * 1024)
    lk_kb = out_lookup.stat().st_size / 1024
    print(f"Exported {out_onnx} ({size_mb:.2f} MB) + {out_lookup} ({lk_kb:.1f} KB, {len(active_old)} compact rows)")
    print(f"Parity vs PyTorch | logits max_diff={diff_lg:.2e} | value={diff_v:.2e} | state={diff_s:.2e}")
    assert diff_lg < 1e-3 and diff_v < 1e-3 and diff_s < 1e-3, "ONNX parity check failed!"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ckpt", type=Path, default=Path("data/chaldeas_models/v2_gdn_best.pt"))
    parser.add_argument("--out", type=Path, default=Path("android/app/src/main/assets/ai/laplace_v2_gdn.onnx"))
    parser.add_argument("--lookup", type=Path, default=Path("android/app/src/main/assets/ai/v2_gdn_lookup.json"))
    args = parser.parse_args()
    export(args.ckpt, args.out, args.lookup)


if __name__ == "__main__":
    main()
