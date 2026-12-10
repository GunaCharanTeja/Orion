# Frame generation, phase 2: the renderer hook (what was measured, what was not)

The game's frames: GL scene -> hardware buffer (R10G10B10A2) -> Vulkan -> ZeroFG -> hardware buffer -> GL, with GL and Vulkan
handing off through sync fds (no CPU wait). Settings live only in the in-game menu (Display > Frame generation) and are kept
with the game; the HUD's frame rate reads "real -> total" while frames are generated.

## Phone-tested (same debug build on both phones, run at the same time)
| Test | Samsung SM-G990B2 (Adreno 660, stock driver Vulkan 1.1) | OPPO CPH2763 (Mali-G615 MC2, Vulkan 1.3) |
|---|---|---|
| made-up 30 fps source, Auto up to 4x | 4.00x, 114.7 fps shown, 4-5 ms a generated frame | 3.00x (90 Hz display cap), 70-88 fps shown, 7-15 ms |
| real Wine/D3D11 program, frame limit 30, target 60 | **30.0 -> 60.0 fps (2.00x)**, 8-10 ms | 29-30 -> 56-58 fps (2.0x), ~12 ms; phone at "HEAT severe" |
| program that repaints 1000+ times a second | not run | FG goes idle, as intended |

## GPU coverage by the gate (not by running on those GPUs)
The production gate (Vulkan >= 1.1, compute queue, extended storage formats, hardware buffer import, sampled+storage+linear on
R16F, RG16F, RGBA16F, A2B10G10R10, R8, RGBA8, 16x16 workgroups) applied to the 97 gpuprobe reports: **96 pass**, 1 fails
(SwiftShader, no hardware buffer import). All 96 also have `VK_KHR_external_semaphore_fd` and `VK_EXT_queue_family_foreign`, so
the GPU-side hand-offs are on everywhere; 80 have native sync2, 16 use the translated barriers.
Limits of this check: it reads reported formats and limits. It cannot see a driver bug like the Adreno 660 stale read, and the
1.1 reports did not record subgroup properties (the engine's own backend choice for them is untested).

## Not verified
- Older Adrenos: the Adreno 660's stale-read fix (a per-image barrier after each pyramid pass) is unconditional, so every GPU
  gets it, but only the 660 has been run. No other Adreno was available.
- Any Mali besides the G615 MC2; the Quality engine in a game; the Compat backend in the hook; a long session (heat, battery).
- Crossing/occluding motion: the made-up source showed smearing where two squares cross (one frame captured on the OPPO).
