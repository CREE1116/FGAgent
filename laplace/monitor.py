"""Live web monitoring board for Laplace & Sheba Chaldeas training.

    python -m laplace.monitor --port 8780
"""
from __future__ import annotations

import argparse
import json
import subprocess
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
TEACHER_DIR = ROOT / "data" / "chaldeas_teacher"
MODELS_DIR = ROOT / "data" / "chaldeas_models"

_GPU_CACHE: dict[str, Any] = {"ts": 0.0, "data": None}


def _gpu_stats() -> dict[str, Any] | None:
    now = time.time()
    if now - _GPU_CACHE["ts"] < 2.0:
        return _GPU_CACHE["data"]
    data = None
    try:
        out = subprocess.check_output(
            [
                "nvidia-smi",
                "--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw",
                "--format=csv,noheader,nounits",
            ],
            stderr=subprocess.DEVNULL,
            timeout=2.0,
            text=True,
        ).strip()
        if out:
            parts = [p.strip() for p in out.splitlines()[0].split(",")]
            if len(parts) >= 6:
                data = {
                    "name": parts[0],
                    "util": int(float(parts[1])),
                    "mem_used_mb": int(float(parts[2])),
                    "mem_total_mb": int(float(parts[3])),
                    "temp_c": int(float(parts[4])),
                    "power_w": round(float(parts[5]), 1) if parts[5] not in ("", "[N/A]", "N/A") else None,
                }
    except Exception:
        data = None
    _GPU_CACHE["ts"] = now
    _GPU_CACHE["data"] = data
    return data


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.exists():
        return []
    out = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            out.append(json.loads(line))
        except json.JSONDecodeError:
            pass
    return out


def _shard_stats(folder: Path) -> dict[str, Any]:
    if not folder.exists():
        return {"shards": 0, "states": 0, "mb": 0.0}
    files = sorted(folder.glob("*[0-9].npz"))
    size = sum(f.stat().st_size for f in files)
    # Each shard is 512 states by default; exact count is fast from file size or 512*n
    return {"shards": len(files), "states": len(files) * 512, "mb": round(size / (1024 * 1024), 2)}


def collect_status() -> dict[str, Any]:
    runs: dict[str, Any] = {}
    if MODELS_DIR.exists():
        names = sorted({p.name.removesuffix(".metrics.jsonl").removesuffix(".log")
                        for p in list(MODELS_DIR.glob("*.metrics.jsonl")) + list(MODELS_DIR.glob("*.log"))})
        for name in names:
            mpath = MODELS_DIR / f"{name}.metrics.jsonl"
            lpath = MODELS_DIR / f"{name}.log"
            pt = MODELS_DIR / f"{name}.pt"
            records = _read_jsonl(mpath)
            points = [r for r in records if "loss_v" in r]
            arena = next((r["arena"] for r in reversed(records) if "arena" in r), None)
            done = any(r.get("done") for r in records)
            mtime = max(
                mpath.stat().st_mtime if mpath.exists() else 0,
                lpath.stat().st_mtime if lpath.exists() else 0,
            )
            active = (time.time() - mtime) < 120 and not done and bool(mtime)
            log_tail = lpath.read_text(encoding="utf-8", errors="replace").splitlines()[-35:] if lpath.exists() else []
            runs[name] = {
                "name": name,
                "role": "JOINT" if "joint" in name else ("SHEBA" if "sheba" in name else "LAPLACE"),
                "active": active,
                "done": done,
                "has_ckpt": pt.exists(),
                "ckpt_mb": round(pt.stat().st_size / (1024 * 1024), 2) if pt.exists() else 0.0,
                "latest": points[-1] if points else None,
                "points": points,
                "arena": arena,
                "log_tail": log_tail,
            }
    return {
        "now": time.time(),
        "gpu": _gpu_stats(),
        "data": {
            "train": _shard_stats(TEACHER_DIR / "train"),
            "test": _shard_stats(TEACHER_DIR / "test"),
        },
        "runs": runs,
    }


HTML = r"""<!doctype html>
<html lang="ko">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Laplace &amp; Sheba Training Monitor</title>
<style>
  :root {
    --bg: #0b0f17; --panel: #131926; --panel2: #1a2233; --border: #253149;
    --text: #e6edf7; --muted: #8b9bb4; --accent: #58a6ff; --green: #3fb950;
    --amber: #d29922; --pink: #f778ba; --purple: #bc8cff;
  }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: var(--bg); color: var(--text); -webkit-text-size-adjust: 100%; }
  header { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 10px; padding: 12px 16px; background: var(--panel); border-bottom: 1px solid var(--border); position: sticky; top: 0; z-index: 10; }
  h1 { margin: 0; font-size: 16px; letter-spacing: -0.2px; }
  .pill { display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 999px; font-size: 12px; font-weight: 600; background: var(--panel2); border: 1px solid var(--border); white-space: nowrap; }
  .dot { width: 8px; height: 8px; border-radius: 50%; background: var(--green); }
  .dot.idle { background: var(--muted); }
  main { max-width: 1360px; margin: 0 auto; padding: 14px 14px 36px; display: grid; gap: 12px; }
  .grid4 { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 10px; }
  .grid2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 12px; }
  .card { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 12px 14px; min-width: 0; }
  .card h2 { margin: 0 0 8px; font-size: 12px; text-transform: uppercase; letter-spacing: 0.5px; color: var(--muted); display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 6px; }
  .big { font-size: 22px; font-weight: 700; font-variant-numeric: tabular-nums; }
  .sub { font-size: 11.5px; color: var(--muted); margin-top: 4px; word-break: break-word; }
  .tabs { display: flex; gap: 8px; overflow-x: auto; padding-bottom: 4px; -webkit-overflow-scrolling: touch; }
  .tab { cursor: pointer; padding: 8px 14px; border-radius: 8px; border: 1px solid var(--border); background: var(--panel2); color: var(--text); font-size: 13px; font-weight: 600; white-space: nowrap; flex-shrink: 0; }
  .tab.active { border-color: var(--accent); background: #1a2d4a; color: #fff; }
  svg { width: 100%; height: 190px; display: block; }
  .arena { margin-top: 4px; padding: 10px 12px; border-radius: 8px; background: #102418; border: 1px solid #245c36; color: #9be9a8; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; overflow-x: auto; white-space: pre-wrap; word-break: break-word; }
  pre { margin: 0; padding: 10px; background: #090d14; border: 1px solid var(--border); border-radius: 8px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; line-height: 1.45; max-height: 280px; overflow: auto; color: #c9d5e6; -webkit-overflow-scrolling: touch; }
  .bar-bg { width: 100%; height: 6px; background: var(--panel2); border-radius: 4px; overflow: hidden; margin-top: 8px; }
  .bar-fg { height: 100%; background: linear-gradient(90deg, var(--accent), var(--purple)); transition: width 0.3s; }
  .legend { display: flex; flex-wrap: wrap; gap: 10px; font-size: 11px; color: var(--muted); }
  .legend span::before { content: ""; display: inline-block; width: 10px; height: 3px; margin-right: 4px; vertical-align: middle; background: currentColor; }
  @media (max-width: 640px) {
    .grid4 { grid-template-columns: repeat(2, 1fr); }
    .grid2 { grid-template-columns: 1fr; }
    .big { font-size: 19px; }
    svg { height: 170px; }
  }
</style>
</head>
<body>
<header>
  <h1>Laplace &amp; Sheba — Chaldeas Training Monitor</h1>
  <div style="display:flex;flex-wrap:wrap;gap:8px;align-items:center;">
    <span class="pill" id="gpu-pill" style="display:none">GPU: -</span>
    <span class="pill" id="data-pill">Data: loading...</span>
    <span class="pill"><span class="dot" id="live-dot"></span><span id="live-txt">Refreshing 2s</span></span>
  </div>
</header>
<main>
  <div class="tabs" id="run-tabs"></div>
  <div class="grid4" id="kpi-row"></div>
  <div id="arena-box"></div>
  <div class="grid2">
    <div class="card">
      <h2>Loss Curve <span class="legend"><span style="color:var(--accent)">Policy Loss</span><span style="color:var(--pink)">Value Loss</span></span></h2>
      <svg id="chart-loss" viewBox="0 0 560 210"></svg>
    </div>
    <div class="card">
      <h2>Value Quality <span class="legend"><span style="color:var(--green)">Score Corr</span><span style="color:var(--amber)">Brier (lower=better)</span></span></h2>
      <svg id="chart-val" viewBox="0 0 560 210"></svg>
    </div>
    <div class="card">
      <h2>Ranking Metrics (M2 / M3) <span class="legend"><span style="color:var(--purple)">M2 Within-Quest %</span><span style="color:var(--accent)">M3 Pair Acc %</span></span></h2>
      <svg id="chart-rank" viewBox="0 0 560 210"></svg>
    </div>
    <div class="card">
      <h2>Policy Gain vs Rule <span class="legend"><span style="color:var(--green)">Gain</span><span style="color:var(--muted)">Possible Gain</span></span></h2>
      <svg id="chart-gain" viewBox="0 0 560 210"></svg>
    </div>
  </div>
  <div class="card">
    <h2>Live Log <span id="log-name" style="color:var(--accent);font-weight:600"></span></h2>
    <pre id="log-box">Waiting for training logs...</pre>
  </div>
</main>
<script>
let selectedRun = null;

function drawChart(svgId, series, opts = {}) {
  const svg = document.getElementById(svgId);
  const W = 560, H = 210, pad = {l: 46, r: 16, t: 14, b: 26};
  const allPts = series.flatMap(s => s.data.filter(d => d.y !== null && d.y !== undefined && !Number.isNaN(d.y)));
  if (!allPts.length) {
    svg.innerHTML = `<text x="${W/2}" y="${H/2}" fill="#64748b" font-size="13" text-anchor="middle">No data points yet</text>`;
    return;
  }
  const xs = allPts.map(d => d.x), ys = allPts.map(d => d.y);
  let xMin = Math.min(...xs), xMax = Math.max(...xs);
  if (xMin === xMax) xMax = xMin + 1;
  let yMin = opts.yMin !== undefined ? opts.yMin : Math.min(...ys);
  let yMax = opts.yMax !== undefined ? opts.yMax : Math.max(...ys);
  if (yMin === yMax) { yMin -= 0.1; yMax += 0.1; }
  const yPad = (yMax - yMin) * 0.08;
  yMin -= yPad; yMax += yPad;

  const sx = x => pad.l + (x - xMin) / (xMax - xMin) * (W - pad.l - pad.r);
  const sy = y => H - pad.b - (y - yMin) / (yMax - yMin) * (H - pad.t - pad.b);

  let html = "";
  for (let i = 0; i <= 4; i++) {
    const yv = yMin + (yMax - yMin) * (i / 4);
    const yp = sy(yv);
    html += `<line x1="${pad.l}" y1="${yp}" x2="${W-pad.r}" y2="${yp}" stroke="#1f2a3f" stroke-width="1"/>`;
    html += `<text x="${pad.l-6}" y="${yp+4}" fill="#8b9bb4" font-size="10.5" text-anchor="end">${yv.toFixed(opts.digits ?? 2)}</text>`;
  }
  if (opts.zeroLine && yMin < 0 && yMax > 0) {
    const y0 = sy(0);
    html += `<line x1="${pad.l}" y1="${y0}" x2="${W-pad.r}" y2="${y0}" stroke="#475569" stroke-dasharray="4 3" stroke-width="1"/>`;
  }
  for (const s of series) {
    const pts = s.data.filter(d => d.y !== null && d.y !== undefined && !Number.isNaN(d.y));
    if (!pts.length) continue;
    const dStr = pts.map((p, i) => `${i===0?'M':'L'}${sx(p.x).toFixed(1)},${sy(p.y).toFixed(1)}`).join(" ");
    html += `<path d="${dStr}" fill="none" stroke="${s.color}" stroke-width="2.2" ${s.dash ? 'stroke-dasharray="5 4"' : ''}/>`;
    const last = pts[pts.length - 1];
    html += `<circle cx="${sx(last.x).toFixed(1)}" cy="${sy(last.y).toFixed(1)}" r="3.5" fill="${s.color}"/>`;
  }
  html += `<text x="${pad.l}" y="${H-6}" fill="#8b9bb4" font-size="10.5">step ${xMin}</text>`;
  html += `<text x="${W-pad.r}" y="${H-6}" fill="#8b9bb4" font-size="10.5" text-anchor="end">step ${xMax}</text>`;
  svg.innerHTML = html;
}

function fmt(v, d=3, suf="") { return (v === null || v === undefined || Number.isNaN(v)) ? "-" : v.toFixed(d) + suf; }

async function refresh() {
  try {
    const res = await fetch("/api/status");
    const st = await res.json();
    const tr = st.data.train, te = st.data.test;
    document.getElementById("data-pill").textContent = `Train: ${tr.states.toLocaleString()} (${tr.shards} shards) · Test: ${te.states.toLocaleString()}`;
    const g = st.gpu;
    const gpill = document.getElementById("gpu-pill");
    if (g) {
      const usedG = (g.mem_used_mb / 1024).toFixed(1), totG = (g.mem_total_mb / 1024).toFixed(1);
      gpill.style.display = "inline-flex";
      gpill.textContent = `GPU ${g.util}% · ${usedG}/${totG}GB · ${g.temp_c}°C`;
    } else {
      gpill.style.display = "none";
    }

    const names = Object.keys(st.runs);
    if (!selectedRun || !st.runs[selectedRun]) {
      selectedRun = names.find(n => st.runs[n].active) || names[0] || null;
    }
    const tabs = document.getElementById("run-tabs");
    tabs.innerHTML = names.map(n => {
      const r = st.runs[n];
      const badge = r.active ? "● " : (r.done ? "✓ " : "");
      return `<button class="tab ${n===selectedRun?'active':''}" onclick="selectedRun='${n}';refresh()">${badge}${r.role}: ${n}</button>`;
    }).join("") || `<span class="sub">No runs yet</span>`;

    const run = selectedRun ? st.runs[selectedRun] : null;
    const dot = document.getElementById("live-dot");
    const ltxt = document.getElementById("live-txt");
    if (run && run.active) { dot.className = "dot"; ltxt.textContent = "Training Live"; }
    else if (run && run.done) { dot.className = "dot idle"; ltxt.textContent = "Completed"; }
    else { dot.className = "dot idle"; ltxt.textContent = "Idle"; }

    if (!run) return;
    const L = run.latest || {};
    const pct = L.target_steps ? Math.min(100, (L.step || 0) / L.target_steps * 100) : 0;
    const gpuCard = g ? `
      <div class="card">
        <h2>GPU (${g.name.replace('NVIDIA GeForce ', '')})</h2>
        <div class="big" style="color:${g.util>=80?'var(--green)':'var(--accent)'}">${g.util}% <span style="font-size:14px;color:var(--muted);font-weight:600">${g.temp_c}°C</span></div>
        <div class="sub">VRAM ${(g.mem_used_mb/1024).toFixed(1)} / ${(g.mem_total_mb/1024).toFixed(1)} GB${g.power_w !== null ? ' · ' + g.power_w + 'W' : ''}</div>
        <div class="bar-bg"><div class="bar-fg" style="width:${Math.min(100, g.mem_used_mb/Math.max(1,g.mem_total_mb)*100).toFixed(1)}%"></div></div>
      </div>` : '';
    document.getElementById("kpi-row").innerHTML = gpuCard + `
      <div class="card">
        <h2>Progress (${run.role})</h2>
        <div class="big">${L.step ?? 0}${L.target_steps ? ' / ' + L.target_steps : ''}</div>
        <div class="sub">${fmt(L.elapsed_min,1,'m')} · ${L.shards ?? 0} shards · ckpt ${run.ckpt_mb} MB</div>
        ${L.target_steps ? `<div class="bar-bg"><div class="bar-fg" style="width:${pct.toFixed(1)}%"></div></div>` : ''}
      </div>
      <div class="card">
        <h2>Value (Brier / Corr)</h2>
        <div class="big">${fmt(L.brier,4)} / ${fmt(L.score_corr,3)}</div>
        <div class="sub">Const Brier: ${fmt(L.brier_constant,4)} · Loss V: ${fmt(L.loss_v,3)}</div>
      </div>
      <div class="card">
        <h2>M2 Within-Quest / M3 Pair</h2>
        <div class="big">${L.within_q_acc !== undefined ? (L.within_q_acc*100).toFixed(1)+'%' : '-'} / ${L.pair_acc !== undefined ? (L.pair_acc*100).toFixed(1)+'%' : '-'}</div>
        <div class="sub">M2: same-quest ranking · M3: action-pair accuracy</div>
      </div>
      <div class="card">
        <h2>Policy Gain vs Rule</h2>
        <div class="big" style="color:${(L.gain||0)>=0?'var(--green)':'var(--pink)'}">${L.gain !== undefined ? (L.gain>=0?'+':'')+L.gain.toFixed(4) : '-'}</div>
        <div class="sub">Max possible: ${fmt(L.gain_possible,4)} · Loss P: ${fmt(L.loss_p,3)}</div>
      </div>
    `;
    document.getElementById("arena-box").innerHTML = run.arena ? `<div class="arena">[ARENA vs RULE] ${run.arena}</div>` : "";
    const pts = run.points || [];
    drawChart("chart-loss", [
      {color: "#58a6ff", data: pts.map(p => ({x: p.step, y: p.loss_p}))},
      {color: "#f778ba", data: pts.map(p => ({x: p.step, y: p.loss_v}))},
    ], {digits: 2});
    drawChart("chart-val", [
      {color: "#3fb950", data: pts.map(p => ({x: p.step, y: p.score_corr}))},
      {color: "#d29922", data: pts.map(p => ({x: p.step, y: p.brier}))},
    ], {digits: 3, yMin: 0, yMax: 1});
    drawChart("chart-rank", [
      {color: "#bc8cff", data: pts.map(p => ({x: p.step, y: p.within_q_acc !== undefined ? p.within_q_acc*100 : null}))},
      {color: "#58a6ff", data: pts.map(p => ({x: p.step, y: p.pair_acc !== undefined ? p.pair_acc*100 : null}))},
    ], {digits: 1, yMin: 40, yMax: 100});
    drawChart("chart-gain", [
      {color: "#3fb950", data: pts.map(p => ({x: p.step, y: p.gain}))},
      {color: "#8b9bb4", dash: true, data: pts.map(p => ({x: p.step, y: p.gain_possible}))},
    ], {digits: 4, zeroLine: true});

    document.getElementById("log-name").textContent = `${run.name}.log`;
    const box = document.getElementById("log-box");
    box.textContent = (run.log_tail || []).join("\n") || "Waiting for log lines...";
    box.scrollTop = box.scrollHeight;
  } catch (e) {
    document.getElementById("live-txt").textContent = "Disconnected";
  }
}
refresh();
setInterval(refresh, 2000);
</script>
</body>
</html>
"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        return  # keep stderr quiet

    def do_GET(self) -> None:
        if self.path == "/api/status":
            body = json.dumps(collect_status()).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            body = HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8780)
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"Monitoring board running at http://{args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
