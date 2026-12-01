#!/usr/bin/env bash
#
# Fetches the speaker embedding model: CAM++ trained on English VoxCeleb (3D-Speaker).
#
# 30 MB, one file. It answers "who does this sound like", which is the question the wake word
# cannot answer; the app uses it to refuse commands from a voice other than the enrolled one.
#
# The release tag really is spelled "recongition" upstream.

set -euo pipefail

HOST="${SHERPA_MODEL_HOST:-https://github.com}"
RELEASE="${SHERPA_RELEASE:-https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models}"
MODEL="3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/app/src/main/assets/model-speaker"

mkdir -p "${DEST}"

# GitHub serves release assets at a few KB/s on some networks, so the download resumes rather than
# restarting; the same reasoning as the speech model script.
if [ -s "${DEST}/campplus.onnx" ]; then
  echo "have campplus.onnx"
else
  echo "fetching campplus.onnx (resumable)"
  curl -L -C - --retry 100 --retry-delay 5 --retry-all-errors \
    -o "${DEST}/campplus.onnx.part" "${RELEASE}/${MODEL}"
  mv "${DEST}/campplus.onnx.part" "${DEST}/campplus.onnx"
fi

echo
echo "Done. Model files in ${DEST}:"
ls -la "${DEST}"
