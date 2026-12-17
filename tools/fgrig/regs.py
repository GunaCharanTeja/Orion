#!/usr/bin/env python3
"""Compiles one Orion FG compute shader the way the app does and asks malioc what it costs on several Mali cores.

    python -I regs.py <shaders dir> <subdir> <file.comp> [-DNAME=V ...] [-S loc=value ...] [--cores Mali-G615,Mali-G57,...]

Prints work registers (32 or fewer keeps full occupancy), occupancy, spill bytes and the cycle bound per pipe. Specialization constants
(-S) are the production ones the engine passes (location 0 direction, 1 options, 2 product options; see df_context.cc MakePass).
Tools are found next to the Android NDK and the Vulkan SDK; set GLSLC, SPIRV_OPT and MALIOC to override.
"""
import json, os, subprocess, sys, tempfile

GLSLC = os.environ.get("GLSLC", r"D:/Tools/android-sdk/ndk/29.0.14206865/shader-tools/windows-x86_64/glslc.exe")
OPT = os.environ.get("SPIRV_OPT", r"C:/VulkanSDK/1.4.363.0/Bin/spirv-opt.exe")
MALIOC = os.environ.get("MALIOC", r"D:/Project NOName/Mali-extracted/PFiles64/Arm/Arm Performance Studio 2026.5/mali_offline_compiler/malioc.exe")
DEFAULT_CORES = "Mali-G615,Mali-G57,Mali-G52,Mali-G710,Mali-G720"


def compile_spv(shaders, sub, src, defines, out):
    raw = out + ".raw"
    cmd = [GLSLC, "-fshader-stage=compute", "--target-env=vulkan1.1", "--target-spv=spv1.3", "-I", os.path.join(shaders, sub), os.path.join(shaders, sub, src), "-o", raw]
    cmd += ["-D" + d for d in defines]
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode:
        sys.exit("glslc: " + r.stderr[:800])
    r = subprocess.run([OPT, "--target-env=vulkan1.1", "-O", raw, "-o", out], capture_output=True, text=True)
    if r.returncode:
        sys.exit("spirv-opt: " + r.stderr[:400])


def cost(spv, core, spec):
    spec = list(spec)
    while True:
        args = [MALIOC, "-c", core, "--vulkan", "--spirv", "--format", "json"]
        for s in spec:
            args += ["-S", s]
        r = subprocess.run(args + [spv], capture_output=True, text=True)
        # a shader has only some of the constants the engine passes: leave out the ones malioc says are not there
        missing = [s for s in spec if "No integer specialization constant at location %s" % s.split("=")[0] in r.stdout + r.stderr]
        if not missing:
            break
        spec = [s for s in spec if s not in missing]
    try:
        v = json.loads(r.stdout)["shaders"][0]["variants"][0]
    except Exception:
        return None
    props = {x["name"]: x["value"] for x in v["properties"]}
    cyc = dict(zip(v["performance"]["pipelines"], v["performance"]["total_cycles"]["cycle_count"]))
    arith = cyc.get("arith_total", cyc.get("arithmetic", cyc.get("arith", 0)))
    return dict(regs=props.get("work_registers_used"), occ=props.get("thread_occupancy"), spill=props.get("stack_spill_bytes") or 0,
                ls=cyc.get("load_store", 0), arith=arith, tex=cyc.get("texture", 0))


def main():
    args = sys.argv[1:]
    shaders, sub, src = args[:3]
    rest = args[3:]
    cores = DEFAULT_CORES
    if "--cores" in rest:
        i = rest.index("--cores")
        cores = rest[i + 1]
        del rest[i:i + 2]
    defines = [a[2:] for a in rest if a.startswith("-D")]
    spec = [rest[i + 1] for i, a in enumerate(rest) if a == "-S"]
    with tempfile.TemporaryDirectory() as tmp:
        spv = os.path.join(tmp, "x.spv")
        compile_spv(shaders, sub, src, defines, spv)
        for core in cores.split(","):
            c = cost(spv, core, spec)
            if c is None:
                print("%-28s error" % core)
                continue
            print("%-14s regs %3s  occ %4s%%  spill %4s B | cycles ls %6.1f arith %6.1f tex %6.1f" % (core, c["regs"], c["occ"], c["spill"], c["ls"], c["arith"], c["tex"]))


if __name__ == "__main__":
    main()
