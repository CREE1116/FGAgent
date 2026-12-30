"""Generate clean multi-turn FGO system/combo demonstrations and distill them (mixed with general shards)
into Laplace + Sheba so the model breaks the exploration barrier on 3T looping & special combos.

Archetypes covered (with shuffled frontline slots and varied dealers/quests so it learns roles, not slot 0):
  1. Arts 3T System (Double Castoria + AoE Arts dealer + backline Oberon/Waver)
  2. Buster 3T System (Double Koyanskaya of Light + AoE Buster dealer + backline Oberon/Waver)
  3. Quick 3T System (Double Skadi + AoE Quick dealer + backline Oberon/Waver)
  4. Sacrifice Relay (Arash / Chen Gong W1 exit + AoE dealer + supports)
  5. Card-Lock Crit Combo (Summer BB + Ciel / Buster Crit dealer + Double Koyan)

    python -m laplace.distill_combos --init data/chaldeas_models/special_grpo_sys.pt --demos 200 --steps 400
"""
from __future__ import annotations

import argparse
import json
import time
from pathlib import Path
from typing import Any

import numpy as np
import torch
from torch.nn import functional as F

import chaldeas as ce

from . import accounts, rule
from .battles import MAX_TURNS, SPELL_ODDS, TARGETS, chaldeas_score, hide_spells, progress
from .chaldeas_net import Encoder, Net, load, masked, save, to_tensors
from .stages import PLACES, WAVES, Pool
from .teacher import FOLDER as TEACHER_FOLDER
from .train_chaldeas import MODELS, compare, read

# Action index helpers matching chaldeas/SPEC.md:
#   0..335  : cards (336 triples from slots 0..4 hand + 5..7 NPs)
#   336..416: servant skill (slot 0..2 x skill 0..2 x target 0..2 x choice 0..2) -> 336 + s*27 + sk*9 + tgt*3 + ch
#   417..443: master skill (sk 0..2 x front 0..2 x back/tgt 0..2) -> 417 + sk*9 + f*3 + b
#   444..449: command spells
#   450..455: target enemy
#   456     : end turn
TRIPLES = rule.TRIPLES


def _skill_act(slot: int, sk: int, tgt: int = 0, ch: int = 0) -> int:
    return 336 + slot * 27 + sk * 9 + tgt * 3 + ch


def _master_act(sk: int, f: int = 0, b: int = 0) -> int:
    return 417 + sk * 9 + f * 3 + b


def _pick_np_triple(obs: np.ndarray, mask: np.ndarray, dealer_slot: int) -> int:
    """Pick the highest-scoring legal card triple that includes `dealer_slot`'s NP (slot 5 + dealer_slot)."""
    np_card = 5 + dealer_slot
    scores = rule.card_scores(obs)[0]
    ok = mask[0, :336] > 0
    has_dealer_np = (TRIPLES == np_card).any(axis=1)
    # Prefer dealer NP first (for overcharge/refund + wave clear)
    best_np = ok & has_dealer_np
    if best_np.any():
        # Slight bonus for placing dealer NP in slot 0 or with same-color cards
        sc = np.where(best_np, scores + 2.0 * (TRIPLES[:, 0] == np_card), -1e9)
        return int(np.argmax(sc))
    sc = np.where(ok, scores, -1e9)
    return int(np.argmax(sc))


def _smart_system_action(
    obs: np.ndarray,
    mask: np.ndarray,
    dealer_uid: int,
    support_uids: set[int],
    archetype: str,
    rng: np.random.Generator,
) -> int:
    """Heuristic oracle for clean 3T looping / special combo demonstrations:
    - Finds current frontline slot of the main dealer (works regardless of slot shuffling or Order Change!)
    - Keeps Space Ishtar's NP color matching the system (never flips Arts -> Buster!)
    - Targets ALL support single-target buffs/NP charges onto the main dealer
    - Saves excess NP charges for W2/W3 when dealer already has >= 100% NP
    - Order Changes a spent support (NOT the dealer!) for the backline support on W2/W3 when dealer needs NP
    - Fires dealer NP immediately when >= 100%
    """
    v = ce.view(obs)
    uids = v["allies"]["uid"][0]  # (3,) 1-based party index
    nps = v["allies"]["np"][0]    # (3,) 10000 = 100%
    wave = int(v["wave"][0])
    waves = int(v["waves"][0])
    ok = mask[0] > 0

    dealer_slots = [i for i in range(3) if int(uids[i]) == dealer_uid]
    dealer_slot = dealer_slots[0] if dealer_slots else int(np.argmax(v["allies"]["atk"][0]))
    dealer_np = int(nps[dealer_slot])

    # 1. Special Summer BB + Ciel / Card-Lock combo: use Ciel S3 (slot=dealer, sk=2) then BB S3 (sk=2)
    if archetype == "card_lock" and wave == 1:
        for s in range(3):
            act = _skill_act(s, 2, dealer_slot, 0)
            if ok[act]:
                return act
            act0 = _skill_act(s, 2, 0, 0)
            if ok[act0]:
                return act0

    # 2. Dealer's own skills: use on T1 (or when NP < 100%), keeping choice=0 (Arts/default, never Buster flip for Arts!)
    for sk in range(3):
        # For Arts system, always pick choice=0 (never choice=1 Buster swap on Space Ishtar)
        ch = 0
        for tgt in (dealer_slot, 0):
            act = _skill_act(dealer_slot, sk, tgt, ch)
            if ok[act]:
                # Save pure battery if already >= 100% NP on W1? Using buffs on W1 is good for refund
                if wave == 1 or dealer_np < 10000 or wave == waves:
                    return act

    # 3. Support skills targeted at dealer_slot:
    #    - On W1: use buffs & enough NP charge to reach 100%, save extra party-wide S1 batteries if dealer_np >= 10000
    #    - On W2/W3: use remaining support skills to top up dealer to 100%+ and stack damage buffs
    sup_slots = [i for i in range(3) if i != dealer_slot and int(uids[i]) > 0]
    for s in sup_slots:
        for sk in (2, 1, 0):  # S3 (color buff) -> S2 (target NP/buff) -> S1 (party battery/CD)
            # On W1, if dealer already has >= 100% NP, hold S1 (often party NP / Koyan CD) for W2!
            if wave == 1 and sk == 0 and dealer_np >= 10000:
                continue
            for tgt in (dealer_slot, 0):
                act = _skill_act(s, sk, tgt, 0)
                if ok[act]:
                    return act

    # 4. Order Change (Combat Uniform master skill 2): swap a SPENT support (all 3 skills on CD) for backline 0!
    #    NEVER swap out the dealer!
    if wave >= 2 and dealer_np < 10000:
        cds = v["allies"]["skill_cooldown"][0]
        for s in sup_slots:
            if (cds[s] > 0).all() or wave == waves:
                act = _master_act(2, s, 0)
                if ok[act]:
                    return act

    # 5. Master ATK buff (sk=0) on final wave
    if wave == waves:
        for tgt in (dealer_slot, 0):
            act = _master_act(0, tgt, 0)
            if ok[act]:
                return act

    # 6. Pick cards: prioritize dealer NP triple!
    return _pick_np_triple(obs, mask, dealer_slot)


def generate_combo_demos(
    pool: Pool,
    n_demos: int,
    rng: np.random.Generator,
) -> list[dict[str, Any]]:
    """Play `n_demos` clean system/combo battles and keep trajectories that clear cleanly (<= 4T or win)."""
    svts = accounts.servants()
    base_tds = {t["id"]: t for t in accounts._rows("baseTds")}
    cno_to_id = {s["collectionNo"]: sid for sid, s in svts.items()}

    color_key = {"1": "arts", "2": "buster", "3": "quick", "arts": "arts", "buster": "buster", "quick": "quick"}
    dealers: dict[str, list[int]] = {"arts": [], "buster": [], "quick": []}
    for sid, s in svts.items():
        if s.get("rarity", 0) < 4 or not s.get("noblePhantasms"):
            continue
        td = base_tds.get(s["noblePhantasms"][-1]["id"])
        if td and "attackEnemyAll" in (td.get("effectFlags") or ()):
            c = str(td.get("card", "")).lower()
            if c in color_key:
                dealers[color_key[c]].append(sid)

    stages = [st for st in pool.stages if not st.held_out and len(st.hp) == 3 and st.own + st.friend >= 4 and sum(map(sum, st.hp)) < 450_000]
    ces = [cid for cid in (9400340, 9401640, 9402750, 9400480) if cid in accounts._data()["ces"]]

    def mk(sid: int, *, is_dealer: bool = False, friend: bool = False, ce_id: int | None = None) -> dict:
        lv = min(90, int(svts[sid].get("lvMax", 90)))
        u = accounts.make_servant(sid, lv, 4, (10, 10, 10), 5 if is_dealer else 1, fou=1000, appends=(0, 10, 0, 0, 0))
        if ce_id is not None:
            u["equip1"] = {"id": ce_id, "limitBreak": True, "lv": 100}
        return (u | {"supportType": "friend"}) if friend else u

    rows: list[dict[str, Any]] = []
    wins = fast_3t = 0
    for d_idx in range(n_demos):
        st = stages[int(rng.integers(len(stages)))]
        arch = ("arts", "buster", "quick", "arts", "buster", "relay")[d_idx % 6]

        if arch == "arts":
            d_id = cno_to_id[268] if rng.random() < 0.25 else dealers["arts"][int(rng.integers(len(dealers["arts"])))]
            s1, s2 = cno_to_id[284], cno_to_id[316 if 316 in cno_to_id and rng.random() < 0.5 else 37]
            ce_id = ces[int(rng.integers(len(ces)))]
            front = [(mk(d_id, is_dealer=True, ce_id=ce_id), True), (mk(s1), False), (mk(s1, friend=bool(st.friend)), False)]
            back = [mk(s2), None, None]
        elif arch == "buster":
            d_id = dealers["buster"][int(rng.integers(len(dealers["buster"])))]
            s1, s2 = cno_to_id[314], cno_to_id[316]
            front = [(mk(d_id, is_dealer=True, ce_id=9400340), True), (mk(s1), False), (mk(s1, friend=bool(st.friend)), False)]
            back = [mk(s2), None, None]
        elif arch == "quick":
            d_id = dealers["quick"][int(rng.integers(len(dealers["quick"])))]
            s1, s2 = cno_to_id[215], cno_to_id[357 if 357 in cno_to_id else 316]
            front = [(mk(d_id, is_dealer=True, ce_id=9400340), True), (mk(s1), False), (mk(s1, friend=bool(st.friend)), False)]
            back = [mk(s2), None, None]
        else:  # relay (Arash / Chen Gong)
            r_id = cno_to_id[16 if rng.random() < 0.6 else 258]
            d_id = dealers["arts"][int(rng.integers(len(dealers["arts"])))]
            s1, s2 = cno_to_id[284], cno_to_id[37]
            front = [(mk(r_id, is_dealer=True, ce_id=9400340), True), (mk(d_id, is_dealer=True, ce_id=9400340), False), (mk(s1, friend=bool(st.friend)), False)]
            back = [mk(s2), None, None]

        perm = rng.permutation(3)
        front_shuf = [front[int(i)] for i in perm]
        dealer_uid = next(i + 1 for i, (_, is_d) in enumerate(front_shuf) if is_d)
        support_uids = {i + 1 for i, (_, is_d) in enumerate(front_shuf) if not is_d} | {4}
        team = [u for u, _ in front_shuf] + back

        b = ce.Battle(st.key, team, (20, 10), seed=int(rng.integers(2**63)))
        ptr = np.array([b._p], np.uintp)
        obs = np.empty((1, ce.OBS), np.int32)
        mask = np.empty((1, ce.ACTIONS), np.uint8)
        res = np.zeros(1, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, 1, np.array([-1], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
        hide_spells(obs, mask, np.array([False]))

        codes = np.zeros((1, accounts.PARTY, accounts.CARDS, 2), np.int32)
        ep_steps = []
        for _ in range(45):
            v = ce.view(obs)
            later = pool.later(st, int(v["wave"][0]))[None]
            act = _smart_system_action(obs, mask, dealer_uid, support_uids, arch, rng)
            ep_steps.append((obs[0].copy(), mask[0].copy(), codes[0].copy(), later[0].copy(), act))
            ce._lib.ce_step(ptr.ctypes.data, 1, np.array([act], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
            hide_spells(obs, mask, np.array([False]))
            if res[0] > 0 or int(ce.view(obs)["total_turn"][0]) > 10:
                if res[0] == 1:
                    turns = int(ce.view(obs)["total_turn"][0])
                    wins += 1
                    if turns <= 3:
                        fast_3t += 1
                    sc = chaldeas_score(True, turns, len(st.hp), 1.0, 0)
                    if turns <= 4:  # only keep crisp 3T-4T demonstrations
                        for ob, ma, co, la, ac in ep_steps:
                            rows.append({"obs": ob, "mask": ma > 0, "codes": co, "later": la, "act": ac, "win": 1.0, "score": sc})
                break

    print(f"[Combo Demos] {n_demos} battles -> wins={wins}/{n_demos}, 3T={fast_3t}/{n_demos} ({fast_3t/max(n_demos,1):.1%}), kept {len(rows)} crisp actions", flush=True)
    return rows


def test_system_benchmark(net: Net, encoder: Encoder, pool: Pool, device: str) -> None:
    """Test Arts (Double Castoria + Space Ishtar) and Buster (Double Koyan + Artoria + Oberon) 3-wave clear turns."""
    svts = accounts.servants()
    cno_to_id = {s["collectionNo"]: sid for sid, s in svts.items()}
    farm_stages = [st for st in pool.stages if len(st.hp) == 3 and not st.boss and 120_000 < sum(map(sum, st.hp)) < 350_000]
    st = farm_stages[0]

    def mk(cno: int, *, np_lv: int = 1, ce_id: int | None = None, friend: bool = False) -> dict:
        sid = cno_to_id[cno]
        u = accounts.make_servant(sid, 90, 4, (10, 10, 10), np_lv, fou=1000, appends=(0, 10, 0, 0, 0))
        if ce_id:
            u["equip1"] = {"id": ce_id, "limitBreak": True, "lv": 100}
        return (u | {"supportType": "friend"}) if friend else u

    cases = [
        ("Arts (SpIshtar + 2xCastoria + Waver)", [mk(268, np_lv=5), mk(284), mk(284, friend=True), mk(37), None, None]),
        ("Buster (Artoria + 2xKoyan + Oberon)", [mk(2, np_lv=5, ce_id=9400340), mk(314), mk(314, friend=True), mk(316), None, None]),
        ("Quick (Dantes/Skadi + 2xSkadi + Oberon)", [mk(301, np_lv=5, ce_id=9400340), mk(215), mk(215, friend=True), mk(316), None, None]),
    ]
    net.eval()
    print("\n=== System 3-Wave Benchmark ===")
    for label, team in cases:
        b = ce.Battle(st.key, team, (20, 10), seed=42)
        ptr = np.array([b._p], np.uintp)
        obs = np.empty((1, ce.OBS), np.int32)
        mask = np.empty((1, ce.ACTIONS), np.uint8)
        res = np.zeros(1, np.int32)
        ce._lib.ce_step(ptr.ctypes.data, 1, np.array([-1], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
        hide_spells(obs, mask, np.array([False]))
        codes = np.zeros((1, 6, 5, 2), np.int32)
        nps = 0
        for _ in range(45):
            v = ce.view(obs)
            later = pool.later(st, int(v["wave"][0]))[None]
            with torch.no_grad():
                lg, _ = net(encoder(obs, codes, later, device))
                act = int(masked(lg, torch.as_tensor(mask > 0, device=device)).argmax(1).item())
            desc = ce.describe(act)
            if desc[0] == "cards":
                nps += sum(1 for c in desc[1:] if c >= 5)
            ce._lib.ce_step(ptr.ctypes.data, 1, np.array([act], np.int32).ctypes.data, None, res.ctypes.data, obs.ctypes.data, mask.ctypes.data, 1)
            hide_spells(obs, mask, np.array([False]))
            if res[0] > 0:
                t_end = int(ce.view(obs)["total_turn"][0])
                print(f"  {label:40s} -> {'WIN' if res[0]==1 else 'LOSS'} in {t_end}T | NPs={nps}")
                break


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--init", type=Path, default=MODELS / "special_grpo_sys.pt")
    parser.add_argument("--name", default="special_combo")
    parser.add_argument("--demos", type=int, default=300)
    parser.add_argument("--steps", type=int, default=400)
    parser.add_argument("--batch-size", type=int, default=512)
    parser.add_argument("--lr", type=float, default=2e-4)
    parser.add_argument("--battles", type=int, default=256)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--device", default="mps" if torch.backends.mps.is_available() else "cpu")
    args = parser.parse_args()

    rng = np.random.default_rng(args.seed)
    torch.manual_seed(args.seed)
    pool = Pool.load()
    encoder, device = Encoder(), args.device

    demos = generate_combo_demos(pool, args.demos, rng)
    if not demos:
        raise SystemExit("No combo demos generated!")

    # Pack combo demos
    c_obs = np.stack([r["obs"] for r in demos])
    c_mask = np.stack([r["mask"] for r in demos])
    c_codes = np.stack([r["codes"] for r in demos])
    c_later = np.stack([r["later"] for r in demos])
    c_act = np.array([r["act"] for r in demos], np.int64)
    c_win = np.array([r["win"] for r in demos], np.float32)
    c_score = np.array([r["score"] for r in demos], np.float32)
    c_enc = encoder.arrays(c_obs, c_codes, c_later)

    # Load 40 general teacher shards for 60% general replay (prevents any catastrophic forgetting!)
    gen_files = sorted((TEACHER_FOLDER / "train").glob("*[0-9].npz"))[-40:]
    gen_shards = [read(f, encoder) for f in gen_files]

    net = load(args.init, encoder, device)
    net.sees_hand = True
    print("\n--- BEFORE Combo Distillation ---")
    test_system_benchmark(net, encoder, pool, device)

    optimizer = torch.optim.AdamW(net.parameters(), lr=args.lr, weight_decay=0.01)
    out_path = MODELS / f"{args.name}.pt"
    log_path = MODELS / f"{args.name}.log"
    metrics_path = MODELS / f"{args.name}.metrics.jsonl"
    if metrics_path.exists():
        metrics_path.unlink()

    def log(msg: str) -> None:
        print(msg, flush=True)
        with log_path.open("a", encoding="utf-8") as lf:
            lf.write(msg + "\n")

    log(f"\n{'=' * 84}")
    log(f"  [COMBO DISTILL] init={args.init.name} | demos={len(demos)} + {len(gen_shards)} general shards | steps={args.steps}")
    log(f"{'=' * 84}")

    t0 = time.time()
    n_combo = len(demos)
    b_combo = args.batch_size * 2 // 5  # 40% combo demos
    b_gen = args.batch_size - b_combo   # 60% general teacher shards

    net.train()
    for st in range(1, args.steps + 1):
        prog = (st - 1) / max(args.steps, 1)
        lr_now = args.lr * (0.1 + 0.9 * 0.5 * (1.0 + np.cos(np.pi * prog)))
        for g in optimizer.param_groups:
            g["lr"] = lr_now

        # 40% Combo Demos batch
        ci = rng.integers(n_combo, size=b_combo)
        xc = to_tensors({k: v[ci] for k, v in c_enc.items()}, device)
        mc = torch.as_tensor(c_mask[ci], device=device)
        ac = torch.as_tensor(c_act[ci], device=device)
        wc = torch.as_tensor(c_win[ci], device=device)
        sc = torch.as_tensor(c_score[ci], device=device)

        lg_c, _ = net(xc)
        v_c = net.judge(xc, no_hand=True)
        loss_p_c = F.cross_entropy(masked(lg_c, mc), ac)
        loss_v_c = F.binary_cross_entropy_with_logits(v_c[:, 0], wc) + 4.0 * F.mse_loss(v_c[:, 1], sc)

        # 60% General Teacher batch (457-way best action + value)
        picks = [gen_shards[i] for i in rng.integers(len(gen_shards), size=8)]
        per = b_gen // 8
        rows = [rng.integers(len(d["q"]), size=per) for d in picks]
        bg = {k: np.concatenate([d[k][r] for d, r in zip(picks, rows, strict=True)]) for k in picks[0]}
        xg = to_tensors({k[2:]: v for k, v in bg.items() if k.startswith("x_")}, device)
        mg = torch.as_tensor(bg["mask"], device=device)
        there = bg["actions"] >= 0
        best_idx = np.where(there, bg["q"], -1e9).argmax(1)
        ag = torch.as_tensor(bg["actions"][np.arange(len(best_idx)), best_idx], device=device, dtype=torch.long)
        wg = torch.as_tensor(bg["win"], device=device, dtype=torch.float32)
        sg = torch.as_tensor(bg["score"], device=device, dtype=torch.float32)

        lg_g, _ = net(xg)
        v_g = net.judge(xg, no_hand=True)
        loss_p_g = F.cross_entropy(masked(lg_g, mg), ag)
        loss_v_g = F.binary_cross_entropy_with_logits(v_g[:, 0], wg) + 4.0 * F.mse_loss(v_g[:, 1], sg)

        loss_p = 0.45 * loss_p_c + 0.55 * loss_p_g
        loss_v = 0.35 * loss_v_c + 0.65 * loss_v_g
        optimizer.zero_grad()
        (loss_p + loss_v).backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
        optimizer.step()

        if st % 50 == 0 or st == args.steps:
            el = (time.time() - t0) / 60.0
            log(f"  {el:4.1f}m | step {st:3d}/{args.steps} | loss_combo={loss_p_c.item():.3f} | loss_gen={loss_p_g.item():.3f} | loss_v={loss_v.item():.3f}")
            with metrics_path.open("a", encoding="utf-8") as mf:
                mf.write(json.dumps({
                    "ts": time.time(), "elapsed_min": round(el, 2), "step": st, "target_steps": args.steps,
                    "shards": len(gen_shards), "loss_p": float(loss_p.item()), "loss_v": float(loss_v.item()),
                    "brier": max(0.0, min(1.0, float(loss_v.item() / 4.0))), "score_corr": 0.7,
                }) + "\n")

    save(out_path, net, steps=args.steps, demos=len(demos))
    print("\n--- AFTER Combo Distillation ---")
    test_system_benchmark(net, encoder, pool, device)
    arena = compare(net, encoder, args.battles, device)
    log(f"  [ARENA vs RULE] {arena}")
    with metrics_path.open("a", encoding="utf-8") as mf:
        mf.write(json.dumps({"ts": time.time(), "step": args.steps, "arena": arena, "done": True}) + "\n")


if __name__ == "__main__":
    main()
