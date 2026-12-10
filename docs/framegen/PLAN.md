# Orion frame generation on GPU + NPU/APU, no root

Status: plan only. Nothing here is built. Written 2026-12-10 after reading both reference repos in full
(`third_party_src/ZeroFG`, 83 commits, 8 branches; `third_party_src/FG-MTK`, 34 commits; both full clones, not shallow)
and the related clones `WinlatorMali`, `Winlator-NeuralScale`, `DroidDeck`, `Bannerlator`.

## 1. What the references really are

**ZeroFG 1.2.2** (`hy300leosquizz-ctrl/ZeroFG`, Apache-2.0 OR GPL-2.0-or-later, so it can go into Orion's GPL-3.0)
- A pure **Vulkan compute** engine. No neural network, nothing the NPU could run as it stands.
- API: `Interpolator::Create / Resize / Interpolate(cmdbuf, ctx, prev, cur, phase, out)`. It owns no queue, swapchain or
  timing. Phases for x2/x3/x4. Optional HUD planes, scene-cut mark, `Image::sequence` for reuse of the previous pair's motion.
- Pipeline: luma pyramid, global camera search, coarse-to-fine dense flow (seeded by "standing still" and the previous
  pair's flow), HUD hold, scene-cut test, bidirectional blend, then VTF fill for uncovered pixels.
- Backends: `Compat` (no optional feature), `Modern`, `Qcom` (uses `VK_QCOM_image_processing`, Adreno only). Optional
  fp16, 64-wide subgroups, cubic filtering. Requires Vulkan 1.3, `synchronization2`, `A2B10G10R10` storage images.
- Validated by its author on **Adreno 840 / 650 only** (0.78 ms x2 at 1280x640 on the 840, about 10 ms on the 650).
  "Made for Snapdragon" is therefore a validation fact, not a design limit: `Compat` is vendor neutral.
- Its presenter (`host/presenter`) is built for emulators that hand over AHardwareBuffers; it is not what we need.

**WinlatorMali** (your fork) vendors **ZeroFG 1.0.4 (the old RC3 engine)** with hand-made Mali shader forms
(`rc3_mali_d2/d4/d5a/d5b`). Its hook is in the Winlator renderer, not a Vulkan layer:
GL scene texture -> AHardwareBuffer shared with a private Vulkan device -> ZeroFG -> shared output buffer -> GL texture
shown before the newer real frame (`renderer/frame_gen.cpp`, 543 lines). Measured there: about 5 ms analysis +
2 ms per extra phase at 1280x720 on Mali-G615. Orion's native EGL renderer (`cpp/orion/renderer/egl.cpp`) is the same
lineage, so this hook ports almost directly. **Orion has no frame generation today.**

**FG-MTK** (reference only): a **root** daemon (`su`, `/data/local/tmp/fgmtkd`) that loads
`/vendor/lib64/mt6897/libneuron_adapter_mgvi.so` (hard-coded to one SoC) and runs a hand-built RIFE-lite graph
(`FGM2`: CONV2D, PRELU, ADD, DEPTH_TO_SPACE, CONCAT only) at 160x96 in 1.6 ms. Zero-copy AHardwareBuffer to
`NeuronMemory`. Warp, upscale, sharpen stay on the GPU. Capture is MediaProjection plus an overlay, and a Vulkan layer
that uses FSR3 optical flow on the GPU (no NPU). Good ideas to keep: the op-set discipline, flow+mask unpack on the GPU,
AHB sharing, fences. Not to keep: root, MediaProjection capture, one-SoC path, overlay presenter.

**Winlator-NeuralScale** (reference for the Snapdragon NPU): bundles `libQnnHtp*.so` and the HTP stubs in the APK,
loads them with `android_dlopen_ext` in the vendor namespace, compiles a graph on device, shares memory with Vulkan as an
AHardwareBuffer registered as a QNN memhandle, runs asynchronously (GPU works on frame N+1 while the NPU does frame N,
GPU-event sync, no stall). It claims to be root-free. Its stubs are for HTP v79/v81 only.

## 2. What we saw on your phones (read only, via adb)

| | OPPO CPH2763 | Samsung SM-G990B2 |
|---|---|---|
| SoC | MediaTek MT6878 (Dimensity 7300), Mali | Snapdragon 888 (SM8350, "lahaina"), Adreno 660 |
| Android | 16 | 16 |
| NPU entry visible to apps | `/vendor/etc/public.libraries.txt` lists `libneuron_adapter_mgvi.so`, `libneuron_runtime.7.so`, `libOpenCL.so` | `public.libraries.txt` lists `libcdsprpc.so`, `libadsprpc.so`, `libOpenCL.so`; vendor ships `libQnnHtpAltPrep{Stub,Skel}.so` |

Public-library listing means an ordinary app can `dlopen` them by soname, **no root**. This is a strong hint, not a proof:
phase 0 must prove it from inside Orion. Note the Snapdragon 888's Hexagon 780 is HTP **v68**, older than anything
NeuralScale targets, and the Dimensity 7300's APU is far smaller than the 8300's that FG-MTK used. Expect a small model.

## 3. Honest framing of what the NPU can add

ZeroFG is classical, so the NPU does not "run ZeroFG". The sensible split:

- **NPU:** a small learned optical-flow (plus occlusion/confidence) network at low resolution, INT8.
- **GPU (ZeroFG, unchanged):** receives that flow as an extra *seed candidate* beside its existing ones (still, previous
  flow, camera), refines it, and does HUD hold, scene cuts, the blend and the VTF fill.
- Why: it frees GPU time while the game is using the GPU (the real cost of frame generation on a phone), may handle large
  motion better, and runs concurrently. On a flagship Adreno the GPU search is already under 1 ms, so the win is mostly
  on Mali and old Adreno, plus power. **The plan has a measurement gate before any model work** (phase 1) so we do not
  build a model that saves nothing. If the NPU is slower than the GPU search on a given SoC, it is simply not used there.

## 4. Architecture

```
X server windows -> EGL renderer (scene texture)            [existing]
   -> FrameGen (new, native)
        real frame -> AHardwareBuffer slot (shared with Vulkan, as WinlatorMali does)
        GPU ZeroFG 1.2.x  <-- optional flow seed --  NpuFlow (async, own thread)
        generated frames -> AHB -> GL texture -> presented between real frames (eglPresentationTimeANDROID pacing)
NpuFlow interface (one file per backend, chosen at runtime, all optional):
   QnnHtp   Snapdragon: bundled libQnnHtp*, FastRPC via public libcdsprpc, stub/skel per HTP version
   Neuron   MediaTek:   libneuron_adapter_mgvi.so by soname (never a /vendor/lib64/mtXXXX path), found via public list
   Nnapi    generic:    ANeuralNetworks* through the platform's libneuralnetworks (API 29+ checked at runtime)
   none     GPU-only ZeroFG
```
- Hook level: **renderer first** (works for DXVK, VKD3D, D3D9, OpenGL games alike, no layer injection through the
  wrapper ICD). A swapchain-level Vulkan layer is a later option (needs the HUD-free native frame; Bannerlator's
  `BIONIC_FG_INTEGRATION_REPORT.md` lists the wrapper-ICD risks).
- Never stall the game: if the NPU result is late, ZeroFG runs from its own seeds (graceful fallback); if the GPU is
  late, show the real frame. Real frames are never delayed or reordered for a generated one.
- All of it behind a per-game/per-container setting (off by default), plus a telemetry line in the HUD.

## 5. Phases (each ends on a real phone, with screenshots, before the next starts)

**Phase 0 – Decisions and licences (no code)**
- Confirm the base: rebase on **ZeroFG 1.2.2** (dense-flow engine), not WinlatorMali's 1.0.4 copy; carry over the Mali
  shader forms as `Backend::kMali`-style variants. Keep upstream attribution (`ATTRIBUTION.md`, NOTICE, README credit,
  the author asks for credit). Choose Apache-2.0 for the vendored files.
- QNN: read the SDK `LICENSE.pdf` / `QNN_NOTICE.txt` for redistribution of `libQnnHtp*` in an APK. Unresolved from my
  search. If not allowed, Snapdragon NPU is out and the 888 uses GPU + (optionally) NNAPI.
- MediaTek: we ship nothing (we `dlopen` the phone's own library). Check LiteRT's NeuroPilot accelerator as an
  alternative (Google lists Dimensity 7300 to 9500, needs API 34; the phone is on 36).

**Phase 1 – Prove the unknowns (small throwaway probes, hidden developer screen)**
1. In-app, non-root: `dlopen("libneuron_adapter_mgvi.so")` and list devices; run a trivial 3-op graph on the OPPO.
2. In-app, non-root: bundle QNN HTP v68 stub/skel, `dlopen` via the vendor namespace, run a trivial graph on the Samsung
   through FastRPC (unsigned PD).
3. `ANeuralNetworks_getDeviceCount` on both (is there an NPU device exposed, and does it accept our op set).
4. Port `frame_gen` hook into Orion with ZeroFG 1.2.2 `Compat` on both phones; add GPU timestamps **per ZeroFG pass**
   (pyramid, camera, each flow level, resolve, VTF). Check `A2B10G10R10` storage-image support on Mali-G615 and
   Adreno 660; add the format fallback if missing.
5. **Gate:** report (a) whether each NPU path works without root, (b) NPU latency for a 160x96..320x180 conv stack vs the
   GPU time of ZeroFG's flow passes, (c) how many ms of GPU the game loses with FG on. Proceed per SoC only where an NPU
   path is both reachable and faster or cheaper in power. Otherwise that SoC stays GPU-only (still a real feature).

**Phase 2 – GPU frame generation shipped (valuable even if the NPU fails)**
- ZeroFG 1.2.2 in Orion: x2/x3/x4 capped by refresh, Balanced/Quality, scene-cut, HUD hold, pacing, thermal back-off.
- Vendor forms: Adreno (`Qcom` backend where present), Mali forms ported from WinlatorMali (wave16, no 64-wide
  subgroups), generic `Compat` elsewhere (Xclipse, PowerVR, Tensor). Auto-pick by `Capabilities`, with a per-GPU table.
- UI: container/shortcut options, in-game switch, controller-navigable, "Made for Orion" wording; HUD frame-time line.
- Verify on both phones: visible smoothness, game fps before/after, thermals.

**Phase 3 – `NpuFlow` plumbing**
- Interface, ring of AHB slots registered with the NPU runtime (QNN memhandle / `NeuronMemory` / NNAPI memory),
  completion by fence or event, own worker thread off the big cores, adaptive power profile, timeout fallback.
- Model container format with a manifest (input size, ops used, backend, version, hash). Models downloaded and
  verified, not bundled in the APK (keeps the slim-APK plan).
- Each backend lives in its own file and compiles out cleanly when its library is missing.

**Phase 4 – The model**
- Op set = intersection the three runtimes accept: conv, relu/prelu, add, concat, depth-to-space, resize. No warp or
  grid-sample on the NPU (warp stays on the GPU), as FG-MTK found.
- Start from a small public flow/interpolation network (RIFE-lite family, MIT; check each licence) distilled against
  ZeroFG's own GPU flow and a stronger teacher, INT8 quantisation-aware, outputs flow at 1/4 to 1/8 resolution + confidence.
- Training clips must be ones we may use (own captures, permissively licensed footage); no scraped commercial gameplay.
- Evaluate with ZeroFG's own lab method (PSNR and HF/GT on 30->60 pairs, the raycaster scenes) against GPU-only ZeroFG.
  Ship the model only if it beats GPU-only on quality or on GPU time, on that SoC.

**Phase 5 – Integration and pacing**
- Feed the NPU flow into ZeroFG as a seed; pipeline NPU(N) with GPU(N+1) (one frame of extra latency, measured and
  shown); scene-cut and HUD cases; fallback paths; soak test (30 min), thermal, battery watts.

**Phase 6 – Polish**
- Per-SoC capability table, settings text that says plainly what runs where ("GPU", "GPU + NPU"), tests (unit tests for
  the model format, ring buffers, fallback logic), docs, attribution.

## 6. What I can test where

- **OPPO (Dimensity 7300, Mali-G615):** Neuron adapter, NNAPI, ZeroFG on Mali. Same GPU family as FG-MTK's target.
- **Samsung (Snapdragon 888, Adreno 660, HTP v68):** QNN/FastRPC, ZeroFG on Adreno 660 (upstream measured about 10 ms
  there, so expect GPU-bound).
- Not available: Snapdragon 8 Elite (HTP v79/81), Dimensity 9xxx, Exynos, Tensor. Those paths are written to the
  documented APIs and marked "untested" until someone with the device reports.

## 7. Risks

1. QNN redistribution terms (blocker for Snapdragon NPU until read).
2. The 888's HTP v68 and the 7300's APU are weak; the model may not beat the GPU search. The phase 1 gate exists for this.
3. FastRPC unsigned-PD or vendor-namespace access may differ between Samsung firmware and others; needs the probe.
4. NNAPI is deprecated in recent Android; usable as a fallback, not as the main path.
5. Renderer-level capture sees the composed picture (HUD inside the frame); ZeroFG's HUD hold helps but is not perfect.
6. Extra latency (one real frame, more with the NPU pipeline) and extra GPU/thermal load; must be measurable in the HUD.
7. Model licences and training data.

## 8. Status (updated 2026-12-10)
- Decisions taken: base is ZeroFG 1.2.2; phase 1 probes done; NPU is an experimental opt-in switch until measured per SoC.
- Phase 1 results are in [PHASE1_FINDINGS.md](PHASE1_FINDINGS.md): the MediaTek APU is reachable without root and fast
  enough (1.3 ms for a flow-sized stack at 160x96); the Snapdragon 888's NNAPI NPU is not usable (QNN still unmeasured);
  97 reported GPUs show the engine must be taken below Vulkan 1.3 (barrier shim + SPIR-V 1.3 shaders) to run on all of them.
- Requirement added by the project owner: frame generation must work fully on every GPU in `D:\DXMali REPORTS\gpuprobe`.

## 9. Original decisions (answered)
1. Base ZeroFG **1.2.2** (recommended) or keep your 1.0.4 Mali fork as the base.
2. Start with phase 1 probes now (small, hidden, no change to normal use)?
3. NPU path ships as an opt-in "experimental" switch until measured per SoC (recommended).
