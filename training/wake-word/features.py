"""Log-mel features shared by training and the on-device extractor.

The device implementation (Kotlin, `core/wake/LogMel.kt`) must reproduce this exactly. Every
constant here is therefore also a constant there, and both are checked against the same wav in the
on-device probe.

Deliberate choices:

- 400-sample window with a 160-sample hop: 25 ms and 10 ms at 16 kHz, the usual speech features.
- A 512-point transform (zero padded). Small enough for a phone, large enough to resolve the
  harmonics that separate "lacia" from "lucia".
- HTK mel scale and triangular filters from 20 Hz to 7600 Hz.
- Log, then per-window mean/variance normalisation. Normalising per window is what makes the
  detector survive a quiet room and a loud one with the same weights; the microphone gain stops
  mattering.
"""

from __future__ import annotations

import numpy as np

SAMPLE_RATE = 16_000
N_FFT = 512
WIN_LENGTH = 400
HOP_LENGTH = 160
N_MELS = 40
FMIN = 20.0
FMAX = 7_600.0
WINDOW_FRAMES = 98  # 1.0 s of audio: 1 + (16000 - 400) // 160
WINDOW_SAMPLES = 16_000
LOG_EPSILON = 1e-6


def _hz_to_mel(hz: np.ndarray | float) -> np.ndarray:
    return 2595.0 * np.log10(1.0 + np.asarray(hz, dtype=np.float64) / 700.0)


def _mel_to_hz(mel: np.ndarray | float) -> np.ndarray:
    return 700.0 * (10.0 ** (np.asarray(mel, dtype=np.float64) / 2595.0) - 1.0)


def mel_filterbank(
    sample_rate: int = SAMPLE_RATE,
    n_fft: int = N_FFT,
    n_mels: int = N_MELS,
    fmin: float = FMIN,
    fmax: float = FMAX,
) -> np.ndarray:
    """Triangular filters, shape (n_mels, n_fft // 2 + 1), row-major as the device expects."""
    mel_points = np.linspace(_hz_to_mel(fmin), _hz_to_mel(fmax), n_mels + 2)
    hz_points = _mel_to_hz(mel_points)
    bins = np.floor((n_fft + 1) * hz_points / sample_rate).astype(int)
    bins = np.clip(bins, 0, n_fft // 2)

    filters = np.zeros((n_mels, n_fft // 2 + 1), dtype=np.float64)
    for m in range(n_mels):
        left, centre, right = bins[m], bins[m + 1], bins[m + 2]
        if centre == left:
            centre = min(centre + 1, n_fft // 2)
        if right == centre:
            right = min(right + 1, n_fft // 2)
        for k in range(left, centre):
            filters[m, k] = (k - left) / max(centre - left, 1)
        for k in range(centre, right):
            filters[m, k] = (right - k) / max(right - centre, 1)
    return filters.astype(np.float32)


def hann_window(length: int = WIN_LENGTH) -> np.ndarray:
    n = np.arange(length, dtype=np.float64)
    return (0.5 - 0.5 * np.cos(2.0 * np.pi * n / length)).astype(np.float32)


def log_mel(wav: np.ndarray, filters: np.ndarray | None = None) -> np.ndarray:
    """(T, N_MELS) log-mel, already normalised over the whole clip."""
    if wav.ndim != 1:
        raise ValueError(f"expected mono audio, got shape {wav.shape}")
    if filters is None:
        filters = mel_filterbank()

    if wav.shape[0] < WIN_LENGTH:
        wav = np.pad(wav, (0, WIN_LENGTH - wav.shape[0]))

    frame_count = 1 + (wav.shape[0] - WIN_LENGTH) // HOP_LENGTH
    index = np.arange(WIN_LENGTH)[None, :] + HOP_LENGTH * np.arange(frame_count)[:, None]
    frames = wav[index] * hann_window()[None, :]

    spectrum = np.fft.rfft(frames, n=N_FFT, axis=1)
    power = (spectrum.real**2 + spectrum.imag**2).astype(np.float32)
    mel = power @ filters.T
    return np.log(mel + LOG_EPSILON)


def normalise(features: np.ndarray) -> np.ndarray:
    mean = features.mean()
    std = features.std()
    return (features - mean) / (std + 1e-5)


def window_features(wav: np.ndarray, filters: np.ndarray | None = None) -> np.ndarray:
    """Exactly one model input: (1, N_MELS, WINDOW_FRAMES), normalised.

    """
    if wav.shape[0] > WINDOW_SAMPLES:
        wav = wav[:WINDOW_SAMPLES]
    features = log_mel(wav, filters)
    if features.shape[0] < WINDOW_FRAMES:
        features = np.pad(features, ((0, WINDOW_FRAMES - features.shape[0]), (0, 0)))
    else:
        features = features[:WINDOW_FRAMES]
    features = normalise(features)
    return features.T[None, :, :].astype(np.float32)
