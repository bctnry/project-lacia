# Wake-word model

This directory trains the small detector that listens for **“hey lacia”** (say it *LAY-see-uh*,
stress on the first syllable) and exports it as `out/lacia-wake.bin`. The phone copies that file
into `app/src/main/assets/model-wake/` and runs it with a hand-written forward pass.

Why a trained model and not speech recognition: the general recogniser has an English vocabulary.
“Lacia” is not in it, so the model writes down whatever English words sound closest — measured on
this phone as `Hy Russia.` and `Hylash.`. A detector trained on the phrase returns a probability
instead of a spelling, which is a question that has an answer.

## Files

| File | What it does |
|---|---|
| `prepare_data.py` | Synthesises the positives, collects real speech as negatives, writes the manifests. |
| `features.py` | Log-mel features. `core/wake/LogMel.kt` is a line-by-line translation; both are checked against `core/wake/src/test/resources/hey16.raw`. |
| `train.py` | Trains the network, prints a threshold sweep, exports ONNX. |
| `score.py` | Scores wav files with the ONNX export, using the same features and windowing as the phone. |
| `out/lacia-wake.bin` | The export the phone ships. Copy it into `app/src/main/assets/model-wake/`. |
| `out/lacia-wake.onnx` | The same weights in ONNX, for scoring and inspection. |
| `out/lacia-wake.pt` | Training checkpoint. `--checkpoint out/lacia-wake.pt` re-scores it without retraining. |

## Data

Positives are synthetic: 42 English neural voices read four spellings of the phrase at three
speaking rates, and each clip also appears at four pitch shifts, so the network cannot key on a
particular voice's register. Negatives are real speech — Mini Speech Commands (8 000 one-word clips) and all of
LibriSpeech `dev-clean` (5.4 h) — plus synthetic hard negatives: other wake phrases, and the
near-homophones a recogniser produces for this name (`lassy`, `lasha`, `lucia`, `alicia`, …).

All of it lives in `~/.cache/lacia-wake/data`, outside the repository.

```sh
export LACIA_WAKE_DATA=~/.cache/lacia-wake/data
curl -o "$LACIA_WAKE_DATA/mini_speech_commands.zip" \
  https://storage.googleapis.com/download.tensorflow.org/data/mini_speech_commands.zip
unzip -d "$LACIA_WAKE_DATA" "$LACIA_WAKE_DATA/mini_speech_commands.zip"

curl -o "$LACIA_WAKE_DATA/dev-clean.tar.gz" https://www.openslr.org/resources/12/dev-clean.tar.gz
tar -xzf "$LACIA_WAKE_DATA/dev-clean.tar.gz" -C "$LACIA_WAKE_DATA"

pip install --target ~/.cache/lacia-wake/pylibs edge-tts onnx onnxruntime
PYTHONPATH=~/.cache/lacia-wake/pylibs python3 prepare_data.py
PYTHONPATH=~/.cache/lacia-wake/pylibs python3 train.py
```

`prepare_data.py` needs a plain-text file of English sentences for the TTS negatives; it reads
`/tmp/opencode/shakespeare.txt` by default and falls back to a built-in list. Set `LACIA_WAKE_TEXT`
to use another.

## Your own voice

The shipped model is trained on synthetic voices. It works, but a handful of recordings of *you*
saying the phrase is the single biggest improvement available, because the model then hears the
speaker it actually has to recognise.

Record them with the **Record 10 wake samples** button on the debug screen (and use **Test wake
phrase** to see the score in the app); the clips land in the
app's private `files/wake-samples/` and can be pulled with

```sh
adb shell run-as dev.lacia.app tar -cf - files/wake-samples | tar -xf - -C /tmp/wake-samples
```

then

```sh
PYTHONPATH=~/.cache/lacia-wake/pylibs python3 train.py --user-dir /tmp/wake-samples/files/wake-samples
```

Every fourth recording is held out, so the printed sweep shows accuracy on your voice rather than
on the recordings it memorised. Then copy the export into the app again.

## What the numbers mean

`train.py` scores each validation clip by its best 1 s window, 100 ms apart — the same thing the
phone does with a voice-activity segment. The sweep gives, per threshold, the share of phrases
detected and the number of false accepts per hour of held-out speech. The threshold compiled into
`TrainedHotwordDetector` is the lowest one that stays under roughly one false accept per hour; if
it fires on the television, raise it.

## Limits

- One phrase per model. The network has no vocabulary to swap at runtime, so a different phrase
  means retraining. This pipeline is for the built-in phrase only; when the user records their own
  phrase, the app compares the recogniser's transcript with what it heard during enrollment
  instead, and no model is trained on the phone. See the wake-word section of the top-level
  `README.md` for what that mode costs.
- Synthetic positives do not cover whispering, shouting, illness, or a phone in a pocket. Real
  recordings and the augmentation in `train.py` narrow that gap; they do not close it.
- Distance is simulated, not recorded: two delayed copies of each clip stand in for the first room
  reflections, and a 5- or 11-tap average rolls off the high end. A phone across a car still scores
  lower than one at arm's length, which is why the app exposes the threshold as a setting.
- The always-on gate is a voice-activity detector, not a dedicated low-power audio path. A normal
  app has no access to the always-on hardware the preinstalled assistant uses, so the battery cost
  is higher than Siri's, and there is nothing to be done about it in userspace.
