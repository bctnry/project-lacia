"""Train the wake-word model and export it for the phone.

The model is a small convolutional network over 1.0 s of log-mel features, 40 bands. It answers one
question: is this second of audio the wake phrase? Everything else — the always-on gate, the
windowed search, the refractory period — happens on the device.

Training data comes from `prepare_data.py`. Positives are synthetic voices plus any recordings the
user has contributed; negatives are real human speech, including the near-homophones of the name
that a recogniser confuses it with.

Run with:

    PYTHONPATH=~/.cache/lacia-wake/pylibs python3 train.py

The exported model is written to `out/lacia-wake.onnx`; copy it into
`app/src/main/assets/model-wake/` to ship it.
"""

from __future__ import annotations

import argparse
import random
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset, WeightedRandomSampler

WORK = Path.home() / ".cache/lacia-wake/data"
OUT = Path(__file__).parent / "out"
SAMPLE_RATE = 16_000
CLIP_SAMPLES = 16_000
WINDOW_FRAMES = 98
N_MELS = 40
LOG_EPSILON = 1e-6

import features  # noqa: E402 - local module, imported after the constants for readability


def read_wav(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as handle:
        if handle.getframerate() != SAMPLE_RATE or handle.getnchannels() != 1:
            raise ValueError(f"{path} is {handle.getframerate()} Hz / {handle.getnchannels()} ch")
        raw = handle.readframes(handle.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def trim_silence(wav: np.ndarray, threshold: float = 0.01, pad: int = 800) -> np.ndarray:
    loud = np.flatnonzero(np.abs(wav) > threshold)
    if loud.size == 0:
        return wav
    return wav[max(0, loud[0] - pad) : min(len(wav), loud[-1] + pad)]


@dataclass
class Sample:
    path: Path
    label: int
    group: str


def load_manifest(path: Path) -> list[Sample]:
    samples = []
    with path.open() as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            file, label, group = line.split("\t")
            samples.append(Sample(Path(file), int(label), group))
    return samples


def split_by_group(items: list[Sample], holdout_share: float, seed: int) -> tuple[list[Sample], list[Sample]]:
    groups = sorted({item.group for item in items})
    random.Random(seed).shuffle(groups)
    holdout = set(groups[: max(1, int(len(groups) * holdout_share))])
    return (
        [item for item in items if item.group not in holdout],
        [item for item in items if item.group in holdout],
    )


class WakeDataset(Dataset):
    """One training example: exactly one second of audio, labelled phrase or not.

    Positives stay centred with a small random shift, because on the device the phrase arrives
    near the start of a voice-activity segment. Negatives are random crops from whatever speech the
    file contains, so the phrase's sounds also appear scattered through ordinary sentences.
    """

    def __init__(self, samples: list[Sample], training: bool, seed: int = 0) -> None:
        self.samples = samples
        self.training = training
        self.rng = random.Random(seed)

    def __len__(self) -> int:
        return len(self.samples)

    def __getitem__(self, index: int) -> tuple[torch.Tensor, torch.Tensor]:
        sample = self.samples[index]
        wav = read_wav(sample.path)

        if sample.label == 1:
            wav = trim_silence(wav)
            if len(wav) > CLIP_SAMPLES:
                start = (len(wav) - CLIP_SAMPLES) // 2
                wav = wav[start : start + CLIP_SAMPLES]
            else:
                # The phrase may sit anywhere in the window: on the device every 1 s slice of a
                # voice-activity segment is scored, not a centred crop. Training on centred clips
                # only would make the answer depend on a position the phone never guarantees.
                room = CLIP_SAMPLES - len(wav)
                left = self.rng.randint(0, room) if self.training else room // 2
                wav = np.pad(wav, (left, room - left))
        else:
            if len(wav) <= CLIP_SAMPLES:
                wav = np.pad(wav, (0, CLIP_SAMPLES - len(wav)))
            else:
                start = self.rng.randint(0, len(wav) - CLIP_SAMPLES)
                wav = wav[start : start + CLIP_SAMPLES]

        return torch.from_numpy(np.ascontiguousarray(wav)), torch.tensor(sample.label, dtype=torch.float32)


def augment(
    wav: torch.Tensor,
    labels: torch.Tensor,
    babble: torch.Tensor,
    device: torch.device,
) -> tuple[torch.Tensor, torch.Tensor]:
    """Waveform augmentation, per batch.

    Gain is always randomised: the same phrase is whispered at night and spoken over a fan. Noise
    and babble keep the model from keying on the studio silence of synthetic speech, and the
    smoothing imitates a phone call or a muffled room.
    """
    batch = wav.to(device)
    generator = torch.Generator(device=device).manual_seed(random.randint(0, 2**31 - 1))
    rows = batch.shape[0]

    gain = 10 ** (torch.empty(rows, 1, device=device).uniform_(-24, 0, generator=generator) / 20)
    batch = batch * gain

    # Speaking rate, applied to the whole batch. A per-sample rate would need a padded resample;
    # one factor per batch is enough to stop the model depending on exact timing.
    rate = float(torch.empty(1, device=device).uniform_(0.9, 1.1, generator=generator))
    if abs(rate - 1.0) > 0.01:
        stretched = F.interpolate(batch.unsqueeze(1), size=int(CLIP_SAMPLES * rate), mode="linear", align_corners=False)
        batch = F.interpolate(stretched, size=CLIP_SAMPLES, mode="linear", align_corners=False).squeeze(1)

    def mix_in(source: torch.Tensor, share: float, snr_db: torch.Tensor) -> torch.Tensor:
        rms = batch.pow(2).mean(dim=1, keepdim=True).sqrt() + 1e-6
        scale = rms / (10 ** (snr_db / 20.0))
        chosen = (torch.rand(rows, 1, device=device, generator=generator) < share).float()
        return batch + chosen * source * scale

    noise = torch.randn_like(batch)
    snr = torch.empty(rows, 1, device=device).uniform_(5, 25, generator=generator)
    batch = mix_in(noise, 0.6, snr)

    babble_index = torch.randint(0, babble.shape[0], (rows,), device=device, generator=generator)
    babble_snr = torch.empty(rows, 1, device=device).uniform_(8, 20, generator=generator)
    batch = mix_in(babble[babble_index], 0.35, babble_snr)

    # A room, cheaply: two delayed copies of the signal stand in for the first reflections. At the
    # distance of a phone in a car mount, the direct path is quieter than the reflections, and a
    # model trained only on close speech loses confidence exactly there.
    for _ in range(2):
        delay = torch.randint(160, 960, (rows, 1), device=device, generator=generator)
        echo_gain = torch.empty(rows, 1, device=device).uniform_(0.2, 0.6, generator=generator)
        positions = torch.arange(batch.shape[1], device=device).unsqueeze(0) - delay
        echoed = torch.gather(batch, 1, positions.clamp(min=0))
        echoed = torch.where(positions >= 0, echoed, torch.zeros_like(echoed))
        batch = batch + echo_gain * echoed

    smooth = torch.rand(rows, 1, device=device, generator=generator) < 0.4
    if smooth.any():
        width = torch.where(
            torch.rand(rows, 1, device=device, generator=generator) < 0.5,
            torch.full((rows, 1), 5.0, device=device),
            torch.full((rows, 1), 11.0, device=device),
        )
        filtered = batch
        for taps in (5, 11):
            kernel = torch.ones(1, 1, taps, device=device) / taps
            candidate = F.conv1d(batch.unsqueeze(1), kernel, padding=taps // 2).squeeze(1)
            filtered = torch.where((smooth & (width == taps)), candidate, filtered)
        batch = filtered

    return torch.clamp(batch, -1.0, 1.0), labels.to(device)


def log_mel_batch(wav: torch.Tensor, filters: torch.Tensor) -> torch.Tensor:
    """Batched mirror of `features.log_mel`; the device computes the same numbers in Kotlin."""
    frames = wav.unfold(1, features.WIN_LENGTH, features.HOP_LENGTH)
    # periodic=True is 0.5 - 0.5 cos(2*pi*n/N), the same window `features.hann_window` builds.
    window = torch.hann_window(features.WIN_LENGTH, periodic=True, device=wav.device)
    frames = frames * window
    spectrum = torch.fft.rfft(frames, n=features.N_FFT)
    power = spectrum.real**2 + spectrum.imag**2
    mel = power @ filters.T
    return torch.log(mel + LOG_EPSILON)


class WakeNet(nn.Module):
    """Depthwise-separable stack, about 30 000 parameters, a few MFLOPs per window."""

    def __init__(self, channels: int = 32) -> None:
        super().__init__()

        def block(in_ch: int, out_ch: int, stride: int) -> nn.Sequential:
            return nn.Sequential(
                nn.Conv2d(in_ch, in_ch, 3, stride=stride, padding=1, groups=in_ch, bias=False),
                nn.BatchNorm2d(in_ch),
                nn.ReLU(inplace=True),
                nn.Conv2d(in_ch, out_ch, 1, bias=False),
                nn.BatchNorm2d(out_ch),
                nn.ReLU(inplace=True),
            )

        self.stem = nn.Sequential(
            nn.Conv2d(1, channels, 3, stride=2, padding=1, bias=False),
            nn.BatchNorm2d(channels),
            nn.ReLU(inplace=True),
        )
        self.blocks = nn.Sequential(
            block(channels, channels, 2),
            block(channels, channels, 2),
            block(channels, channels, 2),
        )
        self.head = nn.Linear(channels, 2)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.blocks(self.stem(x))
        return self.head(x.mean(dim=(2, 3)))


def spec_augment(mel: torch.Tensor, generator: torch.Generator) -> torch.Tensor:
    """Mask a few frequency bands and time spans.

    With 42 training voices the network can memorise the timbre of each one. Masking forces it to
    read the whole phrase instead of a favourite harmonic, which is the cheapest generalisation fix
    available at this data size.
    """
    output = mel.clone()
    rows, _, bands, frames = output.shape

    for row in range(rows):
        for _ in range(2):
            width = int(torch.randint(1, 7, (1,), generator=generator).item())
            start = int(torch.randint(0, bands - width, (1,), generator=generator).item())
            output[row, 0, start:start + width, :] = 0.0
        for _ in range(2):
            width = int(torch.randint(1, 13, (1,), generator=generator).item())
            start = int(torch.randint(0, frames - width, (1,), generator=generator).item())
            output[row, 0, :, start:start + width] = 0.0
    return output


def normalise_batch(mel: torch.Tensor) -> torch.Tensor:
    # Population standard deviation, matching numpy's default and the device implementation.
    mean = mel.mean(dim=(1, 2), keepdim=True)
    std = mel.std(dim=(1, 2), keepdim=True, correction=0)
    return (mel - mean) / (std + 1e-5)


def collate(batch: list[tuple[torch.Tensor, torch.Tensor]]) -> tuple[torch.Tensor, torch.Tensor]:
    return torch.stack([item[0] for item in batch]), torch.stack([item[1] for item in batch])


def window_scores(
    model: nn.Module,
    wav: np.ndarray,
    filters: torch.Tensor,
    device: torch.device,
) -> list[float]:
    """Slide the device's 1 s window with a 100 ms hop and return each window's probability.

    Short clips are padded to one window plus one hop, because the phone pads a voice-activity
    segment the same way and the two-window rule would otherwise be unsatisfiable on "lacia" spoken
    alone.
    """
    minimum = CLIP_SAMPLES + features.HOP_LENGTH * 10
    if len(wav) < minimum:
        wav = np.pad(wav, (0, minimum - len(wav)))

    clips = []
    for start in range(0, max(1, len(wav) - CLIP_SAMPLES + 1), features.HOP_LENGTH * 10):
        clip = wav[start : start + CLIP_SAMPLES]
        if len(clip) < CLIP_SAMPLES:
            clip = np.pad(clip, (0, CLIP_SAMPLES - len(clip)))
        clips.append(clip)

    batch = torch.from_numpy(np.stack(clips)).to(device)
    with torch.no_grad():
        # (N, time, mels) -> (N, 1, mels, time), the same layout as LogMel.window on the phone.
        mel = normalise_batch(log_mel_batch(batch, filters)).transpose(1, 2).unsqueeze(1)
        return torch.softmax(model(mel), dim=1)[:, 1].tolist()


def evaluate(
    model: nn.Module,
    samples: list[Sample],
    filters: torch.Tensor,
    device: torch.device,
    thresholds: list[float],
) -> dict[float, dict[str, float]]:
    """Score every clip by its windows, under two decision rules.

    `max` is what the first version of the detector did: any window over the threshold wakes the
    phone. `two` asks for two windows, which a real phrase produces easily — it lasts longer than
    200 ms — and a random spike in ordinary speech does not. The second rule is the cheaper of the
    two ways to cut false accepts, and it costs nothing on the phone.
    """
    model.eval()
    scored: list[tuple[list[float], int, float]] = []
    for sample in samples:
        wav = trim_silence(read_wav(sample.path))
        scored.append((window_scores(model, wav, filters, device), sample.label, len(wav) / SAMPLE_RATE / 3600))

    positives = sum(1 for _, label, _ in scored if label == 1) or 1
    hours = sum(hours for _, label, hours in scored if label == 0) or 1e-9

    report: dict[float, dict[str, float]] = {}
    for threshold in thresholds:
        report[threshold] = {
            "recall_max": sum(1 for scores, label, _ in scored if label == 1 and any(v >= threshold for v in scores)) / positives,
            "recall_two": sum(1 for scores, label, _ in scored if label == 1 and sum(v >= threshold for v in scores) >= 2) / positives,
            "max_per_hour": sum(1 for scores, label, _ in scored if label == 0 and any(v >= threshold for v in scores)) / hours,
            "two_per_hour": sum(1 for scores, label, _ in scored if label == 0 and sum(v >= threshold for v in scores) >= 2) / hours,
        }
    return report


def mine_hard_negatives(
    model: nn.Module,
    samples: list[Sample],
    filters: torch.Tensor,
    device: torch.device,
    scan: int,
    threshold: float,
) -> list[Sample]:
    """Find training speech the current model already finds tempting.

    A false accept is not a random error: specific stretches of ordinary speech look like the
    phrase to this network. Training again with those stretches, repeated, moves the boundary where
    it actually needs to be, which a uniform diet of easy negatives never does.
    """
    model.eval()
    shuffled = list(samples)
    random.Random(11).shuffle(shuffled)

    kept: list[Sample] = []
    for index, sample in enumerate(shuffled[:scan], 1):
        wav = trim_silence(read_wav(sample.path))
        if max(window_scores(model, wav, filters, device)) >= threshold:
            kept.append(sample)
        if index % 500 == 0:
            print(f"  mined {index}/{min(scan, len(shuffled))}: {len(kept)} near misses")
    return kept


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--epochs", type=int, default=50)
    parser.add_argument("--batch", type=int, default=128)
    parser.add_argument("--user-dir", type=Path, default=None, help="extra recordings of the phrase")
    parser.add_argument("--user-repeat", type=int, default=1, help="how often each user recording is drawn per epoch")
    parser.add_argument("--boost-bare", action="store_true", help="duplicate recordings of the name on its own")
    parser.add_argument("--mine-hard", action="store_true", help="add near-miss training negatives")
    parser.add_argument("--mine-scan", type=int, default=2500, help="how many training negatives to score while mining")
    parser.add_argument("--mine-threshold", type=float, default=0.45)
    parser.add_argument("--hard-repeat", type=int, default=5)
    parser.add_argument("--seed", type=int, default=3)
    parser.add_argument("--checkpoint", type=Path, default=None, help="start from these weights")
    parser.add_argument("--eval-only", action="store_true", help="skip training, just score and export")
    parser.add_argument("--lr", type=float, default=3e-3)
    args = parser.parse_args()

    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"device {device}")

    positives = load_manifest(WORK / "positives.tsv")
    negatives = load_manifest(WORK / "negatives.tsv")

    validation_user: list[Sample] = []
    if args.user_dir and args.user_dir.is_dir():
        user_audio = sorted(args.user_dir.glob("*.wav"))
        print(f"{len(user_audio)} user recordings")
        # Every fourth recording is held out, so the user's own voice appears in validation.
        trained = [Sample(path, 1, "user") for index, path in enumerate(user_audio) if index % 4 != 3]
        validation_user = [Sample(path, 1, "user") for index, path in enumerate(user_audio) if index % 4 == 3]
        # A dozen recordings cannot compete with thousands of synthetic clips on equal footing.
        # Repeating them is what makes the model move towards this speaker instead of averaging
        # the user away; the augmentation applied to every draw keeps the repeats from becoming
        # eight memorised waveforms.
        positives += trained * max(1, args.user_repeat)

    train_pos, val_pos = split_by_group(positives, 0.2, seed=5)

    # LibriSpeech is the only negative set long enough to measure false accepts per hour with any
    # confidence, so half of its speakers are held out; the shorter synthetic and one-word sets
    # give up 15% of their groups.
    libri = [sample for sample in negatives if sample.group.startswith("libri:")]
    other = [sample for sample in negatives if not sample.group.startswith("libri:")]
    train_libri, val_libri = split_by_group(libri, 0.5, seed=6)
    train_other, val_other = split_by_group(other, 0.15, seed=7)
    train_neg = train_libri + train_other
    val_neg = val_libri + val_other

    random.Random(args.seed).shuffle(train_neg)
    train_neg = train_neg[:14_000]

    if args.boost_bare:
        bare = [sample for sample in train_pos if any(tag in sample.path.name for tag in ("_t3_", "_t6_", "_t7_"))]
        train_pos = train_pos + bare
        print(f"boosted {len(bare)} positives of the name on its own")

    print(f"train {len(train_pos)} positive / {len(train_neg)} negative")
    print(f"validate {len(val_pos)} positive / {len(val_neg)} negative")

    filters = torch.from_numpy(features.mel_filterbank()).to(device)
    model = WakeNet().to(device)
    print(f"{sum(p.numel() for p in model.parameters())} parameters")

    if args.checkpoint:
        model.load_state_dict(torch.load(args.checkpoint, map_location=device))
        print(f"loaded {args.checkpoint}")

    if args.mine_hard:
        mined = mine_hard_negatives(model, train_neg, filters, device, args.mine_scan, args.mine_threshold)
        print(f"mining kept {len(mined)} near misses, repeated {args.hard_repeat}x")
        train_neg = train_neg + mined * args.hard_repeat

    train_ds = WakeDataset(train_pos + train_neg, training=True, seed=args.seed)

    # The negatives outnumber the positives by nearly thirty to one. Left alone, the network would
    # learn that answering "not the phrase" is almost always right. Sampling with replacement puts
    # one positive in three, so every batch has something to learn from on both sides.
    positive_share = 0.3
    counts = {1: len(train_pos), 0: len(train_neg)}
    weights = [
        positive_share / counts[sample.label] if sample.label == 1
        else (1 - positive_share) / counts[0]
        for sample in train_ds.samples
    ]
    sampler = WeightedRandomSampler(weights, num_samples=len(train_ds), replacement=True)

    loader = DataLoader(
        train_ds,
        batch_size=args.batch,
        sampler=sampler,
        num_workers=6,
        collate_fn=collate,
        drop_last=True,
        persistent_workers=True,
    )

    if not args.eval_only:
        optimiser = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-2)
        total_steps = max(1, len(loader)) * args.epochs
        scheduler = torch.optim.lr_scheduler.OneCycleLR(
            optimiser, max_lr=args.lr, total_steps=total_steps, pct_start=0.15
        )
        criterion = nn.CrossEntropyLoss(label_smoothing=0.05)

        # Fixed pool of real speech for babble mixing, drawn from training negatives so validation
        # stays clean.
        babble_rows = min(64, len(train_neg))
        babble = torch.zeros(babble_rows, CLIP_SAMPLES)
        for index in range(babble_rows):
            clip = read_wav(train_neg[index].path)
            if len(clip) > CLIP_SAMPLES:
                start = random.randint(0, len(clip) - CLIP_SAMPLES)
                clip = clip[start : start + CLIP_SAMPLES]
            else:
                clip = np.pad(clip, (0, CLIP_SAMPLES - len(clip)))
            babble[index] = torch.from_numpy(clip)
        babble = babble.to(device)

        for epoch in range(args.epochs):
            model.train()
            running = 0.0
            correct = 0
            seen = 0

            for wavs, labels in loader:
                wavs, labels = augment(wavs, labels, babble, device)
                mel = normalise_batch(log_mel_batch(wavs, filters)).transpose(1, 2).unsqueeze(1)
                mel = spec_augment(mel, torch.Generator().manual_seed(random.randint(0, 2**31 - 1)))
                logits = model(mel)
                loss = criterion(logits, labels.long())

                optimiser.zero_grad(set_to_none=True)
                loss.backward()
                torch.nn.utils.clip_grad_norm_(model.parameters(), 5.0)
                optimiser.step()
                scheduler.step()

                running += loss.item() * labels.shape[0]
                correct += (logits.argmax(dim=1) == labels.long()).sum().item()
                seen += labels.shape[0]

            print(f"epoch {epoch + 1:02d} loss {running / seen:.4f} acc {correct / seen:.4f}")

        OUT.mkdir(parents=True, exist_ok=True)
        torch.save(model.state_dict(), OUT / "lacia-wake.pt")
        print(f"saved {OUT / 'lacia-wake.pt'}")

    thresholds = [0.5, 0.8, 0.9, 0.95, 0.98, 0.99]
    groups = {
        "held-out voices": val_pos,
        "held-out hard negatives (tts)": [s for s in val_neg if s.group.startswith("tts:")],
        "held-out real speech": [s for s in val_neg if not s.group.startswith("tts:")],
    }
    if validation_user:
        groups["user recordings (held out)"] = validation_user

    for name, samples in groups.items():
        if not samples:
            continue
        report = evaluate(model, samples, filters, device, thresholds)
        print(f"\n{name}: {len(samples)} clips")
        for threshold, row in report.items():
            print(
                f"  p>={threshold:.2f}  max: recall {row['recall_max']:.3f}, "
                f"{row['max_per_hour']:.2f} false/h   two windows: recall {row['recall_two']:.3f}, "
                f"{row['two_per_hour']:.2f} false/h"
            )

    OUT.mkdir(parents=True, exist_ok=True)
    model.eval()
    example = torch.zeros(1, 1, N_MELS, WINDOW_FRAMES, device=device)
    torch.onnx.export(
        model,
        example,
        OUT / "lacia-wake.onnx",
        input_names=["mel"],
        output_names=["logits"],
        opset_version=17,
    )
    print(f"\nexported {OUT / 'lacia-wake.onnx'}")

    export_weights(model, OUT / "lacia-wake.bin")
    write_device_fixture(model, device)
    verify_export(model, filters)


def export_weights(model: nn.Module, path: Path) -> None:
    """Write the phone's copy of the network.

    Batch normalisation is folded into the preceding convolution here rather than at runtime: the
    phone then needs one loop per layer instead of two, and the file carries no training-only
    statistics. Layout, in order, is

        stem conv, stem bias,
        (depthwise conv, depthwise bias, pointwise conv, pointwise bias) x3,
        head weight, head bias

    each as an int32 length followed by float32 values, after the 8-byte magic and an int32 count.
    """
    import struct

    def fold(conv: nn.Conv2d, norm: nn.BatchNorm2d) -> tuple[torch.Tensor, torch.Tensor]:
        scale = norm.weight.detach() / torch.sqrt(norm.running_var.detach() + norm.eps)
        weight = conv.weight.detach() * scale.view(-1, 1, 1, 1)
        bias = norm.bias.detach() - norm.running_mean.detach() * scale
        return weight.contiguous().cpu(), bias.contiguous().cpu()

    tensors: list[torch.Tensor] = []
    tensors.extend(fold(model.stem[0], model.stem[1]))
    for block in model.blocks:
        tensors.extend(fold(block[0], block[1]))
        tensors.extend(fold(block[3], block[4]))
    tensors.append(model.head.weight.detach().cpu().contiguous())
    tensors.append(model.head.bias.detach().cpu().contiguous())

    with path.open("wb") as handle:
        handle.write(b"LACIAW01")
        handle.write(struct.pack("<i", len(tensors)))
        for tensor in tensors:
            values = tensor.numpy().astype("<f4").ravel()
            handle.write(struct.pack("<i", values.size))
            handle.write(values.tobytes())
    print(f"exported {path} ({path.stat().st_size // 1024} KB)")


def read_weights(path: Path) -> list[np.ndarray]:
    data = path.read_bytes()
    if data[:8] != b"LACIAW01":
        raise SystemExit("weight file has the wrong magic")
    import struct

    count = struct.unpack_from("<i", data, 8)[0]
    offset = 12
    tensors = []
    for _ in range(count):
        length = struct.unpack_from("<i", data, offset)[0]
        offset += 4
        tensors.append(np.frombuffer(data, dtype="<f4", count=length, offset=offset).copy())
        offset += 4 * length
    return tensors


def numpy_forward(tensors: list[np.ndarray], window: np.ndarray) -> float:
    """The same arithmetic the phone runs, in numpy, to prove the export is not just plausible."""

    def conv3x3(value, in_channels, out_channels, weight, bias, depthwise):
        height, width = value.shape[1], value.shape[2]
        out_height = (height + 2 - 3) // 2 + 1
        out_width = (width + 2 - 3) // 2 + 1
        output = np.zeros((out_channels, out_height, out_width), dtype=np.float32)
        for out_channel in range(out_channels):
            for out_y in range(out_height):
                for out_x in range(out_width):
                    total = float(bias[out_channel])
                    if depthwise:
                        for ky in range(3):
                            sy = out_y * 2 - 1 + ky
                            if not 0 <= sy < height:
                                continue
                            for kx in range(3):
                                sx = out_x * 2 - 1 + kx
                                if not 0 <= sx < width:
                                    continue
                                total += value[out_channel, sy, sx] * weight[out_channel * 9 + ky * 3 + kx]
                    else:
                        for in_channel in range(in_channels):
                            for ky in range(3):
                                sy = out_y * 2 - 1 + ky
                                if not 0 <= sy < height:
                                    continue
                                for kx in range(3):
                                    sx = out_x * 2 - 1 + kx
                                    if not 0 <= sx < width:
                                        continue
                                    total += value[in_channel, sy, sx] * weight[
                                        (out_channel * in_channels + in_channel) * 9 + ky * 3 + kx
                                    ]
                    output[out_channel, out_y, out_x] = max(total, 0.0)
        return output

    def pointwise(value, channels, weight, bias):
        output = np.zeros_like(value)
        for out_channel in range(channels):
            total = np.full(value.shape[1:], float(bias[out_channel]), dtype=np.float32)
            for in_channel in range(channels):
                total = total + value[in_channel] * weight[out_channel * channels + in_channel]
            output[out_channel] = np.maximum(total, 0.0)
        return output

    index = 0
    value = window.reshape(1, N_MELS, WINDOW_FRAMES)
    value = conv3x3(value, 1, 32, tensors[index], tensors[index + 1], depthwise=False)
    index += 2
    for _ in range(3):
        value = conv3x3(value, 32, 32, tensors[index], tensors[index + 1], depthwise=True)
        index += 2
        value = pointwise(value, 32, tensors[index], tensors[index + 1])
        index += 2

    pooled = value.mean(axis=(1, 2))
    logits = np.array([tensors[index + 1][label] for label in range(2)], dtype=np.float32)
    for label in range(2):
        logits[label] += float((pooled * tensors[index][label * 32:(label + 1) * 32]).sum())

    logits = logits - logits.max()
    return float(np.exp(logits[1]) / np.exp(logits).sum())


def verify_export(model: nn.Module, filters: torch.Tensor) -> None:
    """Prove the exported weights reproduce the model, not merely that they were written."""
    import features as f

    resources = Path(__file__).parent.parent.parent / "core/wake/src/test/resources"
    raw = np.frombuffer((resources / "hey16.raw").read_bytes(), dtype=np.int16).astype(np.float32) / 32768.0
    window = f.window_features(raw, f.mel_filterbank())

    numpy_score = numpy_forward(read_weights(OUT / "lacia-wake.bin"), window[0])

    device = next(model.parameters()).device
    with torch.no_grad():
        logits = model(torch.from_numpy(window).unsqueeze(0).to(device))[0]
        torch_score = torch.softmax(logits, dim=0)[1].item()

    print(f"export check: numpy {numpy_score:.4f} vs torch {torch_score:.4f}")
    if abs(numpy_score - torch_score) > 2e-3:
        raise SystemExit("exported weights do not reproduce the model")


def write_device_fixture(model: nn.Module, device: torch.device) -> None:
    """Score the reference wav and leave the answer where the Kotlin test can find it."""
    import shutil

    import features as f

    resources = Path(__file__).parent.parent.parent / "core/wake/src/test/resources"
    resources.mkdir(parents=True, exist_ok=True)

    raw = np.frombuffer((resources / "hey16.raw").read_bytes(), dtype=np.int16).astype(np.float32) / 32768.0
    window = f.window_features(raw, f.mel_filterbank())
    tensor = torch.from_numpy(window).unsqueeze(0).to(device)
    with torch.no_grad():
        probability = torch.softmax(model(tensor), dim=1)[0, 1].item()

    (resources / "hey16-score.txt").write_text(f"{probability:.6f}\n")
    shutil.copy(OUT / "lacia-wake.bin", resources / "lacia-wake.bin")
    print(f"device fixture score {probability:.4f}")


if __name__ == "__main__":
    main()
