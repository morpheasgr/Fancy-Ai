#!/usr/bin/env bash
# Fetches the llama.cpp-Android checkout that engine/src/main/cpp/CMakeLists.txt expects at
# engine/src/main/cpp/src/llama.cpp-Android.
#
# The 4.82 source does not record which commit it was built with. The pin below is the
# newest commit of the author's fork before the 4.82 release (2026-12-06).
#
# Overrides (environment):
#   LLAMA_ANDROID_URL     repository (default: the original author's fork)
#   LLAMA_ANDROID_COMMIT  commit     (default: the pin below)
# If that fork disappears, mirror it and point LLAMA_ANDROID_URL at the mirror.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="${SCRIPT_DIR}/src/main/cpp/src/llama.cpp-Android"

LLAMA_ANDROID_URL="${LLAMA_ANDROID_URL:-https://github.com/Mr-J-369/llama.cpp-Android.git}"
LLAMA_ANDROID_COMMIT="${LLAMA_ANDROID_COMMIT:-01df3a1df56166fa52f9cc84e791e3b2e25de127}"

if [[ "$(git -C "$DEST" rev-parse HEAD 2>/dev/null)" == "$LLAMA_ANDROID_COMMIT" ]]; then
    echo "llama.cpp-Android ${LLAMA_ANDROID_COMMIT} already present."
    exit 0
fi

rm -rf "$DEST"
mkdir -p "$DEST"
git -C "$DEST" init -q
git -C "$DEST" remote add origin "$LLAMA_ANDROID_URL"
echo "Fetching llama.cpp-Android ${LLAMA_ANDROID_COMMIT} from ${LLAMA_ANDROID_URL}"
git -C "$DEST" fetch -q --depth 1 origin "$LLAMA_ANDROID_COMMIT"
git -C "$DEST" checkout -q FETCH_HEAD
echo "llama.cpp-Android ready at ${DEST}"
