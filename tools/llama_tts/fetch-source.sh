#!/usr/bin/env bash
# Fetches upstream llama.cpp for the on-device TTS engine (voice/src/main/cpp).
# The app's chat engine uses its own llama.cpp fork, which has no speech output;
# this checkout is only built into libfancy_tts.so and loaded by the voice process.
#
# Overrides (environment):
#   LLAMA_TTS_URL     repository (default: upstream llama.cpp)
#   LLAMA_TTS_COMMIT  commit     (default: the pin below)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="${SCRIPT_DIR}/src/llama.cpp"

LLAMA_TTS_URL="${LLAMA_TTS_URL:-https://github.com/ggml-org/llama.cpp.git}"
LLAMA_TTS_COMMIT="${LLAMA_TTS_COMMIT:-e31e6819bec09ae00af5a2a25ea3d90ba03bd36c}"

if [[ "$(git -C "$DEST" rev-parse HEAD 2>/dev/null)" == "$LLAMA_TTS_COMMIT" ]]; then
    echo "llama.cpp ${LLAMA_TTS_COMMIT} already present."
    exit 0
fi

rm -rf "$DEST"
mkdir -p "$DEST"
git -C "$DEST" init -q
git -C "$DEST" remote add origin "$LLAMA_TTS_URL"
echo "Fetching llama.cpp ${LLAMA_TTS_COMMIT} from ${LLAMA_TTS_URL}"
git -C "$DEST" fetch -q --depth 1 origin "$LLAMA_TTS_COMMIT"
git -C "$DEST" checkout -q FETCH_HEAD
echo "llama.cpp ready at ${DEST}"
