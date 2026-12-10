# QNN probe (measurement only; not part of the Orion app)

A throwaway Android app that times a flow-network-sized convolution stack on Qualcomm's own runtime (QNN)
through ONNX Runtime's QNN backend (`com.microsoft.onnxruntime:onnxruntime-android-qnn`, MIT, which pulls
Qualcomm's `com.qualcomm.qti:qnn-runtime`). Nothing from Qualcomm is in this repository: Gradle downloads it.
Its licence (Qualcomm AI Hub Model License) allows benchmarking, but allows distribution only inside an
application, never standalone, and carries use restrictions and a covenant not to assert; see
docs/framegen/PHASE1_FINDINGS.md for why Orion does not ship it.

Build: `python gen_models.py`, copy `models/*.onnx` to `app/src/main/assets/`, add a Gradle wrapper, `./gradlew assembleDebug`.
Run: `adb shell am start -n qnn.probe/.Probe`, then `adb logcat -s QNNPROBE:I`.

Pitfalls that cost time here:
- ONNX Runtime silently falls back to the CPU when the QNN backend fails to start, and the timings then look
  plausible. The probe sets `session.disable_cpu_ep_fallback=1`, so a model either runs on QNN or fails.
- Since Android 12 an app may open `libcdsprpc.so` (the link to the Hexagon DSP) and `libOpenCL.so` only if the
  manifest declares them with `<uses-native-library android:required="false"/>`. Without `libcdsprpc.so` the
  HTP device fails with "QNN_DEVICE_ERROR_INVALID_CONFIG" (the log shows `library "libcdsprpc.so" not found`).
- `ADSP_LIBRARY_PATH` must name the app's native library directory (set with `android.system.Os.setenv`) and the
  libraries must be extracted (`useLegacyPackaging`, `android:extractNativeLibs="true"`).
