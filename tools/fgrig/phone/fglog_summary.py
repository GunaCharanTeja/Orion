#!/usr/bin/env python3
"""Summarises a FrameGen log (fglog.sh): engine, pipeline cache, tier changes, guard events, and the per-second game/shown rates."""
import re, sys, statistics
lines = open(sys.argv[1], encoding="utf-8", errors="replace").read().splitlines()
def grep(p): return [l for l in lines if re.search(p, l)]
for title, pat in (("engine", r"engine: |engine changed"), ("pipeline cache", r"pipeline cache"), ("device / hand-offs", r"GPU-side|generating at|game frames from")):
    got = grep(pat)
    print("== %s" % title); [print("  " + l[:200]) for l in got[:6]]
guard = grep(r"cost guard")
print("== cost guard events: %d" % len(guard)); [print("  " + l[:220]) for l in guard[:20]]
rows = []
for l in lines:
    m = re.search(r"game ([\d.]+) fps -> shown ([\d.]+) fps \(([\d.]+)x\), ([\d.]+) ms of GPU a generated frame", l)
    if m: rows.append(tuple(float(x) for x in m.groups()))
print("== per-second lines: %d" % len(rows))
if rows:
    g, s, r, ms = (list(c) for c in zip(*rows))
    gen = [x for x in rows if x[2] >= 1.1]
    print("  game fps  median %.1f  min %.1f | shown fps median %.1f | generating %d%% of the seconds" % (statistics.median(g), min(g), statistics.median(s), 100 * len(gen) / len(rows)))
    if gen:
        print("  GPU ms per generated frame: median %.2f  p90 %.2f  max %.2f" % (statistics.median(x[3] for x in gen), sorted(x[3] for x in gen)[int(0.9 * (len(gen) - 1))], max(x[3] for x in gen)))
