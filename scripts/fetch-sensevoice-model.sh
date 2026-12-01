#!/usr/bin/env bash
#
# Fetches the SenseVoice model: one set of weights for Mandarin, English, Cantonese, Japanese
# and Korean, with per-utterance language detection.
#
# 240 MB of int8 weights. Only the int8 file is fetched; the fp32 model is 938 MB.
#
# Files are renamed to stable names so SenseVoiceTranscriber can hardcode them.

set -euo pipefail

HOST="${SHERPA_MODEL_HOST:-https://hf-mirror.com}"
REPO="csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
BASE="${HOST}/${REPO}/resolve/main"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/app/src/main/assets/model-sensevoice"

mkdir -p "${DEST}"

fetch() {
  local remote="$1" local_name="$2"
  if [ -s "${DEST}/${local_name}" ]; then
    echo "have ${local_name}"
    return
  fi
  echo "fetching ${local_name} (resumable)"
  curl -L -C - --retry 100 --retry-delay 5 --retry-all-errors \
    -o "${DEST}/${local_name}.part" "${BASE}/${remote}"
  mv "${DEST}/${local_name}.part" "${DEST}/${local_name}"
}

fetch "model.int8.onnx" "model.int8.onnx"
fetch "tokens.txt" "tokens.txt"

echo
echo "Done. Model files in ${DEST}:"
ls -la "${DEST}"
