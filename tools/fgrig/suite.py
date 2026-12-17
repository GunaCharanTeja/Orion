#!/usr/bin/env python3
"""Runs the Orion FG lab on every scene and mode and prints one table.

    python -I suite.py <fgrig.exe> <scene.spv> <out json> [--ref <earlier frames dir>] [--quick] [--half] [--no-sync2]

Each run is scored (PSNR against the really rendered in-between frame, plain-blend PSNR for comparison, moving-pixel PSNR).
With --ref DIR the made frames are compared to the ones an earlier build saved in DIR (bit-identical means a shader
rewrite changed nothing); without it the frames are saved to <out json>.frames/ so a later build can be checked against them.
"""
import json, os, re, subprocess, sys

exe, spv, out = sys.argv[1:4]
ref = None
quick = "--quick" in sys.argv
extra = [a for a in ("--half", "--no-sync2") if a in sys.argv]
if "--df" in sys.argv:
    extra += ["--df", sys.argv[sys.argv.index("--df") + 1]]
if "--ref" in sys.argv:
    ref = sys.argv[sys.argv.index("--ref") + 1]
frames = out + ".frames"
os.makedirs(frames, exist_ok=True)

# (scene, k, mode, speed): scene 0 corridor, 1 orbit, 2 scroller, 3 spin
RUNS = [(s, 2, m, 1.0) for s in range(4) for m in ("quality", "economy")]
RUNS += [(0, 4, "quality", 1.0), (1, 3, "quality", 1.0), (2, 4, "economy", 1.0), (3, 2, "quality", 2.5)]
if quick:
    RUNS = RUNS[:4]
N = 24 if quick else 40

results = {}
for scene, k, mode, speed in RUNS:
    tag = "s%d_k%d_%s_v%g" % (scene, k, mode, speed)
    cmd = [exe, "--scene", str(scene), "--scene-spv", spv, "--w", "1280", "--h", "720", "--n", str(N), "--k", str(k), "--mode", mode, "--speed", str(speed)]
    cmd += extra
    saved = os.path.join(frames, tag + ".bin")
    if ref:
        cmd += ["--ref", os.path.join(ref, tag + ".bin")]
    else:
        cmd += ["--save", saved]
    r = subprocess.run(cmd, capture_output=True, text=True)
    text = r.stdout + r.stderr
    m = re.search(r"TOTAL (\d+) pairs: engine ([\d.]+) dB \| blend ([\d.]+) dB \| moving: engine ([\d.]+) dB, blend ([\d.]+) dB \| mean abs err ([\d.]+)(?: \| GPU ms/frame median ([\d.]+))?", text)
    if not m:
        results[tag] = {"error": text[-300:]}
        print("%-28s ERROR %s" % (tag, text[-200:].strip()))
        continue
    d = dict(psnr=float(m.group(2)), blend=float(m.group(3)), move=float(m.group(4)), moveBlend=float(m.group(5)), mae=float(m.group(6)), ms=float(m.group(7) or 0))
    v = re.search(r"VS REFERENCE: max difference (\d+) levels, mean ([\d.]+)", text)
    if v:
        d["refMax"] = int(v.group(1)); d["refMean"] = float(v.group(2))
    results[tag] = d
    print("%-28s engine %6.2f dB (blend %6.2f) | moving %6.2f (blend %6.2f) | mae %7.3f | %6.2f ms%s" % (
        tag, d["psnr"], d["blend"], d["move"], d["moveBlend"], d["mae"], d["ms"],
        ("  | vs ref: max %d mean %.4f" % (d["refMax"], d["refMean"])) if "refMax" in d else ""))
json.dump(results, open(out, "w"), indent=1)
ok = [v for v in results.values() if "psnr" in v]
if ok:
    print("MEAN over %d runs: engine %.3f dB, moving %.3f dB, mae %.3f" % (len(ok), sum(v["psnr"] for v in ok) / len(ok), sum(v["move"] for v in ok) / len(ok), sum(v["mae"] for v in ok) / len(ok)))
