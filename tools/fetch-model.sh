#!/usr/bin/env bash
# Put the on-device model where the APK build expects it.
#
# The model is not in git: it is 520 MB of weights, it changes as a unit, and a repository
# that carries it is one nobody can clone on a hotel connection. This script is the
# reproducible way to get the exact file the build wants.
#
#   tools/fetch-model.sh              # Qwen3 0.6B Q4_K_M, the model that ships
#   tools/fetch-model.sh --from-ollama  # copy it out of a local `ollama pull qwen3:0.6b`
#
# Why this model: see LlmAdvisor.BUNDLED_MODEL_PREFERENCE, which records the five candidates
# that were measured against a real board and what each one did wrong.
set -euo pipefail

DEST_DIR="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/jniLibs/arm64-v8a"
DEST="$DEST_DIR/libgzm-model.so"
URL="https://huggingface.co/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf"

mkdir -p "$DEST_DIR"

if [ "${1:-}" = "--from-ollama" ]; then
    MANIFEST="$HOME/.ollama/models/manifests/registry.ollama.ai/library/qwen3/0.6b"
    [ -f "$MANIFEST" ] || { echo "no local qwen3:0.6b — run: ollama pull qwen3:0.6b" >&2; exit 1; }
    DIGEST=$(python3 -c "
import json,sys
for layer in json.load(open('$MANIFEST'))['layers']:
    if layer['mediaType'].endswith('.model'):
        print(layer['digest'].replace(':','-'))
        break")
    cp "$HOME/.ollama/models/blobs/$DIGEST" "$DEST"
else
    curl -L --fail --progress-bar -o "$DEST" "$URL"
fi

# The name has to start `lib` and end `.so` or the packager will not treat it as a native
# library and the installer will not extract it. Check the magic rather than the name: a
# failed download that left an HTML error page here would otherwise fail much later, inside
# llama.cpp, with a far worse message.
MAGIC=$(head -c 4 "$DEST")
[ "$MAGIC" = "GGUF" ] || { echo "not a GGUF file: $DEST" >&2; rm -f "$DEST"; exit 1; }

echo "model in place: $DEST ($(du -h "$DEST" | cut -f1))"
