"""The nets for the Chaldeas engine: Laplace gives a score to each of the 457 actions, Sheba says how a battle will end.

Both have the same body, and there are two kinds of it to compare (docs/SHEBA_UNIFIED_DESIGN.md, 2):

    basic      reads the table of a skill's effects as one row of numbers, and has to find out what belongs together
    special    reads effect by effect, and is told what belongs together: servant, colour, side, classes, and chains of cards

    view = Encoder(folder)                     # keeps the table of all skills
    x = view(obs, codes, later, device)        # tensors
    actions, value = net(x)                    # logits (n, 457); (n, 2): logit of a win, score

What a servant does is read from the skills, so that one who was never seen can be judged too. On top of that every own servant has a row to
learn what no table says. It begins at 0 and is left out at random, so whoever is unknown is simply 0.

What cannot be read from the screen of the game is left out here: who the enemies are, and how strong their buffs are.
"""
from __future__ import annotations

from pathlib import Path
from typing import Any

import numpy as np
import torch
from torch import Tensor, nn
from torch.nn import functional as F

import chaldeas as ce

from . import accounts, gimmicks
from .battles import hand_codes
from .rule import TRIPLES
from .stages import FOLDER, PLACES, WAVES

WIDTH, HEADS, LAYERS = 128, 8, 4
EFFECTS, FIELDS = 12, 11
UNITS, HAND = 12, 5
# The places of the tokens
GLOBAL, UNIT, CARD, SKILL, MASTER, LATER = 0, 1, 13, 18, 30, 33
TOKENS = LATER + WAVES * PLACES
SERVANTS, FORGET = 1024, 0.2  # collection numbers, and how often one is left out while learning
ENEMY_BUFF_DROP, BUFF_TOKEN_DROP, BUFF_META_DROP, CRIT_DROP = 0.20, 0.10, 0.15, 0.15
CODES = {"class": 512, "attribute": 16}
LEFT_OUT = {"svt", "uid", "skill", "np_id", "buffs", "limit", "cards", *CODES}
UNIT_FIELDS = [(name, n) for name, n in ce._UNIT_FIELDS if name not in LEFT_OUT]
UNIT_NUMBERS = sum(n for _, n in UNIT_FIELDS)
GLOBAL_FIELDS = [(name, n) for name, n in ce._GLOBAL_FIELDS if name not in ("master_skill", "finished", "won")]
GLOBAL_NUMBERS = sum(n for _, n in GLOBAL_FIELDS)


def _build_servant_init(servants: dict[int, dict[str, Any]]) -> Tensor:
    """Build a structured (SERVANTS, WIDTH) initial embedding from each servant's intrinsic physical profile:
    deck B/A/Q counts, hits per card type, rarity, max ATK/HP, star absorb/gen, NP color & AoE, and class.
    Row 0 (padding_idx / unknown) stays strictly 0.
    """
    feats = np.zeros((SERVANTS, 24), np.float32)
    seen = np.zeros(SERVANTS, bool)
    for s in servants.values():
        cno = int(s.get("collectionNo", 0)) % SERVANTS
        if cno == 0:
            continue
        cards = [str(c) for c in (s.get("cards") or ())]
        n_a = cards.count("1") / 5.0
        n_b = cards.count("2") / 5.0
        n_q = cards.count("3") / 5.0
        cd = s.get("cardDetails") or {}
        hits = [len((cd.get(k) or {}).get("hitsDistribution") or ()) / 6.0 for k in ("arts", "buster", "quick", "extra")]
        nps = s.get("noblePhantasms") or []
        np_card = str(nps[-1].get("card", "0")) if nps else "0"
        cid = int(s.get("classId", 0))
        vec = [
            n_a, n_b, n_q,
            *hits,
            float(s.get("rarity", 3)) / 5.0,
            float(s.get("atkMax", 8000)) / 15000.0,
            float(s.get("hpMax", 10000)) / 16000.0,
            float(s.get("starAbsorb", 100)) / 200.0,
            float(s.get("starGen", 100)) / 150.0,
            float(np_card == "1"), float(np_card == "2"), float(np_card == "3"),
            float(cid == 1), float(cid == 2), float(cid == 3), float(cid == 4),
            float(cid == 5), float(cid == 6), float(cid == 7), float(cid >= 8),
            1.0 if s.get("attribute") == "human" else (-1.0 if s.get("attribute") == "earth" else 0.0),
        ]
        feats[cno] = vec[:24]
        seen[cno] = True
    # Standardize across known servants so all physical dimensions contribute equally
    if seen.any():
        mu = feats[seen].mean(0, keepdims=True)
        sd = feats[seen].std(0, keepdims=True) + 1e-5
        feats[seen] = (feats[seen] - mu) / sd
    rng = np.random.default_rng(2026)
    proj, _ = np.linalg.qr(rng.standard_normal((WIDTH, 24)).astype(np.float32))  # (WIDTH, 24) orthonormal columns
    out = (feats @ proj.T) * (0.15 / np.sqrt(24))
    out[seen] += rng.normal(0.0, 0.015, size=out[seen].shape).astype(np.float32)
    out[0] = 0.0
    return torch.as_tensor(out, dtype=torch.float32)


def apply_obs_dropout(obs: np.ndarray, rng: np.random.Generator) -> np.ndarray:
    """Apply harness-robustness feature dropout directly to observation copies so rollout (old_logp)
    and GRPO updates (new_logp) see the exact same masked state with zero importance-ratio noise."""
    out = obs.copy()
    v = ce.view(out)
    n = len(out)
    # 1. Enemy buffs/debuffs completely missed (20% per state)
    drop_enemy = rng.random(n) < ENEMY_BUFF_DROP
    if drop_enemy.any():
        v["enemies"]["buffs"][drop_enemy] = 0
    # 2. Random individual buff/debuff icons missed (10% per buff slot)
    for side in ("allies", "enemies", "bench"):
        b = v[side]["buffs"]
        drop_tok = rng.random(b.shape) < BUFF_TOKEN_DROP
        b[drop_tok] = 0
        # 3. Remaining turns/count unreadable even when icon is seen (15% per state)
        drop_meta = rng.random(n) < BUFF_META_DROP
        if drop_meta.any():
            b["turns"][drop_meta] = 0
            b["count"][drop_meta] = 0
    # 4. Card crit% OCR missed (15% per state)
    drop_crit = rng.random(n) < CRIT_DROP
    if drop_crit.any():
        v["hand"]["crit"][drop_crit] = 0
    return out


def small(x: np.ndarray) -> np.ndarray:
    """Numbers from 1 to millions, with their sign, into about -2 to 2"""
    x = np.asarray(x, np.float32)
    return np.sign(x) * np.log1p(np.abs(x)) / 8


class Encoder:
    def __init__(self, folder: Path = FOLDER) -> None:
        with np.load(folder / "book.npz") as f:
            tables = {kind: (f[f"{kind}_ids"], f[f"{kind}_effects"]) for kind in ("skill", "np")}
        # One table: first the skills by row and level, then the noble phantasms without overcharge
        self.ids = {kind: ids for kind, (ids, _) in tables.items()}
        self.levels = {kind: e.shape[1] for kind, (_, e) in tables.items()}
        flat = [e[:, :, 0].reshape(-1, EFFECTS, FIELDS) for _, e in tables.values()]
        self.first = {"skill": 0, "np": len(flat[0])}
        rows = np.concatenate(flat)
        self.kinds = torch.as_tensor(np.stack([rows[..., 0] % 512, rows[..., 1] % 256, rows[..., 2] % 4, rows[..., 3] % 1024,
                                               *(rows[..., i] % 4096 for i in (8, 9, 10))], -1).astype(np.int32))
        self.numbers = torch.as_tensor(small(rows[..., 4:8]))
        more = gimmicks.load(folder)
        self.marks = torch.as_tensor(np.concatenate([np.repeat(more[f"{k}_marks"][:, None], self.levels[k], 1).reshape(-1, EFFECTS, gimmicks.MARKS)
                                                     for k in tables]) % 4096)
        self.inside = torch.as_tensor(np.concatenate([more[f"{k}_inside"].reshape(-1, gimmicks.INSIDE) for k in tables]))
        self.buff_ids, self.buff_marks = more["buff_ids"], more["buff_marks"] % 4096
        numbers = {id: s["collectionNo"] for id, s in accounts.servants().items()}
        self.servant_ids = np.array(sorted(numbers))
        self.servant_numbers = np.array([numbers[i] for i in self.servant_ids.tolist()], np.int32) % SERVANTS
        self.servant_init = _build_servant_init(accounts.servants())
        self.unknown = 0

    def rows(self, kind: str, ids: np.ndarray, levels: np.ndarray | int) -> np.ndarray:
        """Where the effects are. An id that no quest or servant has counts as nothing, and `unknown` counts it."""
        known = self.ids[kind]
        r = np.searchsorted(known, ids).clip(max=len(known) - 1)
        wrong = known[r] != ids
        self.unknown += int(wrong.sum())
        r[wrong] = 0
        return self.first[kind] + r * self.levels[kind] + np.clip(np.asarray(levels) - 1, 0, self.levels[kind] - 1)

    def _units(self, u: np.ndarray) -> dict[str, np.ndarray]:
        return {"numbers": np.concatenate([small(u[name]).reshape(*u.shape, -1) for name, _ in UNIT_FIELDS], -1),
                "class": u["class"] % CODES["class"], "attribute": u["attribute"] % CODES["attribute"], "exists": u["exists"] > 0,
                "effects": np.concatenate([self.rows("skill", u["skill"], u["skill_level"]), self.rows("np", u["np_id"], u["np_level"])[..., None]], -1)}

    def arrays(self, obs: np.ndarray, codes: np.ndarray, later: np.ndarray) -> dict[str, np.ndarray]:
        v = ce.view(np.ascontiguousarray(obs))
        n = len(obs)
        sides = [self._units(v[side]) for side in ("allies", "enemies", "bench")]
        ahead = np.zeros((n, WAVES * PLACES, later.shape[-1] + ce.BUFFS * ce.BUFF), np.int32)
        ahead[..., :later.shape[-1]] = later.reshape(n, WAVES * PLACES, -1)
        ahead = self._units(ahead.view(ce._dtype()["enemies"].base)[..., 0])
        units = {k: np.concatenate([*(s[k] for s in sides), ahead[k]], 1) for k in ahead}
        buffs = np.concatenate([v[side]["buffs"] for side in ("allies", "enemies", "bench")], 1)
        amount = np.stack([small(buffs[k]) for k in ("value", "turns", "count")], -1)
        amount[:, 3:9, :, 0] = 0  # the game shows only what it is
        place = np.searchsorted(self.buff_ids, buffs["id"]).clip(max=len(self.buff_ids) - 1)
        marks = self.buff_marks[place] * (self.buff_ids[place] == buffs["id"])[..., None]
        who = np.concatenate([v["allies"]["svt"], v["bench"]["svt"]], 1)
        place = np.searchsorted(self.servant_ids, who).clip(max=len(self.servant_ids) - 1)
        who = self.servant_numbers[place] * (self.servant_ids[place] == who)
        hand, code = v["hand"], hand_codes(obs, codes)
        return {
            "global": np.concatenate([small(v[name]).reshape(n, -1) for name, _ in GLOBAL_FIELDS], 1),
            **{f"unit_{k}": x for k, x in units.items()},
            "buffs": (buffs["type"] % 1024) * (buffs["type"] > 0), "buff_amount": amount, "buff_marks": marks, "who": who,
            "master": self.rows("skill", v["master_skill"], v["master_level"]),
            "owner": hand["servant"].clip(0, 2), "color": hand["type"].clip(0, 15), "np_color": v["allies"]["np_card"].clip(0, 15),
            "card": np.stack([hand["crit"] / 100, hand["playable"]], -1).astype(np.float32), "codes": self.rows("skill", code, 1),
        }

    def __call__(self, obs: np.ndarray, codes: np.ndarray, later: np.ndarray, device: str | torch.device) -> dict[str, Tensor]:
        return to_tensors(self.arrays(obs, codes, later), device)


def to_tensors(arrays: dict[str, np.ndarray], device: str | torch.device) -> dict[str, Tensor]:
    return {k: torch.as_tensor(np.ascontiguousarray(x)).to(device, torch.float32 if x.dtype.kind == "f" else torch.bool if x.dtype.kind == "b" else torch.int32)
            for k, x in arrays.items()}


class EffectReader(nn.Module):
    """Effect by effect, and then all together"""

    def __init__(self) -> None:
        super().__init__()
        self.kinds = nn.ModuleList(nn.Embedding(n, 32) for n in (512, 256, 4, 1024))
        self.trait = nn.Embedding(4096, 32)
        self.mark = nn.Embedding(4096, 32, padding_idx=0)
        self.number = nn.Linear(4, 32)
        self.out = nn.Sequential(nn.GELU(), nn.Linear(32, WIDTH))

    def forward(self, kinds: Tensor, numbers: Tensor, marks: Tensor) -> Tensor:
        x = sum(e(kinds[..., i]) for i, e in enumerate(self.kinds)) + self.trait(kinds[..., 4:]).sum(-2) + self.number(numbers) + self.mark(marks).sum(-2)
        return (self.out(x) * (kinds[..., :1] > 0)).sum(-2)


class RowReader(nn.Module):
    """The same numbers in one row"""

    def __init__(self) -> None:
        super().__init__()
        self.out = nn.Linear(EFFECTS * (FIELDS + gimmicks.MARKS), WIDTH)

    def forward(self, kinds: Tensor, numbers: Tensor, marks: Tensor) -> Tensor:
        return self.out(torch.cat([torch.log1p(kinds.float()) / 8, numbers, torch.log1p(marks.float()) / 8], -1).flatten(-2))


class RMSNorm(nn.Module):
    """ONNX-safe RMSNorm using primitive ops (Pow/Mean/Rsqrt/Mul)."""

    def __init__(self, dim: int, eps: float = 1e-6) -> None:
        super().__init__()
        self.eps = eps
        self.weight = nn.Parameter(torch.ones(dim))

    def forward(self, x: Tensor) -> Tensor:
        return x * torch.rsqrt(x.pow(2).mean(-1, keepdim=True) + self.eps) * self.weight


class SwiGLU(nn.Module):
    """ONNX-safe SwiGLU feed-forward block."""

    def __init__(self, dim: int, hidden: int) -> None:
        super().__init__()
        self.w12 = nn.Linear(dim, 2 * hidden)
        self.w3 = nn.Linear(hidden, dim)

    def forward(self, x: Tensor) -> Tensor:
        gate, val = self.w12(x).chunk(2, dim=-1)
        return self.w3(F.silu(gate) * val)


class Layer(nn.Module):
    def __init__(self) -> None:
        super().__init__()
        self.norm, self.qkv, self.out = RMSNorm(WIDTH), nn.Linear(WIDTH, 3 * WIDTH), nn.Linear(WIDTH, WIDTH)
        self.ffn_norm = RMSNorm(WIDTH)
        self.wide = SwiGLU(WIDTH, 2 * WIDTH)

    def forward(self, z: Tensor, bias: Tensor) -> Tensor:
        n, t, _ = z.shape
        q, k, v = self.qkv(self.norm(z)).view(n, t, 3, HEADS, -1).permute(2, 0, 3, 1, 4)
        z = z + self.out(F.scaled_dot_product_attention(q, k, v, bias).transpose(1, 2).reshape(n, t, WIDTH))
        return z + self.wide(self.ffn_norm(z))


def _same(x: Tensor) -> Tensor:
    """Which pairs of tokens have the same of it. Below 0 is none."""
    return (x[:, :, None] == x[:, None]) & (x[:, :, None] >= 0)


class Net(nn.Module):
    def __init__(self, encoder: Encoder, special: bool, sees_hand: bool = True) -> None:
        """sees_hand: False for Sheba, who judges a state and not the luck of the cards"""
        super().__init__()
        self.special, self.sees_hand = special, sees_hand
        self.register_buffer("effect_kinds", encoder.kinds, persistent=False)
        self.register_buffer("effect_numbers", encoder.numbers, persistent=False)
        self.register_buffer("effect_marks", encoder.marks, persistent=False)
        self.register_buffer("effect_inside", encoder.inside, persistent=False)
        self.register_buffer("triples", torch.as_tensor(TRIPLES), persistent=False)
        self.effects = EffectReader() if special else RowReader()
        self.unit, self.everything, self.card = nn.Linear(UNIT_NUMBERS, WIDTH), nn.Linear(GLOBAL_NUMBERS, WIDTH), nn.Linear(2, WIDTH)
        self.of_class, self.of_attribute, self.color = nn.Embedding(512, WIDTH), nn.Embedding(16, WIDTH), nn.Embedding(16, WIDTH)
        self.buff, self.buff_amount = nn.Embedding(1024, WIDTH), nn.Linear(3, WIDTH)
        self.buff_mark = nn.Embedding(4096, WIDTH, padding_idx=0)
        self.who = nn.Embedding(SERVANTS, WIDTH, padding_idx=0)
        with torch.no_grad():
            self.who.weight.copy_(encoder.servant_init)
        self.set_off = nn.Linear(WIDTH, WIDTH, bias=False)
        self.place = nn.Parameter(torch.randn(TOKENS, WIDTH) * 0.02)
        self.fired = nn.Linear(WIDTH, WIDTH)
        self.layers = nn.ModuleList(Layer() for _ in range(LAYERS))
        self.last = RMSNorm(WIDTH)
        if special:
            self.relation = nn.Embedding(8, HEADS)
            self.class_a, self.class_b = nn.Embedding(512, HEADS), nn.Embedding(512, HEADS)
            # brave, same-color, mighty (B+A+Q), 1st==2nd, 1st Arts, 1st Buster, 1st Quick
            self.chain = nn.Linear(7, WIDTH)
            for e in (self.relation, self.class_a, self.class_b):
                nn.init.normal_(e.weight, std=0.1)
        self.order = nn.Parameter(torch.randn(3, WIDTH) * 0.02)
        self.cards = nn.Sequential(nn.Linear(WIDTH, WIDTH), nn.SiLU(), nn.Linear(WIDTH, 1))
        self.choice = nn.Parameter(torch.randn(6, WIDTH) * 0.02)  # three of a skill, two kinds of spells, the end of a turn
        self.act = nn.Sequential(nn.Linear(3 * WIDTH, WIDTH), nn.SiLU(), nn.Linear(WIDTH, 1))
        self.value = nn.Sequential(SwiGLU(WIDTH, 2 * WIDTH), RMSNorm(WIDTH), nn.Linear(WIDTH, 2))

    def _read(self, rows: Tensor) -> Tensor:
        """With what a buff of it sets off later"""
        inside = self.effect_inside[rows]
        all_ = torch.cat([rows[..., None], (inside - 1).clamp(min=0)], -1)
        read = self.effects(self.effect_kinds[all_], self.effect_numbers[all_], self.effect_marks[all_])
        return read[..., 0, :] + self.set_off((read[..., 1:, :] * (inside > 0)[..., None]).sum(-2))

    def body(self, x: dict[str, Tensor], sees_hand: bool | None = None) -> Tensor:
        n, device = len(x["global"]), x["global"].device
        use_hand = self.sees_hand if sees_hand is None else sees_hand
        # All effects in one go
        parts = [x["unit_effects"], x["master"], x["codes"]]
        read = self._read(torch.cat([p.flatten(1) for p in parts], 1))
        skills, master, codes = read.split([p[0].numel() for p in parts], 1)
        skills = skills.view(n, UNITS + WAVES * PLACES, 4, WIDTH)
        units = self.unit(x["unit_numbers"]) + self.of_class(x["unit_class"]) + self.of_attribute(x["unit_attribute"]) + skills.sum(2)
        buffs = ((self.buff(x["buffs"]) + self.buff_amount(x["buff_amount"]) + self.buff_mark(x["buff_marks"]).sum(-2)) * (x["buffs"] > 0)[..., None]).sum(2)
        who = x["who"] * (torch.rand(x["who"].shape, device=device) >= FORGET) if self.training else x["who"]
        who = self.who(who)
        now, later = units[:, :UNITS] + buffs, units[:, UNITS:]
        now = now + torch.cat([who[:, :3], torch.zeros(n, 6, WIDTH, device=device), who[:, 3:]], 1)
        codes = codes.view(n, HAND, 2, WIDTH)
        owner = x["owner"].long()
        cards = self.card(x["card"]) + self.color(x["color"]) + codes[:, :, 0] + self.fired(codes[:, :, 1])
        cards = cards + now.gather(1, owner[..., None].expand(-1, -1, WIDTH))
        z = torch.cat([self.everything(x["global"])[:, None], now, cards, skills[:, :3].flatten(1, 2), master, later], 1) + self.place
        there = torch.ones(n, TOKENS, dtype=torch.bool, device=device)
        there[:, UNIT:CARD], there[:, LATER:] = x["unit_exists"][:, :UNITS], x["unit_exists"][:, UNITS:]
        if not use_hand:
            there[:, CARD:SKILL] = False
        bias = torch.zeros(n, 1, 1, TOKENS, device=device).masked_fill(~there[:, None, None], -1e4)
        if self.special:
            bias = bias + self._relations(x, owner)
        else:
            bias = bias.expand(-1, -1, TOKENS, -1)
        for layer in self.layers:
            z = layer(z, bias)
        return self.last(z)

    def _relations(self, x: dict[str, Tensor], owner: Tensor) -> Tensor:
        n, device = len(owner), owner.device
        front = torch.arange(3, device=device)
        servant = torch.full((n, TOKENS), -1, dtype=torch.long, device=device)
        servant[:, UNIT:UNIT + 3], servant[:, CARD:SKILL], servant[:, SKILL:MASTER] = front, owner, front.repeat_interleave(4)
        color = torch.full((n, TOKENS), -1, dtype=torch.long, device=device)
        color[:, CARD:SKILL] = x["color"].long()
        color[:, [SKILL + 3, SKILL + 7, SKILL + 11]] = x["np_color"].long()
        enemy = torch.zeros(TOKENS, dtype=torch.bool, device=device)
        enemy[UNIT + 3:UNIT + 9] = True
        enemy[LATER:] = True
        kind = _same(servant).long() + 2 * _same(color).long() + 4 * (enemy[:, None] != enemy[None]).long()
        classes = torch.zeros((n, TOKENS), dtype=torch.long, device=device)
        units = x["unit_class"].long()
        classes[:, UNIT:CARD], classes[:, LATER:] = units[:, :UNITS], units[:, UNITS:]
        classes[:, CARD:MASTER] = units.gather(1, servant[:, CARD:MASTER])
        pair = self.class_a(classes)[:, :, None] * self.class_b(classes)[:, None]
        return (self.relation(kind) + pair).permute(0, 3, 1, 2)

    def forward(self, x: dict[str, Tensor]) -> tuple[Tensor, Tensor]:
        z = self.body(x)
        return self.actions(z, x), self.value(z[:, GLOBAL])

    def judge(self, x: dict[str, Tensor], *, no_hand: bool = False) -> Tensor:
        return self.value(self.body(x, sees_hand=False if no_hand else None)[:, GLOBAL])

    def actions(self, z: Tensor, x: dict[str, Tensor]) -> Tensor:
        n = len(z)
        allies, enemies, all_ = z[:, UNIT:UNIT + 3], z[:, UNIT + 3:UNIT + 9], z[:, GLOBAL]
        slots = torch.cat([z[:, CARD:SKILL], z[:, [SKILL + 3, SKILL + 7, SKILL + 11]]], 1)
        three = (slots[:, self.triples] * (1 + self.order)).sum(2)
        if self.special:
            own = torch.cat([x["owner"], torch.arange(3, device=z.device, dtype=x["owner"].dtype).expand(n, 3)], 1)[:, self.triples]
            col = torch.cat([x["color"], x["np_color"]], 1)[:, self.triples]
            chain = lambda c: (c[..., 0] == c[..., 1]) & (c[..., 1] == c[..., 2])  # noqa: E731
            c0, c1, c2 = col[..., 0], col[..., 1], col[..., 2]
            mighty = (c0 != c1) & (c1 != c2) & (c0 != c2) & (c0 > 0) & (c1 > 0) & (c2 > 0)
            three = three + self.chain(torch.stack([
                chain(own), chain(col), mighty, c0 == c1, c0 == 1, c0 == 2, c0 == 3,
            ], -1).float())

        def score(a: Tensor, b: Tensor, c: Tensor, *shape: int) -> Tensor:
            return self.act(torch.cat([t.expand(n, *shape, WIDTH) for t in (a, b, c)], -1)).flatten(1)

        skills = z[:, SKILL:MASTER].view(n, 3, 4, WIDTH)[:, :, :3]
        behind = z[:, UNIT + 9:CARD]  # an Order Change picks one of them, other skills one of up to three things
        every = all_[:, None]
        return torch.cat([
            self.cards(three)[..., 0],
            score(skills[:, :, :, None, None], allies[:, None, None, :, None], self.choice[None, None, None, None, :3], 3, 3, 3, 3),
            score(z[:, MASTER:LATER, None, None], allies[:, None, :, None], behind[:, None, None], 3, 3, 3),
            score(every[:, None], allies[:, None], self.choice[None, 3:5, None], 2, 3),
            score(every, enemies, self.choice[None, 5:], 6),
            score(every, every, self.choice[None, 5:], 1),
        ], 1)


def masked(logits: Tensor, mask: Tensor) -> Tensor:
    return logits.masked_fill(~mask, -1e9)


def save(path: Path, net: Net, **about: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    torch.save({"special": net.special, "sees_hand": net.sees_hand, "state": net.state_dict(), "about": about}, path.with_suffix(".tmp"))
    path.with_suffix(".tmp").replace(path)


def load(path: Path, encoder: Encoder, device: str | torch.device = "cpu") -> Net:
    d = torch.load(path, map_location="cpu", weights_only=True)
    net = Net(encoder, d["special"], d["sees_hand"])
    net.load_state_dict(d["state"])
    return net.to(device).eval()
