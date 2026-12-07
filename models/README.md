# Models

Nothing here is committed. `*.onnx` and `app/src/main/assets/model-*/` are gitignored: these
files are 40-240 MB each and a repo carrying model weights is a repo nobody wants to clone.

## Speaker verification (optional)

`scripts/fetch-speaker-model.sh` downloads CAM++ into `app/src/main/assets/model-speaker/`.

| File | Size | Role |
|---|---|---|
| `campplus.onnx` | 30 MB | 512-number speaker embedding from a recording |

This is the model behind "only my voice may give commands". It is not a recogniser: it does not
transcribe, and it cannot tell what was said. It is used after recognition, on the whole command,
because that is where there is enough speech for it to separate voices — see the wake-word section of
the top-level `README.md` for the measurements that decided that.

It runs through the same `libsherpa-onnx-jni.so` as the recogniser, so it costs no second copy of
ONNX Runtime. Remove the asset and the setup screen's voice section reports that the model is
missing; nothing else breaks.

## Speech recognition (required)

`scripts/fetch-sensevoice-model.sh` downloads SenseVoice into
`app/src/main/assets/model-sensevoice/`.

| File | Size | Role |
|---|---|---|
| `model.int8.onnx` | 239 MB | the whole recogniser, one file |
| `tokens.txt` | 0.3 MB | vocabulary |

SenseVoice handles Mandarin, English, Cantonese, Japanese and Korean with per-utterance language
detection ("auto"), so a sentence that mixes Chinese and English is transcribed by one model
without a routing decision. It is an offline model: it reads the complete utterance after the user
stops talking, rather than emitting partial text while they speak.

### Why this replaced the streaming bilingual Zipformer

The previous model, `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`, was a streaming
transducer. Two measured problems:

1. **It can only emit text for audio it has already consumed.** A one-second clip decoded to an
   empty string; ten seconds decoded correctly. Short commands lost their last words, which is how
   "hi how are you" became "HI HOW".
2. **Mandarin accuracy was mediocre**, which matters because most commands here are Chinese.

SenseVoice fixes both by reading the whole buffer, and costs 240 MB instead of 200 MB. The
streaming model is still described below because `SherpaTranscriber` remains in the module.

### The previous model (kept as an alternative)

`sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`: encoder 182 MB int8, decoder 14 MB
fp32, joiner 3 MB int8, tokens 0.1 MB. `scripts/fetch-sherpa-model.sh` still fetches it into
`model-zh-en/`. Its advantages are partial results while speaking and slightly less memory; its
disadvantage is the truncation described above.

Two traps in that path, both documented in the code: calling `OnlineStream.inputFinished()` kills
the process on this sherpa build, and `modelType` must stay `"zipformer"` even though the export is
a stateless7 model.

### Why these hosts

- **Model weights:** `hf-mirror.com`, a mirror of Hugging Face. The origin is unreachable from
  some networks, and GitHub release assets serve at a few KB/s. Override with
  `SHERPA_MODEL_HOST=https://huggingface.co ./scripts/fetch-sensevoice-model.sh` if the origin
  works for you. A mirror is a third party: if that matters for your threat model, verify each
  file against the upstream repository's checksum.
- **Native library:** `com.bihe0832.android:lib-sherpa-onnx` from Maven Central, a third-party
  repackaging containing the genuine `com.k2fsa.sherpa.onnx` classes and
  `libsherpa-onnx-jni.so` for four ABIs. The official distribution is a GitHub tarball, which
  Gradle cannot resolve. Its version number (`6.25.21`) does not correspond to a sherpa release,
  so check with `javap` before relying on a newly documented configuration field.

### Alternatives, briefly

| Model | Size | Mandarin + English in one model? | Note |
|---|---|---|---|
| SenseVoice (current) | 240 MB | yes, plus Cantonese/Japanese/Korean | offline, best Mandarin of these |
| sherpa zh-en Zipformer | ~200 MB | yes | streaming, truncated short commands |
| Paraformer-zh | ~200 MB | Mandarin only | good Mandarin, English would need a second model |
| Vosk small-cn / small-en | 44 / 41 MB | no, one model per language | Kaldi-era accuracy |
| Whisper small int8 | ~244 MB | yes | non-streaming, 1-3 s per utterance |

## Voice activity detection

No model file. `AdaptiveVad` tracks the room's noise floor and applies two thresholds, which
measured better than the fixed-threshold detector it replaced: see the sweep printed by
`core/audio`'s `VadSegmenterTest`.

Silero VAD (`silero_vad.onnx`, 1-2 MB, needs `onnxruntime-android`) is the next upgrade if the
adaptive detector is still not good enough in a noisy room. It requires 512-sample frames at
16 kHz, which is not the 320-sample block `AudioCapture` emits, so buffering is needed.

## Text to speech

`scripts/fetch-tts-model.sh` downloads the bundled Mandarin voice
(`vits-piper-zh_CN-xiao_ya-medium-int8`) into `app/src/main/assets/model-tts-zh/`: about
14 MB compressed, 20 MB unpacked. sherpa-onnx runs it through the same native library as the
recogniser, so there is no second runtime in the APK.

| File | Size | Role |
|---|---|---|
| `zh_CN-xiao_ya-medium.onnx` | 18 MB | the VITS voice |
| `lexicon.txt`, `tokens.txt`, `*.fst` | 2 MB | pronunciation lexicon and number/date handling |

English replies stay on the platform engine; CJK replies use this voice, because the platform
engine on the test phone exposes only `en-US` and reads Chinese with English phonetics. The
asset directory is gitignored, like the other models.
