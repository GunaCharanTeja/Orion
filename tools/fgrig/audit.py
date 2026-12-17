#!/usr/bin/env python3
"""malioc audit of the Balanced (df) engine's production passes on low- and mid-range Mali cores.

    python -I audit.py <shaders dir> [--cores a,b,c] [--out table.json]

One row per pass, with the specialization constants and defines the engine uses (df_context.cc CreatePasses, compile_shaders.py).
A pass at 64 registers runs at half occupancy; a spill is memory traffic inside the shader. Prints the table and the passes to fix.
"""
import json, os, re, subprocess, sys
from concurrent.futures import ThreadPoolExecutor

here = os.path.dirname(os.path.abspath(__file__))
shaders = sys.argv[1]
cores = "Mali-G31,Mali-G51,Mali-G52,Mali-G57,Mali-G68,Mali-G610,Mali-G615,Mali-G710,Mali-G720"
if "--cores" in sys.argv: cores = sys.argv[sys.argv.index("--cores") + 1]
out = sys.argv[sys.argv.index("--out") + 1] if "--out" in sys.argv else None
from passes import PASSES
if "--only" in sys.argv:
    keep = sys.argv[sys.argv.index("--only") + 1].split(",")
    PASSES = [p for p in PASSES if p[0] in keep]

def run(p):
    name, sub, src, defs, spec = p
    cmd = [sys.executable, "-I", os.path.join(here, "regs.py"), shaders, sub, src, "--cores", cores]
    cmd += ["-D" + d for d in defs]
    for loc, v in spec: cmd += ["-S", "%s=%d" % (loc, v)]
    r = subprocess.run(cmd, capture_output=True, text=True)
    rows = {}
    for line in r.stdout.splitlines():
        m = re.match(r"(\S+)\s+regs\s+(\d+)\s+occ\s+(\d+)%\s+spill\s+(\d+) B \| cycles ls\s+([\d.]+) arith\s+([\d.]+) tex\s+([\d.]+)", line)
        if m: rows[m[1]] = dict(regs=int(m[2]), occ=int(m[3]), spill=int(m[4]), ls=float(m[5]), arith=float(m[6]), tex=float(m[7]))
    return name, rows, r.stderr[-200:] if not rows else ""

with ThreadPoolExecutor(6) as ex:
    results = list(ex.map(run, PASSES))
cl = cores.split(",")
print("%-12s" % "pass" + "".join("%12s" % c.replace("Mali-", "") for c in cl))
bad = []
for name, rows, err in results:
    cells = []
    for c in cl:
        r = rows.get(c)
        if not r: cells.append("%12s" % "?"); continue
        cells.append("%12s" % ("%d%s%s" % (r["regs"], "s%d" % r["spill"] if r["spill"] else "", "")))
        if r["regs"] > 32 or r["spill"]: bad.append((name, c, r))
    print("%-12s" % name + "".join(cells) + ("  " + err if err else ""))
print("\nbound pipe cycles (max of ls/arith/tex):")
for name, rows, _ in results:
    print("%-12s" % name + "".join("%12s" % ("%.1f" % max(rows[c]["ls"], rows[c]["arith"], rows[c]["tex"]) if c in rows else "?") for c in cl))
if out: json.dump({n: r for n, r, _ in results}, open(out, "w"), indent=1)
