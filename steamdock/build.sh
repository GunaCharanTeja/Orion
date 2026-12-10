#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright 2026 125hz (adapted from madeira-dock tools/build.sh and bcd-games build/madeira-dock/build.sh)
# Madeira Converter Exception: see LICENSE-EXCEPTION.md
# Modified for Orion, 2026-12-05.
#
# Builds dockhost.exe (x86-64 Windows, run in the container) and its notices into the app's assets.
# Usage: LLVM_MINGW=<llvm-mingw>/bin bash steamdock/build.sh [--check]
#   --check  also build and run the host's own tests with a host clang (HOST_CC, default clang)
set -euo pipefail
cd "$(dirname "$0")"
mingw="${LLVM_MINGW:-/d/Tools/llvm-mingw-20261020-ucrt-x86_64/bin}"
cc="$mingw/x86_64-w64-mingw32-clang"
out=../app/src/main/assets/steam
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

if [ "${1:-}" = "--check" ]; then
    for test in probe validation auth client_layout friends_format; do
        "${HOST_CC:-clang}" -std=c11 -g -O1 -Wall -Wextra -Werror -D_CRT_SECURE_NO_WARNINGS \
            -Isrc "src/$test.c" "tests/test-$test.c" -o "$tmp/test-$test.exe"
        "$tmp/test-$test.exe"
        echo "ok $test"
    done
fi

# --no-insert-timestamp keeps the output reproducible
"$cc" -std=c11 -O2 -Wall -Wextra -Werror -Wno-cast-function-type -static -mwindows -Wl,--strip-all -Wl,--no-insert-timestamp \
    -o "$tmp/dockhost.exe" src/*.c -ladvapi32

section() { printf '\n\n==== %s ====\n\n' "$1"; }
{
    cat LICENSE
    printf '\nSource: the steamdock folder of Orion, a modified copy of https://github.com/125hz/madeira-dock (MODIFICATIONS.md).\n'
    section 'LICENSE-EXCEPTION.md (Madeira Converter Exception)'
    cat LICENSE-EXCEPTION.md
    section 'LICENSE-BCD.md (additional terms of the changes in patches/)'
    cat patches/LICENSE-BCD.md
    section 'COPYING (GNU General Public License, version 3)'
    cat COPYING
    section 'MinGW-w64 runtime notice (statically linked runtime)'
    cat notices/MinGW-w64-runtime.txt
    section 'LLVM runtime notice'
    cat notices/LLVM.txt
} > "$tmp/dock-notices.txt"

mkdir -p "$out"
cp "$tmp/dockhost.exe" "$tmp/dock-notices.txt" "$out/"
sha256sum "$out/dockhost.exe"
