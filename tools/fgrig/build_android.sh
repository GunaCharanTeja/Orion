#!/bin/sh
# Builds the Orion FG test rig for an arm64 Android phone (run it from /data/local/tmp over adb). usage: build_android.sh <out> [shader header dir]
ZFG="$(cd "$(dirname "$0")/../../app/src/main/cpp/zerofg" && pwd -W)"
HERE="$(cd "$(dirname "$0")" && pwd -W)"
OUT="$1"; SHADERS="${2:-$ZFG/shaders/prebuilt/rc3}"
NDK="${NDK:-D:/Tools/android-sdk/ndk/29.0.14206865}/toolchains/llvm/prebuilt/windows-x86_64"
"$NDK/bin/clang++.exe" --target=aarch64-linux-android29 --sysroot="$NDK/sysroot" -std=c++20 -O2 -fvisibility=hidden -Wno-deprecated-declarations -DNOMINMAX \
  -I "$ZFG/include" -I "$ZFG/src" -I "$SHADERS" \
  "$HERE/fgrig.cpp" "$ZFG/src/zerofg.cc" "$ZFG/src/df/df_context.cc" "$ZFG/src/rc7/rc7_context.cc" "$ZFG/src/hud/hud_layer.cc" \
  -lvulkan -llog -static-libstdc++ -o "$OUT"
