#!/usr/bin/env bash
# Fetches the stable-diffusion.cpp checkout that build.sh expects at
# tools/dit_engine/src/stable-diffusion.cpp, pinned to the commits recorded in
# image/src/main/jniLibs/arm64-v8a/dit_engine_version.txt.
#
# Overrides (environment):
#   SDCPP_URL     stable-diffusion.cpp repository (default: happyyzy fork)
#   SDCPP_COMMIT  stable-diffusion.cpp commit     (default: from dit_engine_version.txt)
#   GGML_URL      ggml repository for the submodule (default: the URL in .gitmodules)
#   GGML_COMMIT   ggml commit                     (default: from dit_engine_version.txt)
# If an upstream fork disappears, mirror it and point the *_URL variable at the mirror.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
SDCPP_DIR="${SCRIPT_DIR}/src/stable-diffusion.cpp"
VERSION_FILE="${PROJECT_ROOT}/image/src/main/jniLibs/arm64-v8a/dit_engine_version.txt"

pinned() { sed -n "s/^$1=//p" "$VERSION_FILE" | tr -d '\r'; }

# Fancy AI's own changes to stable-diffusion.cpp, applied in name order on top of the pin.
apply_patches() {
    # *.ggml.patch files change the ggml submodule and apply inside it.
    local patch dir
    for patch in "${SCRIPT_DIR}"/patches/*.patch; do
        [[ -e "$patch" ]] || continue
        dir="$SDCPP_DIR"
        [[ "$patch" == *.ggml.patch ]] && dir="${SDCPP_DIR}/ggml"
        if git -C "$dir" apply --reverse --check "$patch" 2>/dev/null; then
            echo "Already applied: $(basename "$patch")"
        else
            echo "Applying $(basename "$patch")"
            git -C "$dir" apply "$patch"
        fi
    done
}

SDCPP_URL="${SDCPP_URL:-https://github.com/happyyzy/stable-diffusion.cpp.git}"
SDCPP_COMMIT="${SDCPP_COMMIT:-$(pinned sdcpp_commit)}"
GGML_COMMIT="${GGML_COMMIT:-$(pinned ggml_commit)}"

if [[ -z "$SDCPP_COMMIT" || -z "$GGML_COMMIT" ]]; then
    echo "ERROR: could not read pinned commits from ${VERSION_FILE}." >&2
    exit 1
fi

if [[ -d "${SDCPP_DIR}/.git" ]] &&
   [[ "$(git -C "$SDCPP_DIR" rev-parse HEAD 2>/dev/null)" == "$SDCPP_COMMIT" ]] &&
   [[ "$(git -C "${SDCPP_DIR}/ggml" rev-parse HEAD 2>/dev/null)" == "$GGML_COMMIT" ]]; then
    echo "stable-diffusion.cpp ${SDCPP_COMMIT} with ggml ${GGML_COMMIT} already present."
    apply_patches
    exit 0
fi

rm -rf "$SDCPP_DIR"
mkdir -p "$SDCPP_DIR"
git -C "$SDCPP_DIR" init -q
git -C "$SDCPP_DIR" remote add origin "$SDCPP_URL"
echo "Fetching stable-diffusion.cpp ${SDCPP_COMMIT} from ${SDCPP_URL}"
git -C "$SDCPP_DIR" fetch -q --depth 1 origin "$SDCPP_COMMIT"
git -C "$SDCPP_DIR" checkout -q FETCH_HEAD

GGML_URL="${GGML_URL:-$(git -C "$SDCPP_DIR" config -f .gitmodules submodule.ggml.url)}"
GGML_DIR="${SDCPP_DIR}/ggml"
rm -rf "$GGML_DIR"
mkdir -p "$GGML_DIR"
git -C "$GGML_DIR" init -q
git -C "$GGML_DIR" remote add origin "$GGML_URL"
echo "Fetching ggml ${GGML_COMMIT} from ${GGML_URL}"
git -C "$GGML_DIR" fetch -q --depth 1 origin "$GGML_COMMIT"
git -C "$GGML_DIR" checkout -q FETCH_HEAD

apply_patches
echo "DiT engine source ready at ${SDCPP_DIR}"
