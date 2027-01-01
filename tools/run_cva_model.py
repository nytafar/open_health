#!/usr/bin/env python3
"""Estimate cardiovascular age + pulse-wave velocity from the ring's raw PPG.

Decodes the `cva_raw_ppg_data` events (BLE tag 0x81) the ring emits when the
`cva_ppg` (CAP_CVA_PPG_SAMPLER, id 13) feature is enabled, reconstructs the PPG
waveform, segments it the way the app does (groups of 1500 samples), and runs
Oura's decrypted `cva_2_1_0.pt` or `cva_1_3_0.pt` model.

Decode: each 0x81 body is a stateful delta stream. Byte 0x80 marks the next
three bytes as a signed 24-bit absolute ADC sample; every other byte is a signed
int8 delta from the previous sample. A measurement = a run of events <2 s apart
(~1503 samples ≈ 10 s @ ~140 Hz on Ring 5). The model wants segments of exactly
1500 samples.

Model I/O (from CardiovascularAgeV2Model in the decompiled app):
  forward(ppg_segments [n,1500] f32, demographics [1,5] f32)
    demographics = [sex(-1 F / +1 M / 0 other), height_m, age_years, ring_size, weight_kg]
  -> (daily_cva, quality, raw_quality, daily_pwv, ppg_segment_metrics[n,11])

cva_1_3_0 (still shipped in app 7.36) has the same outputs but takes
  forward(ppg_segments [n,1500], sampling_rates [n,1], timestamps [n,1], demographics [1,4])
    demographics = [sex, height_m, age_years, ring_size]
and accepts 50 Hz only: rings that sample faster (Ring 5, ~140 Hz) need cva_2_1_0.

cva_2_1_5 is NOT a drop-in for 2_1_0: it takes 128-d embeddings from
ppg_foundation_1_0_4, which the app downloads at runtime and does not ship in the APK.

NOTE: daily_cva tracks the input age (it is a *vascular* age anchored to your
chronological age and adjusted by PPG morphology), so pass real demographics for a
meaningful number. daily_pwv (m/s) is PPG-only.

Usage: python tools/run_cva_model.py [DB] [--sex M|F|O] [--age Y] [--height M]
                                      [--weight KG] [--ring N] [--since-cursor DS]
"""
import argparse
import sqlite3
import sys
from pathlib import Path

import numpy as np
import torch

from _common import resolve_db, resolve_model

REPO = Path(__file__).resolve().parent.parent
MODEL = resolve_model(REPO, ["cva_2_1_0.pt", "cva_1_3_0.pt"])
SEG_LEN = 1500          # samples per segment (hard model constant)
CVA_1_3_HZ = 50         # the only sampling rate cva_1_3_0 accepts
GAP_DS = 20             # >2 s (deciseconds) splits two PPG measurements


def decode_cva_ppg_bodies(bodies):
    samples = []
    acc = 0
    for body in bodies:
        data = bytes(body)
        i = 0
        while i < len(data):
            b = data[i]
            if b == 0x80 and i + 3 < len(data):
                raw = data[i + 1] | (data[i + 2] << 8) | (data[i + 3] << 16)
                if raw & 0x800000:
                    raw -= 0x1000000
                acc = raw
                samples.append(acc)
                i += 4
            else:
                acc += b - 256 if b > 127 else b
                samples.append(acc)
                i += 1
    return np.asarray(samples, dtype=np.float32)


def sample_rate(n_samples, first_ds, last_ds):
    """Approximate rate of one burst. Slightly high: the last packet has no duration."""
    return n_samples / max((last_ds - first_ds) / 10, 0.1)


def build_segments(db, since_ds, hz=None):
    """1500-sample segments, their ring timestamps and the number of bursts. With `hz`,
    bursts sampled at another rate are left out."""
    con = sqlite3.connect(str(db))
    rows = con.execute(
        "SELECT ring_timestamp, body FROM events WHERE tag=129 AND ring_timestamp>? "
        "ORDER BY ring_timestamp",
        (since_ds,),
    ).fetchall()
    con.close()
    if not rows:
        sys.exit("no cva_raw_ppg_data (tag 0x81) events — is cva_ppg enabled? (oura feature-status)")
    ts = np.array([r[0] for r in rows])
    # split into contiguous measurement runs, decode each, chunk into 1500
    runs, cur = [], [0]
    for i in range(1, len(rows)):
        if ts[i] - ts[i - 1] > GAP_DS:
            runs.append(cur)
            cur = []
        cur.append(i)
    runs.append(cur)
    segs, seg_ts = [], []
    for run in runs:
        wave = decode_cva_ppg_bodies([rows[k][1] for k in run])
        if hz and len(wave) >= SEG_LEN:
            rate = sample_rate(len(wave), ts[run[0]], ts[run[-1]])
            if not 0.9 * hz <= rate <= 1.2 * hz:
                continue
        for s in range(0, len(wave) - SEG_LEN + 1, SEG_LEN):
            segs.append(wave[s : s + SEG_LEN])
            seg_ts.append(int(ts[run[0]]))
    return segs, seg_ts, len(runs)


def load_profile(db):
    # profile.json (editable, gitignored) sits next to the DB; CLI args override it.
    import json
    try:
        return json.loads((Path(db).parent / "profile.json").read_text())
    except Exception:
        return {}


def main():
    p = argparse.ArgumentParser()
    p.add_argument("db", nargs="?", default=None)
    # default None → fall back to profile.json, then to a built-in default
    p.add_argument("--sex", default=None, choices=["M", "F", "O"])
    p.add_argument("--age", type=float, default=None)
    p.add_argument("--height", type=float, default=None, help="meters")
    p.add_argument("--weight", type=float, default=None, help="kg")
    p.add_argument("--ring", type=float, default=None, help="ring size")
    p.add_argument("--since-cursor", type=int, default=0, help="only events with ring_timestamp > this")
    p.add_argument("--json", action="store_true", help="emit machine-readable JSON")
    args = p.parse_args()
    if not MODEL.exists():
        sys.exit(f"model not found: {MODEL}")

    db = resolve_db(args.db, REPO)
    prof = load_profile(db)
    pick = lambda cli, key, dflt: cli if cli is not None else prof.get(key, dflt)
    args.sex = pick(args.sex, "sex", "M")
    args.age = float(pick(args.age, "age", 30.0))
    args.height = float(pick(args.height, "height_m", 1.78))
    args.weight = float(pick(args.weight, "weight_kg", 75.0))
    args.ring = float(pick(args.ring, "ring_size", 10.0))

    is_v1 = MODEL.name.startswith("cva_1_")
    segs, seg_ts, n_runs = build_segments(db, args.since_cursor, hz=CVA_1_3_HZ if is_v1 else None)
    if not segs and is_v1:
        sys.exit(f"no full {SEG_LEN}-sample PPG segment at {CVA_1_3_HZ} Hz ({n_runs} measurement runs); "
                 "faster rings need cva_2_1_0.pt")
    if not segs:
        sys.exit(f"no full {SEG_LEN}-sample PPG segment available ({n_runs} measurement runs, all too short)")
    ppg = torch.tensor(np.stack(segs), dtype=torch.float32)
    sex = {"F": -1.0, "M": 1.0, "O": 0.0}[args.sex]
    m = torch.jit.load(str(MODEL), map_location="cpu").eval()
    with torch.no_grad():
        if is_v1:
            n = len(segs)
            demo = torch.tensor([[sex, args.height, args.age, args.ring]], dtype=torch.float32)
            cva, quality, raw_quality, pwv, seg_metrics = m(
                ppg, torch.full((n, 1), CVA_1_3_HZ), torch.tensor(seg_ts).reshape(n, 1), demo)
        else:
            demo = torch.tensor([[sex, args.height, args.age, args.ring, args.weight]], dtype=torch.float32)
            cva, quality, raw_quality, pwv, seg_metrics = m(ppg, demo)

    if args.json:
        import json
        print(json.dumps({
            "model": MODEL.stem, "segments": int(ppg.shape[0]), "measurements": n_runs,
            "vascular_age": round(cva.item(), 1), "chronological_age": args.age,
            "pwv_ms": round(pwv.item(), 2),
            "quality": round(quality.item()), "raw_quality": round(raw_quality.item(), 2),
        }))
        return

    print(f"CVA (cardiovascular age) — {ppg.shape[0]} PPG segments from {n_runs} measurements")
    print(f"  demographics: sex={args.sex} age={args.age:.0f} height={args.height} weight={args.weight} ring={args.ring}")
    print(f"  vascular age : {cva.item():.1f} years   (anchored to input age; here {cva.item()-args.age:+.1f}y vs chronological)")
    print(f"  pulse-wave velocity: {pwv.item():.2f} m/s   (lower = less arterial stiffness)")
    print(f"  quality: {quality.item():.0f}  raw_quality: {raw_quality.item():.2f}")


if __name__ == "__main__":
    main()
