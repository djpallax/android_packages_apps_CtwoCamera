#!/bin/bash
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
# Merges the bursts of a folder for the network: prepare.sh BURSTS [VALIDATION_ID...]
# Writes d/ (to train) and v/ (the halves that measure it) in the current folder.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); bursts=$(realpath "$1"); shift
mkdir -p d v build
cp "$here"/../../jni/{engine.h,raw.cpp} build/
build() { g++ -O3 -march=native -std=c++20 -I"$here/../../jni" -o "$1" "$here/export.cpp" "$2" -lpthread; }
build build/export build/raw.cpp
# The halves only compare if both are merged over the same frame: the first.
sed 's/if (s > best \* 1.03f) { best = s; ref = i; gref = g; }/if (!i) { best = s; ref = i; gref = g; }/' build/raw.cpp > build/raw_first.cpp
if cmp -s build/raw.cpp build/raw_first.cpp; then echo "merge() changed: update the line that picks the reference" >&2; exit 1; fi
build build/halves build/raw_first.cpp
for b in "$bursts"/*/; do
    [ -s "$b/info.json" ] && [ -s "$b/burst.raw" ] || continue
    id=$(basename "$b")
    python3 -I -c 'import json, sys; d = json.load(open(sys.argv[1])); print(d["w"], d["h"], d["frames"], d["sw"], d["sh"]); print(*d["params"])' "$b/info.json" > "build/$id.txt"
    if [[ " $* " == *" $id "* ]]; then
        for m in 1 2 3; do build/halves "$b" "build/$id.txt" "v/$id.$m" $m; done
    else
        build/export "$b" "build/$id.txt" "d/$id.f32" 0
    fi
    echo "$id"
done
