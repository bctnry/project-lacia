"""Build the wake-word dataset.

Positives are synthesised with the 47 English neural voices that Edge's speech service exposes:
four spellings of the phrase at three speaking rates. They are not recordings of the target
speaker, which is why the pipeline also accepts real recordings from the device (see README); they
exist to give the model voice diversity it cannot get from one person.

Negatives are real human speech, which matters more than its size: 8 000 one-word clips from
Mini Speech Commands and every utterance in LibriSpeech dev-clean (about five and a half hours).
The TTS negatives add the hard cases — other wake phrases, near-homophones of the name, and
ordinary sentences in the same voices used for positives.

Everything lands in a data directory outside the repository. Nothing here runs on the phone, and
nothing in this directory is required to build the app once the model is exported.
"""

from __future__ import annotations

import argparse
import asyncio
import os
import random
import re
import shutil
import subprocess
import sys
import tarfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import edge_tts

WORK = Path(os.environ.get("LACIA_WAKE_DATA", Path.home() / ".cache/lacia-wake/data"))
RAW = WORK / "raw"
TTS_POS = WORK / "tts-pos"
TTS_NEG = WORK / "tts-neg"

POSITIVE_TEXTS = [
    "Hey Lacia.",
    "Hey Lacia!",
    "Hey, Lacia.",
    "Lacia.",
    # People put a pause between the greeting and the name, and a 0.3 s pause at 16 kHz is half a
    # second of audio. These two spellings make the synthesiser actually pause, so the model sees
    # the gap instead of only the run-together phrase.
    "Hey. Lacia.",
    "Hey... Lacia.",
    # The name on its own, in the shapes a person actually says it: called out, asked, flat.
    "Lacia!",
    "Lacia?",
]
POSITIVE_RATES = ["-12%", "+0%", "+12%"]

# Phrases the detector must stay quiet for. Half of these are the mistakes a recogniser makes on
# this name ("lassy", "lasha", "lucia"); the rest are the competing assistants.
HARD_NEGATIVES = [
    "Hey.",
    "Lassy.",
    "Lasha.",
    "Lucia.",
    "Lotion.",
    "Alicia.",
    "Lisa.",
    "Asia.",
    "Late.",
    "Lace.",
    "Lacy.",
    "Latisha.",
    "Lassie.",
    "Hey Lucia.",
    "Hey Russia.",
    "Hey Siri.",
    "Okay Google.",
    "Alexa.",
    "Hey Jarvis.",
    "Hi Lassy.",
]

SENTENCE_SOURCE = Path(os.environ.get("LACIA_WAKE_TEXT", "/tmp/opencode/shakespeare.txt"))


def ffmpeg_to_wav(source: Path, target: Path) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            "ffmpeg", "-loglevel", "error", "-y",
            "-i", str(source),
            "-ac", "1", "-ar", "16000", "-sample_fmt", "s16",
            str(target),
        ],
        check=True,
    )


def english_voices() -> list[str]:
    voices = asyncio.run(edge_tts.list_voices())
    return sorted(
        voice["ShortName"]
        for voice in voices
        if voice["Locale"].startswith("en-") and "Multilingual" not in voice["ShortName"]
    )


async def synth(text: str, voice: str, rate: str, mp3: Path, semaphore: asyncio.Semaphore) -> None:
    mp3.parent.mkdir(parents=True, exist_ok=True)
    async with semaphore:
        for attempt in range(4):
            try:
                communicate = edge_tts.Communicate(text=text, voice=voice, rate=rate)
                with mp3.open("wb") as handle:
                    async for chunk in communicate.stream():
                        if chunk["type"] == "audio":
                            handle.write(chunk["data"])
                if mp3.stat().st_size > 2000:
                    return
            except Exception as error:  # noqa: BLE001 - the service is flaky, retry broadly
                if attempt == 3:
                    raise
                await asyncio.sleep(1.5 * (attempt + 1))
                print(f"retry {voice} {text!r}: {error}", file=sys.stderr)


async def build_tts(voices: list[str], sentences: list[str]) -> None:
    semaphore = asyncio.Semaphore(8)
    jobs = []

    for index, voice in enumerate(voices):
        for text_index, text in enumerate(POSITIVE_TEXTS):
            for rate_index, rate in enumerate(POSITIVE_RATES):
                name = f"v{index:02d}_t{text_index}_r{rate_index}"
                mp3 = RAW / "tts-pos" / voice / f"{name}.mp3"
                wav = TTS_POS / voice / f"{name}.wav"
                if wav.is_file():
                    continue
                jobs.append((text, voice, rate, mp3, wav))

        for text_index, text in enumerate(sentences + HARD_NEGATIVES):
            name = f"v{index:02d}_n{text_index}"
            mp3 = RAW / "tts-neg" / voice / f"{name}.mp3"
            wav = TTS_NEG / voice / f"{name}.wav"
            if wav.is_file():
                continue
            jobs.append((text, voice, "+0%", mp3, wav))

    print(f"synthesising {len(jobs)} clips across {len(voices)} voices")

    async def run(text: str, voice: str, rate: str, mp3: Path, wav: Path) -> None:
        await synth(text, voice, rate, mp3, semaphore)
        await asyncio.to_thread(ffmpeg_to_wav, mp3, wav)

    await asyncio.gather(*(run(*job) for job in jobs))


PITCH_SHIFTS = [0.8409, 0.9170, 1.0905, 1.1892]  # -3, -1.5, +1.5, +3 semitones


def pitch_variants() -> list[Path]:
    """Add pitch-shifted copies of every synthetic positive.

    Forty-two voices is not much to learn a speaker-independent word from. Shifting the pitch
    without changing the duration multiplies the number of apparent speakers cheaply, and teaches
    the network that the phrase is a pattern of sounds rather than a particular voice's register.
    """
    outputs: list[Path] = []

    # Only shift the original clips. Re-running this must not pitch-shift the shifted copies,
    # which would multiply the corpus by four on every run.
    targets = [
        (source, shift)
        for source in sorted(TTS_POS.rglob("*.wav"))
        if "-p" not in source.stem
        for shift in PITCH_SHIFTS
    ]
    pending = [
        (source, shift)
        for source, shift in targets
        if not (TTS_POS / source.parent.name / f"{source.stem}-p{shift:.4f}.wav").is_file()
    ]
    print(f"pitch variants: {len(pending)} of {len(targets)} to make")

    def make(item: tuple[Path, float]) -> None:
        source, shift = item
        target = TTS_POS / source.parent.name / f"{source.stem}-p{shift:.4f}.wav"
        subprocess.run(
            [
                "ffmpeg", "-loglevel", "error", "-y", "-i", str(source),
                "-af", f"asetrate={16000 * shift},aresample=16000,atempo={1 / shift:.6f}",
                "-ac", "1", "-ar", "16000", "-sample_fmt", "s16", str(target),
            ],
            check=True,
        )

    with ThreadPoolExecutor(max_workers=8) as pool:
        for index, _ in enumerate(pool.map(make, pending), 1):
            if index % 500 == 0:
                print(f"  pitch {index}/{len(pending)}")

    for source in sorted(TTS_POS.rglob("*.wav")):
        if "-p" in source.stem:
            outputs.append(source)
    return outputs


def convert_mini_speech_commands(limit: int | None) -> list[Path]:
    source = WORK / "mini_speech_commands"
    if not source.is_dir():
        raise SystemExit(
            f"{source} is missing. Download "
            "https://storage.googleapis.com/download.tensorflow.org/data/mini_speech_commands.zip "
            "and unzip it there."
        )
    files = sorted(source.rglob("*.wav"))
    if limit:
        random.Random(7).shuffle(files)
        files = files[:limit]
    return files


def convert_librispeech() -> list[Path]:
    root = WORK / "LibriSpeech"
    if not root.is_dir():
        print(f"no LibriSpeech at {root}; skipping", file=sys.stderr)
        return []

    targets = sorted(root.rglob("*.flac"))
    pending = [path for path in targets if not path.with_suffix(".wav").is_file()]
    print(f"converting {len(pending)} of {len(targets)} librispeech files")

    with ThreadPoolExecutor(max_workers=8) as pool:
        for index, _ in enumerate(pool.map(lambda path: ffmpeg_to_wav(path, path.with_suffix(".wav")), pending), 1):
            if index % 500 == 0:
                print(f"  librispeech {index}/{len(pending)}")

    return [path.with_suffix(".wav") for path in targets]


def sentences(count: int, seed: int = 11) -> list[str]:
    if not SENTENCE_SOURCE.is_file():
        fallback = [
            "The quick brown fox jumps over the lazy dog.",
            "Turn the lights off in the kitchen.",
            "I will be there in about ten minutes.",
            "What is the weather like tomorrow?",
            "Please remind me to call my sister.",
            "That sounds like a good idea to me.",
            "Open the window, it is warm in here.",
            "The train leaves at half past seven.",
            "Do you know where the keys are?",
            "Let us meet after lunch on Thursday.",
            "She said the meeting moved to Friday.",
            "There is a message waiting for you.",
        ]
        return [fallback[i % len(fallback)] for i in range(count)]

    text = SENTENCE_SOURCE.read_text(errors="ignore")
    candidates = [
        line.strip()
        for line in text.splitlines()
        if 15 < len(line.strip()) < 90 and re.search(r"[a-z]{3}", line)
    ]
    random.Random(seed).shuffle(candidates)
    return candidates[:count]


def write_manifest(path: Path, rows: list[tuple[Path, int, str]]) -> None:
    with path.open("w") as handle:
        for file, label, group in rows:
            handle.write(f"{file}\t{label}\t{group}\n")
    positives = sum(1 for _, label, _ in rows if label == 1)
    print(f"{path}: {len(rows)} rows ({positives} positive)")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mini-limit", type=int, default=0)
    parser.add_argument("--skip-tts", action="store_true")
    args = parser.parse_args()

    random.seed(7)
    voices = english_voices()
    print(f"{len(voices)} English voices")

    if not args.skip_tts:
        asyncio.run(build_tts(voices, sentences(24)))

    pitch_variants()

    positives: list[tuple[Path, int, str]] = []
    for wav in sorted(TTS_POS.rglob("*.wav")):
        positives.append((wav, 1, f"tts:{wav.parent.name}"))

    negatives: list[tuple[Path, int, str]] = []
    for wav in sorted(TTS_NEG.rglob("*.wav")):
        negatives.append((wav, 0, f"tts:{wav.parent.name}"))

    for wav in convert_mini_speech_commands(args.mini_limit or None):
        # Split by file rather than by word: the eight words are few, and holding one out entirely
        # would remove a thousand clips from training.
        negatives.append((wav, 0, f"msc:{wav.stem[:10]}"))

    for wav in convert_librispeech():
        negatives.append((wav, 0, f"libri:{wav.parent.parent.name}"))

    write_manifest(WORK / "positives.tsv", positives)
    write_manifest(WORK / "negatives.tsv", negatives)


if __name__ == "__main__":
    main()
