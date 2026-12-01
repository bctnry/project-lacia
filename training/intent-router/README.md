# Intent router

A small neural classifier that maps a sentence to one of the assistant's intents, so phrasing is not
limited to the grammar's templates. It runs on the phone in plain Kotlin, about a megabyte of
weights and roughly 150 hash lookups per sentence.

## Why this shape

Character n-grams, hashed into buckets, then one 64-unit hidden layer:

- **Bilingual for free.** Chinese and English are both character sequences; no tokenizer, no
  vocabulary, no per-language model.
- **No second runtime.** The APK already carries ONNX Runtime inside the speech recogniser. A
  hand-written forward pass avoids a second copy of a native library, which cannot coexist in one
  APK.
- **Cheap enough to be boring.** About 10 000 multiply-adds per sentence — microseconds, against
  the roughly one second the recogniser spends on the same turn.

The hidden layer is not decoration. Measured on 96 sentences worded differently from the training
set, a linear model over the same features scored **0.70** and the 64-unit model **0.885**; without
the hidden layer the catch-all "other" class absorbs every phrasing the linear boundary has not
seen.

## Data

`data/paraphrases.json` holds 240 training sentences (four intents × two languages) and
`data/hard.json` holds 96 test sentences written to be colloquial, indirect and mumbled. Both were
generated with `generate_data.py` against a language model, then frozen here so training is
reproducible without network access.

The intents match the skills the app has today: `time`, `date`, `timer`, and `other` (anything the
assistant cannot do — weather, music, calls, jokes).

## Train

```sh
pip install --target ~/.cache/lacia-wake/pylibs scikit-learn numpy
PYTHONPATH=~/.cache/lacia-wake/pylibs python3 train.py
```

Output: `out/lacia-intents.bin` (about 1 MB, int8 first layer) and `out/parity.json`.

Copy both:

```sh
cp out/lacia-intents.bin ../../app/src/main/assets/model-intents/
cp out/lacia-intents.bin ../../core/router/src/test/resources/
cp out/parity.json ../../core/router/src/test/resources/intent-parity.json
```

`IntentClassifierTest` compares the Kotlin scores against `parity.json` to 2e-3, which is what pins
down the three places Python and Kotlin could silently disagree: normalisation, n-gram boundaries
and hashing.

## Limits

- **It classifies the intent, not the arguments.** The skill extracts those through `Skill.infer`;
  `TimerSkill` looks for a duration with an explicit unit and refuses a bare number. A skill whose
  required arguments cannot be found falls through to the grammar or the model rather than running
  on a guess.
- **`other` is a catch-all.** Low confidence is the signal to stop guessing, which is why the
  router falls through to the language model below 0.62 rather than forcing a skill.
- **The data is generated.** 336 sentences is enough to beat templates decisively, not enough to
  cover every idiom. Adding real transcripts from the user is the obvious next improvement, and
  more paraphrases cost one generation run.
