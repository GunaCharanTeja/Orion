#!/usr/bin/env python3
"""Qualcomm Adreno Offline Compiler (AOC) audit of the Balanced engine's production passes.

    python -I audit_adreno.py <shaders dir> [--archs a650,a740,...] [--only name,name] [--out table.json]

AOC 7.1.0 cannot take specialization constants on its command line (its parser rejects every value), so they are baked into the SPIR-V
with spirv-opt --set-spec-const-default-value and folded, then AOC compiles the result. Per pass and GPU: the full-precision register
footprint (fewer is better: Adreno runs more waves with fewer registers), half-precision footprint, scratch bytes (a spill), main-shader
instructions, and the share of cycles with exposed long-latency waits (memory not hidden by other waves).
"""
import json, os, re, subprocess, sys, tempfile
from concurrent.futures import ThreadPoolExecutor
here = os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0, here)
import regs
from passes import PASSES
AOC = os.environ.get("AOC", r"D:/Tools/AdrenoOfflineCompiler/aoc.exe")
shaders = sys.argv[1]
archs = "a608,a640,a650,a660,a730,a740,a750,a830"
if "--archs" in sys.argv: archs = sys.argv[sys.argv.index("--archs") + 1]
if "--only" in sys.argv:
    keep = sys.argv[sys.argv.index("--only") + 1].split(","); PASSES = [p for p in PASSES if p[0] in keep]
out = sys.argv[sys.argv.index("--out") + 1] if "--out" in sys.argv else None
tmp = tempfile.mkdtemp(prefix="aoc_")

def stat(text, key, section="Main Shader Stats"):
    body = text.split(section, 1)[1] if section in text else text
    m = re.search(key + r"\s*:\s*([\d.]+)", body)
    return float(m[1]) if m else None

def run(job):
    (name, sub, src, defs, spec), arch = job
    base = os.path.join(tmp, re.sub(r"\W", "_", name) + "_" + arch)
    raw = base + "_raw.spv"
    if not os.path.exists(raw): regs.compile_spv(shaders, sub, src, defs, raw)
    f = base + ".comp.spv"
    cmd = [regs.OPT, "--target-env=vulkan1.1"]
    if spec: cmd += ["--set-spec-const-default-value", " ".join("%s:%d" % (l, v) for l, v in spec)]
    cmd += ["-O", raw, "-o", f]
    subprocess.run(cmd, capture_output=True)
    r = subprocess.run([AOC, "-api=Vulkan", "-arch=" + arch, "-dump=stats_perf", f], capture_output=True, text=True)
    t = r.stdout + r.stderr
    if "Compilation succeeded" not in t: return name, arch, None
    return name, arch, dict(full=stat(t, "Full precision register footprint per shader instance"), half=stat(t, "Half precision register footprint per shader instance"),
                            scratch=stat(t, "Scratch memory usage per shader instance"), instr=stat(t, "Total instruction count"),
                            tex=stat(t, "Texture read instruction count"), mem=stat(t, "Memory read instruction count"),
                            exposed=stat(t, "Cycles with exposed long latency sync instructions", "Latency Hiding Stats"),
                            alu16=stat(t, "ALU instruction count - 16 bit"))
# the raw compile (glslc + opt) is the same for every GPU: do it once per pass first
for p in PASSES: run((p, archs.split(",")[0]))
with ThreadPoolExecutor(6) as ex:
    res = list(ex.map(run, [(p, a) for p in PASSES for a in archs.split(",")]))
table = {}
for n, a, d in res: table.setdefault(n, {})[a] = d
al = archs.split(",")
def show(title, fn):
    print("\n" + title); print("%-16s" % "pass" + "".join("%9s" % a for a in al))
    for p in PASSES:
        print("%-16s" % p[0] + "".join("%9s" % (fn(table[p[0]].get(a)) if table[p[0]].get(a) else "?") for a in al))
show("registers (full precision footprint; half precision; scratch = spill)", lambda d: "%d/%d%s" % (d["full"], d["half"], "s%d" % d["scratch"] if d["scratch"] else ""))
show("main shader instructions", lambda d: "%d" % d["instr"])
show("exposed long-latency cycles (%): memory waits other waves do not hide", lambda d: "%.0f" % d["exposed"])
if out: json.dump(table, open(out, "w"), indent=1)
