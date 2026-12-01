#!/usr/bin/env bash
#
# Fetches the bilingual Mandarin + English sherpa-onnx model.
#
# It does not come from alphacephei or GitHub because neither is usable on every network here.
# hf-mirror.com is a mirror of Hugging Face; if you would rather use the origin, swap HOST for
# https://huggingface.co after checking it resolves for you.
#
# Total download is about 200 MB of int8 weights, which is the smallest bilingual zh-en
# streaming model this project knows of. Only the int8 variants are fetched: the fp32 encoder is
# another 330 MB and does not run better on a phone.
#
# Files are renamed to stable names so SherpaTranscriber can hardcode them.

set -euo pipefail

HOST="${SHERPA_MODEL_HOST:-https://hf-mirror.com}"
REPO="csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
BASE="${HOST}/${REPO}/resolve/main"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/app/src/main/assets/model-zh-en"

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

fetch "encoder-epoch-99-avg-1.int8.onnx" "encoder.int8.onnx"
# fp32 decoder on purpose: it is 0.8 MB larger than the int8 one and quantisation costs the
# decoder more than the encoder.
fetch "decoder-epoch-99-avg-1.onnx" "decoder.onnx"
fetch "joiner-epoch-99-avg-1.int8.onnx" "joiner.int8.onnx"
fetch "tokens.txt" "tokens.txt"

echo
echo "Done. Model files in ${DEST}:"
ls -la "${DEST}"
