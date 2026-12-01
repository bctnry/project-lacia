#!/usr/bin/env bash
#
# Fetches the Vosk English model into app/src/main/assets/model-en.
#
# The model is 40 MB and is deliberately not in git. Run this once per checkout.
#
# If alphacephei.com is slow or unreachable from your network, download the same zip on another
# machine and unpack it to app/src/main/assets/model-en. Any Vosk model directory works; the
# folder name is what LaciaApplication refers to.

set -euo pipefail

MODEL_NAME="vosk-model-small-en-us-0.15"
URL="https://alphacephei.com/vosk/models/${MODEL_NAME}.zip"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${REPO_ROOT}/app/src/main/assets/model-en"

if [ -d "${DEST}" ] && [ -f "${DEST}/.unpacked" ]; then
  echo "Model already present at ${DEST}"
  exit 0
fi

TMPDIR_PATH="$(mktemp -d)"
trap 'rm -rf "${TMPDIR_PATH}"' EXIT

echo "Downloading ${URL}"
echo "(40 MB; on a slow link this takes a while)"
curl -L --retry 10 --retry-all-errors --retry-delay 5 -o "${TMPDIR_PATH}/model.zip" "${URL}"

echo "Unpacking"
unzip -q "${TMPDIR_PATH}/model.zip" -d "${TMPDIR_PATH}"

mkdir -p "$(dirname "${DEST}")"
rm -rf "${DEST}"
mv "${TMPDIR_PATH}/${MODEL_NAME}" "${DEST}"
echo "${MODEL_NAME}" > "${DEST}/.unpacked"

echo "Done: ${DEST}"
