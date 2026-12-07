#!/usr/bin/env bash
#
# Fetches the bundled Mandarin TTS voice: Piper VITS, zh_CN xiao_ya medium, int8.
#
# sherpa-onnx runs it through the same native library as the recogniser, so no extra
# runtime is packaged. The voice is used for CJK runs; English stays on the platform
# engine. ~14 MB compressed, ~20 MB unpacked, and deliberately not in git.
#
# Override SHERPA_MODEL_HOST for a mirror, or SHERPA_TTS_RELEASE for a different release
# host; the archive name is stable.

set -euo pipefail

HOST="${SHERPA_MODEL_HOST:-https://github.com}"
RELEASE="${SHERPA_TTS_RELEASE:-${HOST}/k2-fsa/sherpa-onnx/releases/download/tts-models}"
MODEL="vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2"
INNER="vits-piper-zh_CN-xiao_ya-medium-int8"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/app/src/main/assets/model-tts-zh"
SENTINEL="${DEST}/zh_CN-xiao_ya-medium.onnx"

if [ -s "${SENTINEL}" ]; then
  echo "have ${SENTINEL##*/}"
  exit 0
fi

mkdir -p "${DEST}"
WORK="$(mktemp -d)"
trap 'rm -rf "${WORK}"' EXIT
PART="${DEST}/${MODEL}.part"

echo "fetching ${MODEL} (~14 MB, resumable)"
curl -L -C - --retry 100 --retry-delay 5 --retry-all-errors \
  -o "${PART}" "${RELEASE}/${MODEL}"

tar -xjf "${PART}" -C "${WORK}"
cp -R "${WORK}/${INNER}/." "${DEST}/"
rm -f "${PART}"

if [ ! -s "${SENTINEL}" ]; then
  echo "fetch finished but ${SENTINEL} is missing; inspect ${DEST}" >&2
  exit 1
fi

echo "Done. Model files in ${DEST}:"
ls -la "${DEST}"
