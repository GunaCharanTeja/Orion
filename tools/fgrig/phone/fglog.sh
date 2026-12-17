#!/bin/sh
# Records what Orion FG does in a real game session on the attached phone (the real Orion app, a CI or local release build).
#   usage:  sh fglog.sh <out log file> [seconds, default 120] [adb serial]
# Start the game and turn Orion FG on in the in-game menu, then run this (or run it first: it waits).
OUT="$1"; SECS="${2:-120}"; SERIAL="$3"
ADB="${ADB:-D:/Tools/android-sdk/platform-tools/adb.exe}"
[ -n "$SERIAL" ] && ADB="$ADB -s $SERIAL"
export MSYS_NO_PATHCONV=1
$ADB get-state >/dev/null 2>&1 || { echo "no phone attached (adb devices)"; exit 1; }
$ADB logcat -c
timeout "$SECS" $ADB logcat -v time -s FrameGen:I AutoFilter:I > "$OUT"
echo "wrote $OUT ($(wc -l < "$OUT") lines)"
python -I "$(dirname "$0")/fglog_summary.py" "$OUT"
