#!/bin/sh
# Builds the Orion FG test rig for the PC. usage: build.sh <out.exe> [shader header dir]
# The engine sources are the phone's own; the compiled shaders come from the given directory (default: the shipped set), so a
# rewritten shader can be tried against the shipped one without touching the app.
ZFG="$(cd "$(dirname "$0")/../../app/src/main/cpp/zerofg" && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$1"; SHADERS="${2:-$ZFG/shaders/prebuilt/rc3}"
VK="${VULKAN_SDK:-C:/VulkanSDK/1.4.363.0}"
clang++ -std=c++20 -O2 -fvisibility=hidden -Wno-deprecated-declarations -DNOMINMAX \
  -I "$ZFG/include" -I "$ZFG/src" -I "$SHADERS" -I "$VK/Include" \
  "$HERE/fgrig.cpp" "$ZFG/src/zerofg.cc" "$ZFG/src/df/df_context.cc" "$ZFG/src/rc7/rc7_context.cc" "$ZFG/src/hud/hud_layer.cc" \
  -L "$VK/Lib" -lvulkan-1 -o "$OUT"
