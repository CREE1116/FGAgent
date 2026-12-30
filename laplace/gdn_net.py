"""ChaldeasNet v2: Spatial Entity Transformer + Temporal Gated DeltaNet (GDN) Memory.

Maintains a lightweight O(1) associative key-value matrix state S_t of shape (B, H, D, D)
(default 4 x 32 x 32 = 4,096 floats = 16 KB per battle, 100% ONNX-safe primitive ops).

At every battle step t:
  1. Spatial Transformer reads the 51 entity tokens of the current turn snapshot.
  2. GatedDeltaMemory extracts 4 semantic summary slots (Global, Allies, Enemies, Hand)
     and updates S_t via the L2-normalized Gated Delta Rule:
         S <- alpha * S + beta * (v - S @ k) @ k^T
     then reads o = S @ q and injects it back into Global / Allies / Enemies / Hand tokens.
  3. Zero-initialized output projection ensures seamless warm-start from any v1 checkpoint
     (identical logits & value at step 0, then smoothly learns card counting, buff/debuff
     turn tracking under OCR dropout, and enemy AI cooldown patterns).
"""
from __future__ import annotations

from pathlib import Path
from typing import Any

import torch
from torch import Tensor, nn
from torch.nn import functional as F

from .chaldeas_net import (
    CARD,
    GLOBAL,
    SKILL,
    UNIT,
    WIDTH,
    Encoder,
    Net,
    RMSNorm,
)

GDN_HEADS = 4
GDN_DIM = WIDTH // GDN_HEADS  # 32 -> state is (B, 4, 32, 32) = 4096 floats (16 KB)


class GatedDeltaMemory(nn.Module):
    """ONNX-safe Gated DeltaNet recurrent associative memory over 4 semantic slots:
    [0: Global, 1: Allies, 2: Enemies, 3: Hand].
    """

    def __init__(self, width: int = WIDTH, heads: int = GDN_HEADS) -> None:
        super().__init__()
        assert width % heads == 0
        self.width = width
        self.heads = heads
        self.head_dim = width // heads

        self.norm = RMSNorm(width)
        self.slot_emb = nn.Parameter(torch.randn(4, width) * 0.02)
        self.qkv = nn.Linear(width, 3 * width, bias=False)
        self.gates = nn.Linear(width, 2 * heads)
        # Initialize alpha bias=+2.0 (~0.88 retention) and beta bias=-1.0 (~0.27 write rate)
        with torch.no_grad():
            self.gates.weight.mul_(0.1)
            self.gates.bias[:heads].fill_(2.0)
            self.gates.bias[heads:].fill_(-1.0)

        self.out_norm = RMSNorm(width)
        self.out_proj = nn.Linear(width, width, bias=False)
        # Zero-init so warm-starting from a v1 checkpoint preserves exact v1 behavior at step 0
        nn.init.zeros_(self.out_proj.weight)

    def init_state(self, batch_size: int, device: str | torch.device, dtype: torch.dtype = torch.float32) -> Tensor:
        return torch.zeros(batch_size, self.heads, self.head_dim, self.head_dim, device=device, dtype=dtype)

    def forward(self, z: Tensor, state: Tensor, *, use_hand: bool = True) -> tuple[Tensor, Tensor]:
        """Update associative state S and return (delta_slots (B, 4, W), new_state (B, H, D, D))."""
        b = z.shape[0]
        h, d = self.heads, self.head_dim

        # 4 semantic summary vectors from the current spatial representation
        s_global = z[:, GLOBAL]
        s_allies = z[:, UNIT:UNIT + 3].mean(dim=1)
        s_enemies = z[:, UNIT + 3:UNIT + 9].mean(dim=1)
        s_hand = z[:, CARD:SKILL].mean(dim=1) if use_hand else torch.zeros_like(s_global)
        slots = torch.stack([s_global, s_allies, s_enemies, s_hand], dim=1)  # (B, 4, W)
        x = self.norm(slots) + self.slot_emb

        qkv = self.qkv(x).view(b, 4, 3, h, d)
        q = F.normalize(qkv[:, :, 0], p=2, dim=-1, eps=1e-6)  # (B, 4, H, D)
        k = F.normalize(qkv[:, :, 1], p=2, dim=-1, eps=1e-6)  # (B, 4, H, D)
        v = F.silu(qkv[:, :, 2])                              # (B, 4, H, D)

        g = self.gates(x)  # (B, 4, 2*H)
        alpha = torch.sigmoid(g[..., :h]).unsqueeze(-1).unsqueeze(-1)  # (B, 4, H, 1, 1)
        beta = torch.sigmoid(g[..., h:]).unsqueeze(-1)                 # (B, 4, H, 1)

        # Keep recurrent state in float32 for numerical stability under bf16 autocast
        S = state.float()
        q_f, k_f, v_f = q.float(), k.float(), v.float()
        a_f, b_f = alpha.float(), beta.float()

        n_slots = 4 if use_hand else 3
        outs = []
        for idx in range(n_slots):
            ki = k_f[:, idx]          # (B, H, D)
            vi = v_f[:, idx]          # (B, H, D)
            qi = q_f[:, idx]          # (B, H, D)
            # 1. Decay old state
            S = a_f[:, idx] * S
            # 2. Retrieve old value at key ki: (B, H, D, D) @ (B, H, D, 1) -> (B, H, D)
            old_v = torch.matmul(S, ki.unsqueeze(-1)).squeeze(-1)
            # 3. Delta-rule overwrite: S <- S + beta * (vi - old_v) @ ki^T
            delta_v = b_f[:, idx] * (vi - old_v)
            S = S + delta_v.unsqueeze(-1) * ki.unsqueeze(-2)
            # 4. Read updated memory at query qi
            oi = torch.matmul(S, qi.unsqueeze(-1)).squeeze(-1)  # (B, H, D)
            outs.append(oi.reshape(b, self.width))
        if not use_hand:
            outs.append(torch.zeros(b, self.width, device=z.device, dtype=torch.float32))

        out = torch.stack(outs, dim=1).to(z.dtype)  # (B, 4, W)
        out = self.out_proj(self.out_norm(out))
        return out, S


class NetV2(Net):
    """ChaldeasNet v2: inherits full v1 Spatial Transformer and adds Temporal GatedDeltaMemory."""

    def __init__(self, encoder: Encoder, special: bool = True, sees_hand: bool = True) -> None:
        super().__init__(encoder, special=special, sees_hand=sees_hand)
        self.gdn = GatedDeltaMemory(WIDTH, GDN_HEADS)

    def init_state(self, batch_size: int, device: str | torch.device) -> Tensor:
        return self.gdn.init_state(batch_size, device, dtype=torch.float32)

    def spatial_body(self, x: dict[str, Tensor], *, sees_hand: bool | None = None) -> Tensor:
        """Parallel spatial transformer over any flat batch of steps (independent of temporal state S)."""
        return super().body(x, sees_hand=sees_hand)

    @staticmethod
    def inject_memory(z: Tensor, mem: Tensor, *, use_hand: bool = True) -> Tensor:
        """Inject GDN 4-slot readout (B, 4, W) back into spatial tokens (out-of-place for autograd)."""
        inject = torch.zeros_like(z)
        inject[:, GLOBAL] = mem[:, 0]
        inject[:, UNIT:UNIT + 3] = mem[:, 1:2]
        inject[:, UNIT + 3:UNIT + 9] = mem[:, 2:3]
        if use_hand:
            inject[:, CARD:SKILL] = mem[:, 3:4]
        return z + inject

    def body_step(
        self, x: dict[str, Tensor], state: Tensor | None = None, *, sees_hand: bool | None = None
    ) -> tuple[Tensor, Tensor]:
        z = self.spatial_body(x, sees_hand=sees_hand)
        use_hand = self.sees_hand if sees_hand is None else sees_hand
        if state is None:
            state = self.init_state(len(z), z.device)
        mem, new_state = self.gdn(z, state, use_hand=use_hand)
        return self.inject_memory(z, mem, use_hand=use_hand), new_state

    def forward_step(
        self, x: dict[str, Tensor], state: Tensor | None = None
    ) -> tuple[Tensor, Tensor, Tensor]:
        """Single recurrent step: (x, S_{t-1}) -> (action_logits, value, S_t)."""
        z, new_state = self.body_step(x, state)
        return self.actions(z, x), self.value(z[:, GLOBAL]), new_state

    def judge_step(
        self, x: dict[str, Tensor], state: Tensor | None = None, *, no_hand: bool = True
    ) -> tuple[Tensor, Tensor]:
        """Hand-blind Sheba value with temporal state."""
        z, new_state = self.body_step(x, state, sees_hand=False if no_hand else None)
        return self.value(z[:, GLOBAL]), new_state

    def forward(self, x: dict[str, Tensor]) -> tuple[Tensor, Tensor]:
        """Stateless compatibility wrapper (starts from S_0 = 0)."""
        logits, val, _ = self.forward_step(x, None)
        return logits, val


def save_v2(path: Path, net: NetV2, **about: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    torch.save({
        "v2_gdn": True,
        "special": net.special,
        "sees_hand": net.sees_hand,
        "state": net.state_dict(),
        "about": about,
    }, tmp)
    tmp.replace(path)


def load_v2(path: Path, encoder: Encoder, device: str | torch.device = "cpu") -> NetV2:
    """Loads either a v2_gdn checkpoint OR seamlessly warm-starts NetV2 from any v1 checkpoint."""
    d = torch.load(path, map_location="cpu", weights_only=True)
    net = NetV2(encoder, special=d.get("special", True), sees_hand=d.get("sees_hand", True))
    missing, unexpected = net.load_state_dict(d["state"], strict=False)
    # Allow missing only for gdn.* when warm-starting from a v1 checkpoint
    bad_missing = [k for k in missing if not k.startswith("gdn.")]
    if bad_missing or unexpected:
        raise RuntimeError(f"Checkpoint mismatch loading {path}: missing={bad_missing}, unexpected={unexpected}")
    return net.to(device).eval()
