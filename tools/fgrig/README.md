# Orion FG lab (PC)

Everything here runs on the PC. Nothing in it runs on a phone; see `docs/framegen/ORION_FG.md` for what was and was not verified.

| File | Use |
|---|---|
| `build.sh <out.exe> [shader dir]` | builds `fgrig.cpp` with the phone's own engine sources (needs clang++ and the Vulkan SDK) |
| `fgrig.cpp` | scores the engine against really rendered in-between frames. `--raw clip.rgb --w --h --n`, or `--scene scene.spv`; `--k 2/3/4`, `--mode quality/economy`, `--half`, `--df <DfOption bits>`, `--passes`, `--ref <frames dir>`, `--cache <file>` (pipeline cache timing) |
| `scene.comp` | procedural test scenes (corridor, orbit, scroller, spin): compile with glslc to `scene.spv` |
| `suite.py <exe> <scene.spv> <out.json> [--ref DIR] [--half]` | the 12-run table; `--ref` compares the made frames with an earlier build's |
| `regs.py` | malioc on one pass: work registers, occupancy, spills, cycles (Mali) |
| `audit.py <shaders dir>` | malioc over every Balanced pass on Mali G31..G720 |
| `audit_adreno.py <shaders dir>` | Qualcomm AOC over every pass on Adreno 608..830 (spec constants baked in with spirv-opt) |
| `audit_gl.py` | the renderer's GL shaders (draw, GSR, RCAS) on Mali (malioc) and Adreno (AOC) |
| `passes.py` | the production pass list (options and constants as the engine builds them) |
| `pacesim.cpp` | simulates the pacing in `fg_pacing.hpp` (virtual time): `--grid`, `--trace`, `--gpuname`, `--start`, `--gpu`, `--dropat`, `--dropby`, `--hitch` |

Tools expected: glslc (NDK `shader-tools`), spirv-opt (Vulkan SDK), malioc (Arm Performance Studio), aoc (`D:\Tools\AdrenoOfflineCompiler`); paths can be
overridden with GLSLC, SPIRV_OPT, MALIOC and AOC. Run Python with `-I` and absolute paths.
