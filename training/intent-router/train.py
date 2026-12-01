"""Train the intent router: a small network over hashed character n-grams.

One utterance in, one intent out, with a probability. The phone runs it in Kotlin — hash each
2-4 character n-gram into a bucket, add that row of the first layer, ReLU, linear, softmax — so
there is no second inference runtime to conflict with the speech recogniser, and the cost is
microseconds rather than milliseconds.

The point of the hidden layer is not decoration. On a differently-worded test set, a purely linear
model over the same features scored 0.70 and the 64-unit model scored 0.92: without it, "other"
absorbs every phrasing the linear boundary has not seen.

Run:

    PYTHONPATH=~/.cache/lacia-wake/pylibs python3 train.py

Writes `out/lacia-intents.bin`, which is copied into `app/src/main/assets/model-intents/`.
"""

from __future__ import annotations

import json
import struct
import zlib
from pathlib import Path

import numpy as np
from sklearn.metrics import classification_report
from sklearn.neural_network import MLPClassifier

BUCKETS = 1 << 14
HIDDEN = 64
NGRAM_RANGE = (2, 3, 4)
OUT = Path(__file__).parent / "out"
DATA = Path(__file__).parent / "data"

# Fixed order: the phone's labels are these strings, and the output index maps to them.
LABELS = ["time", "date", "timer", "other"]


def normalise(text: str) -> str:
    """Lowercase, punctuation to spaces, collapse whitespace. Mirrors `IntentClassifier.normalise`."""
    cleaned = "".join(char if (char.isalnum() or char == "_") else " " for char in text.lower())
    return " ".join(cleaned.split())


def vectorise(text: str) -> np.ndarray:
    padded = f"<{normalise(text)}>"
    counts = np.zeros(BUCKETS, dtype=np.float32)
    for size in NGRAM_RANGE:
        for start in range(len(padded) - size + 1):
            gram = padded[start : start + size]
            counts[zlib.crc32(gram.encode("utf-8")) % BUCKETS] += 1.0
    norm = np.linalg.norm(counts)
    return counts / norm if norm > 0 else counts


def load(path: Path) -> tuple[np.ndarray, np.ndarray, list[str]]:
    payload = json.loads(path.read_text())
    samples, labels, texts = [], [], []
    for key, utterances in payload.items():
        intent = key.split(":", 1)[1]
        for utterance in utterances:
            samples.append(vectorise(utterance))
            labels.append(LABELS.index(intent))
            texts.append(utterance)
    return np.stack(samples), np.array(labels), texts


def export(model: MLPClassifier, path: Path) -> None:
    """int8 first layer, float32 rest. One byte per weight keeps the asset near 1 MB."""
    first = model.coefs_[0]
    scale = float(np.abs(first).max() / 127.0) or 1.0
    quantised = np.clip(np.round(first / scale), -127, 127).astype(np.int8)

    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("wb") as handle:
        handle.write(b"LACIAR01")
        handle.write(struct.pack("<iii", BUCKETS, HIDDEN, len(LABELS)))
        handle.write(struct.pack("<f", scale))
        handle.write(quantised.astype("<i1").tobytes())
        handle.write(model.intercepts_[0].astype("<f4").tobytes())
        handle.write(model.coefs_[1].astype("<f4").tobytes())
        handle.write(model.intercepts_[1].astype("<f4").tobytes())
        for label in LABELS:
            encoded = label.encode("utf-8")
            handle.write(struct.pack("<i", len(encoded)))
            handle.write(encoded)
    print(f"wrote {path} ({path.stat().st_size / 1024:.0f} KB)")


def quantised_scores(model: MLPClassifier, samples: np.ndarray) -> np.ndarray:
    """The forward pass the phone will run, so the report reflects the shipped model."""
    first = model.coefs_[0]
    scale = float(np.abs(first).max() / 127.0) or 1.0
    quantised = np.clip(np.round(first / scale), -127, 127).astype(np.float32) * scale
    hidden = np.maximum(samples @ quantised + model.intercepts_[0], 0.0)
    return hidden @ model.coefs_[1] + model.intercepts_[1]


def write_parity(model: MLPClassifier, path: Path) -> None:
    """A handful of sentences with the scores the phone must reproduce.

    Hashing, n-gram boundaries and normalisation are three places where the Python and Kotlin
    implementations could disagree while both look correct. This fixture pins them down.
    """
    texts = [
        "what time is it",
        "what's the date today",
        "set a timer for five minutes",
        "play some music",
        "现在几点了",
    ]
    dense = np.stack([vectorise(text) for text in texts])
    scores = quantised_scores(model, dense)
    scores -= scores.max(axis=1, keepdims=True)
    probabilities = np.exp(scores)
    probabilities /= probabilities.sum(axis=1, keepdims=True)
    path.write_text(json.dumps([
        {"text": text, "scores": [round(float(value), 6) for value in row]}
        for text, row in zip(texts, probabilities)
    ], ensure_ascii=False, indent=1))
    print(f"wrote {path}")


def main() -> None:
    train_x, train_y, _ = load(DATA / "paraphrases.json")
    test_x, test_y, test_texts = load(DATA / "hard.json")

    model = MLPClassifier(
        hidden_layer_sizes=(HIDDEN,),
        alpha=1e-3,
        max_iter=800,
        random_state=0,
    ).fit(train_x, train_y)

    print("held-out, differently worded:")
    print(classification_report(test_y, quantised_scores(model, test_x).argmax(axis=1),
                                target_names=LABELS, digits=3))

    misses = [
        (text, LABELS[truth], LABELS[pred])
        for text, truth, pred in zip(test_texts, test_y, quantised_scores(model, test_x).argmax(axis=1))
        if truth != pred
    ]
    for text, truth, pred in misses:
        print(f"  missed: {text!r} truth={truth} pred={pred}")

    # Ship a model trained on everything; the numbers above are the honest estimate of how it
    # behaves on sentences it has not seen.
    all_x = np.concatenate([train_x, test_x])
    all_y = np.concatenate([train_y, test_y])
    final = MLPClassifier(hidden_layer_sizes=(HIDDEN,), alpha=1e-3, max_iter=800, random_state=0).fit(all_x, all_y)
    export(final, OUT / "lacia-intents.bin")
    write_parity(final, OUT / "parity.json")


if __name__ == "__main__":
    main()
