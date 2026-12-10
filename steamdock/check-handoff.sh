#!/bin/bash
# The dock's own parser on the sign-in file the app's code writes: run testDebugUnitTest first, then this.
set -euo pipefail
cd "$(dirname "$0")"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
"${HOST_CC:-clang}" -std=c11 -D_CRT_SECURE_NO_WARNINGS -I src check-handoff.c src/auth.c -o "$out/check-handoff.exe"
"$out/check-handoff.exe" ../app/build/steam-handoff.bin
