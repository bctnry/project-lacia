"""Score wav files with the exported wake-word model, exactly as the phone does.

    PYTHONPATH=~/.cache/lacia-wake/pylibs python3 score.py out/lacia-wake.onnx some.wav ...

Each file is trimmed, cut into 1 s windows 100 ms apart, and reported by its best window. That is
the same rule `TrainedHotwordDetector.scoreSegment` applies, so a file that scores 0.02 here will
not wake the phone and a file that scores 0.97 will.
"""

from __future__ import annotations

import subprocess
import sys
import tempfile
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort

import features


def load(path: Path) -> np.ndarray:
    if path.suffix.lower() != ".wav":
        return load_from(path)

    with wave.open(str(path), "rb") as handle:
        if handle.getframerate() != features.SAMPLE_RATE or handle.getnchannels() != 1:
            return load_from(path)
        raw = handle.readframes(handle.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def load_from(path: Path) -> np.ndarray:
    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as temporary:
        target = Path(temporary.name)
    subprocess.run(
        [
            "ffmpeg", "-loglevel", "error", "-y", "-i", str(path),
            "-ac", "1", "-ar", str(features.SAMPLE_RATE), "-sample_fmt", "s16", str(target),
        ],
        check=True,
    )
    try:
        return load(target)
    finally:
        target.unlink(missing_ok=True)


def score_file(session: ort.InferenceSession, wav: np.ndarray, hop: int = 1_600) -> tuple[float, int]:
    filters = features.mel_filterbank()
    best = 0.0
    windows = 0
    if len(wav) < features.WINDOW_SAMPLES:
        wav = np.pad(wav, (0, features.WINDOW_SAMPLES - len(wav)))
    for start in range(0, max(1, len(wav) - features.WINDOW_SAMPLES + 1), hop):
        clip = wav[start : start + features.WINDOW_SAMPLES]
        if len(clip) < features.WIN_LENGTH:
            continue
        # window_features returns (1, mels, frames); the model wants (batch, 1, mels, frames).
        model_input = features.window_features(clip, filters)[None, ...]
        logits = session.run(["logits"], {"mel": model_input})[0][0]
        probability = float(np.exp(logits[1]) / np.exp(logits).sum())
        best = max(best, probability)
        windows += 1
    return best, windows


def main() -> None:
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)

    session = ort.InferenceSession(sys.argv[1], providers=["CPUExecutionProvider"])
    for argument in sys.argv[2:]:
        path = Path(argument)
        wav = load(path)
        best, windows = score_file(session, wav, hop=features.HOP_LENGTH * 10)
        verdict = "wake" if best >= 0.9 else "ignore"
        print(f"{best:.4f}  {verdict:6s}  {len(wav) / features.SAMPLE_RATE:5.2f}s  "
              f"{windows:3d} windows  {path}")


if __name__ == "__main__":
    main()
