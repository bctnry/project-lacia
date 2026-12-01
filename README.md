# Lacia

A bilingual (Mandarin + English) voice assistant for Android. Offline speech recognition, a
deterministic command fast path, and a cloud LLM only for what the fast path cannot answer.

Status, honestly:

| Component | State |
|---|---|
| Audio capture (16 kHz mono PCM, AEC) | works |
| VAD + endpointing + pre-roll | works, but the detector is an energy meter, not a VAD |
| Speech recognition | SenseVoice (Mandarin, English, Cantonese, Japanese, Korean), offline, **needs a ~240 MB model** — verified on a Pixel 6 |
| Voice activity detection | adaptive noise-floor detector with hysteresis, measured against a real recording |
| Mandarin + English command grammar | works, 14 unit tests |
| Reply language | follows the request; Mandarin question gets a Mandarin answer |
| Router + conversation state | works |
| LLM escalation | OpenAI-compatible client, streaming, tool calls; presets for OpenAI, local Ollama and Ollama cloud; verified against a real daemon |
| TTS | split by script: English through a platform voice chosen by the text (not the device locale), Mandarin through a bundled VITS model; speech starts per sentence, and a streamed answer is read out while the model is still writing |
| Default-assistant role | declared and wired; verified only by hand |
| Wake word | foreground service with a permanent notification; a trained 20 KB network for the built-in phrase, the recogniser for a recorded one — see [Wake word](#wake-word) |
| UI | a throwaway debug screen |

## File map

The module split is the architecture.

| Path | Purpose | Depends on |
|---|---|---|
| `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml` | module list, versions | — |
| `core/common/` | `TurnTrace` (latency), `PipelineEvent`, `Phrases` (every user-facing string, in both languages) | — |
| `core/audio/` | `AudioCapture` (one mic tap), `AutomaticGain`, `AdaptiveVad`, `VadSegmenter`, tests | `core:common` |
| `core/wake/` | `HotwordDetector` contract, `TrainedHotwordDetector` (built-in phrase), `PhraseGateHotwordDetector` + `PhraseMatcher` (recorded phrases) | `core:common`, `core:audio`, `core:asr` |
| `core/voice/` | `Voiceprint` (cosine, centroid, threshold), `SherpaSpeakerEmbedder` (CAM++ from assets) | `core:common`, `vendor:sherpa-onnx` |
| `core/common/HanText.kt` | Traditional↔Simplified folding (OpenCC table), used for app-name matching and Mandarin TTS input | — |
| `core/asr/` | `Transcriber` contract, `SenseVoiceTranscriber` (real), `SherpaTranscriber` (streaming alternative), `VoskTranscriber` (English fallback), `MockTranscriber` | `core:common` |
| `core/tts/` | `Synthesizer` contract, `PlatformSynthesizer` (English), `SherpaSynthesizer` (Mandarin), `ScriptSynthesizer` (picks by script) | `core:common`, `vendor:sherpa-onnx` |
| `skills/` | `Skill` SPI, `SkillRegistry`, `UtterancePattern`, `SlotParsers`, `TimerSkill`, `ClockSkill`, JVM tests | `core:common` |
| `core/router/` | `Router`, `IntentClassifier` (hashed n-gram network), `Conversation`, `LlmClient`, `OpenAiCompatibleClient`, JVM tests | `core:common`, `skills` |
| `app/` | `AssistantEngine`, debug `MainActivity`, `VoiceInteractionService`, `Session`, `HotwordCapabilityProbe` | all of the above |
| `training/intent-router/` | paraphrases, the training script, and the exported intent model | — |
| `scripts/fetch-sensevoice-model.sh` | downloads the speech model into `app/src/main/assets/` | — |
| `models/` | why no model files are in git, and how to get them | — |

## Requirements

- Android Studio, using its bundled JDK. Built here with the wrapper's Gradle 9.6.0 and Studio's
  JDK 25.
- A physical device on API 31 or newer, arm64. Emulator microphones make endpoint tuning
  meaningless, though the APK does include x86_64 libs.
- About 400 MB of free space on the phone: the model is packaged in the APK and, with the current
  load path, is held in memory while the recogniser lives.

## Make it run

1. **Fetch the speech model** (once per checkout, ~240 MB):

   ```
   ./scripts/fetch-sensevoice-model.sh
   ```

   It pulls one int8 model file plus a token table from hf-mirror.com into
   `app/src/main/assets/model-sensevoice/`, which is gitignored. On a slow link this takes a
   while; the script resumes, so you can stop and restart it. Without the model the app still
   starts, reports `speech: off`, and fails each turn with an instruction instead of pretending to
   listen.

2. **Fetch the wake-word model** (6 MB) if you want the phrase detection; skip it if you only use
   the Talk button:

   ```
   ./scripts/fetch-kws-model.sh
   ```

3. **Optional: give it a brain.** Open the app and tap **Language model settings**. Choose one of
   the three providers, enter the model name, and paste an API key if that provider needs one.
   **Test these values** performs a real request before saving, and **Save and use** applies them
   to the next turn with no rebuild.

   The same values can be supplied as build defaults in `local.properties` (gitignored, next to
   `sdk.dir`); anything saved in the settings screen overrides them:

   ```
   lacia.llm.provider=ollama-cloud
   lacia.llm.model=glm-5.3-flash
   lacia.llm.apiKey=<ollama.com key>
   ```

   Providers: `ollama-cloud` (`https://ollama.com/v1`, key required), `ollama-local`
   (a daemon on your machine, no key), `openai` (or any service with the same interface).
   With no model configured, unmatched requests answer "这个我还不会" / "I cannot do that yet".

3. **Run `:app` on the device**, grant the microphone, tap **Talk**, and say
   `设置一个五分钟的计时器` or `set a timer for five minutes`.

Optional: `lacia.lang=en` in `local.properties` changes the language used for replies
that happen before anything has been heard (mic failures, silence). The default is `zh`.

One turn prints:

```
turn#1 | wake@0 speech_start@640 endpoint@2140 asr_final@2350 route@2361 tts_start@2364 turn@3900 || ok
```

Milliseconds since the turn started. A budget violation reads like
`endpoint took 1900ms (budget 1200ms)`. Budgets are per-stage deltas.

Tests, all on the JVM, no device and no key (31 of them):

```
./gradlew :skills:test :core:router:testDebugUnitTest :core:audio:testDebugUnitTest
```

## Verified on a Pixel 6

- SenseVoice loads in 3.8 s, which the warm-up at app start hides.
- One second of Mandarin decodes to `昨天。`
- Ten seconds of code-switched speech decodes to
  `昨天是monday，today is礼拜2the day after tomorrow是星期三。`
- The adaptive detector kept the correct phrase at 10% of normal recording volume, where the
  previous fixed-threshold detector captured nothing at all and, at 15%, latched onto a later
  phrase. The sweep is printed by `VadSegmenterTest`.

## Routing

Three stages, in this order:

| Stage | What runs | Cost | Covers |
|---|---|---|---|
| 1 | `SkillRegistry.fastMatch` — exact grammar templates | microseconds, offline | the phrasings someone wrote a template for |
| 2 | `IntentClassifier` — hashed character n-grams, 64-unit hidden layer, softmax | ~150 hash lookups, offline | phrasings nobody wrote a template for |
| 3 | The language model with tool schemas | a network round trip | everything else, and all answers that need reasoning |

The order is deliberate: an exact match beats a probable one, and both beat a round trip. The
classifier covers what the grammar could not even see. Measured on 96 sentences worded differently
from its training data — colloquial, indirect, mumbled — it scored **0.885**, where the grammar
covered 4.6% of the same sentences and a linear model over identical features scored 0.70. The
weights are 1 MB, stored as an int8 first layer, and the forward pass is about 150 × 64 adds.

Character n-grams are why one model handles both languages: no tokenizer, no vocabulary, no second
inference runtime in an APK that already carries ONNX Runtime inside the speech recogniser.

Classifying the intent is half of a request; the other half is its arguments. A skill can now
supply them from free text through `Skill.infer` — `TimerSkill` scans the sentence for a duration
that carries a unit, so "give me a ten minute countdown" is routed by the classifier and armed by
the skill, with no template involved. A bare number is refused: "remind me at 7" must not become a
seven-second timer. When a required parameter cannot be found, the turn falls through to the next
stage instead of running the skill on a guess.

Verified on the phone, with no API key configured, so only stages 1 and 2 could answer:

```
could you tell me the time please        -> It's 12:01 am.
could you tell me what date it is today  -> It's Wednesday, 18 November 2026.
```

Neither sentence matches a template. Retraining, the data, and the limits are in
`training/intent-router/README.md`.

## Timers

A countdown is not a `delay()` in a coroutine. That version died with the app process — force-stop,
a crash, or the system reclaiming the app left the user with a promise and silence.

| Piece | What it does |
|---|---|
| `AndroidTimerAlarm` | Schedules `AlarmManager.setExactAndAllowWhileIdle`, with `USE_EXACT_ALARM` so the system does not silently spread a 20 s timer over 35 s |
| `TimerReceiver` | Posts a notification and speaks the announcement; runs even when the app process is dead |
| `CancelTimerSkill` | "cancel the timer" / "取消计时" cancels the pending alarm |

Verified by killing the app process with `kill -9` and leaving it dead:

```
02:12:52  process killed (pid gone)
02:13:00  new process, alarm delivered, notification id 4201, announcement spoken
```

Speech is best-effort in that path — the notification is the part that cannot fail — and the
Mandarin model takes about 2.5 s to load in a cold process, so a Chinese announcement can trail the
notification by a couple of seconds.

**Speech engines.** The platform engine on this phone (GrapheneOS speech services) exposes only
`en-US`; asking it for `zh_CN` answers `LANG_MISSING_DATA` and reads Chinese with an English voice.
Mandarin therefore goes through a bundled VITS model (`vits-piper-zh_CN-xiao_ya-medium-int8`, 20 MB
of weights and lexicon in `app/src/main/assets/model-tts-zh/`), run by the sherpa-onnx build the
recogniser already carries. English stays on the platform engine. `ScriptSynthesizer` picks by the
script in the reply, not by the device locale. The engine is warmed up at app start, which removes
the two-second cold start from the first reply.

## Phone control

The Android equivalent of browser-use: the assistant reads the current screen — as text, and as a
screenshot where the platform allows it — and acts on it with gestures.

| Piece | What it does |
|---|---|
| `app/accessibility/PhoneUseService.kt` | Accessibility service: describes the screen (labels, roles, tap coordinates), screenshots (Android 11+), taps, swipes, sets text, submits, back/home, launches an app |
| `app/accessibility/Phone.kt` | Process-wide handle so the rest of the app can ask whether control is enabled |
| `core/router/phone/PhoneUseSkill.kt` | The agent loop: screen → one JSON action → perform → re-read, up to 8 steps |
| `phone_use` tool | Same loop reachable from the language model's tool call, with a `request` argument |

**It needs permission you must grant.** Settings → Accessibility → **Lacia phone control**. No app
can read or tap inside another app without it. The debug screen has a button that opens that page.

**Screenshots where they exist.** Android 11 lets an accessibility service call `takeScreenshot`,
so the frame is attached to each step as a JPEG (560 px wide, quality 65 — a 1080×2400 screenshot
costs tokens twice, once for the picture and once for the latency). The model is told the listing's
coordinates are exact and the picture is for what the listing cannot describe: images, empty
canvases, layout. If the model refuses the image, the refusal is logged, remembered, and the rest of
the task runs on text — which is what every device had before, and what Android 8.1 still gets.

**A tap names its target.** Every tap carries `element`, the label from the listing. The service
resolves that label to the node's bounds and the tap is refused if the point is outside them, with
the correct centre handed back to the model. Comparing against "whatever node is under the point"
was the first attempt and it was wrong: a floating button is drawn over a list row, and the row's
label vetoed a correct tap.

**The action protocol** is plain JSON, not tool calls: `tap`, `swipe`, `type`, `back`, `home`,
`open`, `wait`, `blocked`, `done`. Keeping it in the prompt means the agent works with any chat model, including ones
that do not implement the OpenAI tool-call protocol.

**It asks first.** The skill returns a confirmation ("Let me control the phone to …?") and only
runs the loop after a yes. The action space includes sending messages and spending money; an agent
that acts without asking is one bad screen from doing something the user cannot undo.

**Verified on the phone** with the service enabled: the screen listing came back as

```
app=com.android.systemui
[1] TextView "02:42" center=(315,324) bounds=(74,175,557,474)
[2] TextView "Wed, 18 Nov" center=(540,512) ...
[7] FrameLayout clickable center=(540,1769) ...
```

The loop itself needs a configured language model; without one the skill answers that it cannot
control the phone rather than half-doing it. `PhoneUseSkillTest` covers the action parser and
malformed output, which must stop the loop rather than turn into a tap at (0,0).

**Known limits.**

- The lock screen is a wall: the agent can see it and cannot get past a PIN, and it should not try.
- Accessibility trees are inconsistent between apps; a canvas-drawn UI (games, some social apps)
  exposes almost nothing, and the agent will report that it cannot find the element.
- Reinstalling the APK removes the service from the enabled list; the user has to grant it again.

## Audio level

The microphone on this phone delivers speech around −35 dBFS RMS, roughly 10–15 dB below what a
recogniser expects; quiet consonants disappear first. `AutomaticGain` lifts each 20 ms block towards
−24 dBFS: up to 16×, never attenuating, never amplifying silence (so the noise floor between words is
not pumped up), reducing gain immediately on a loud block and releasing slowly. It runs inside
`AudioCapture`, so the wake gate, the recorder and the recogniser all see the same audio. Every five
seconds it logs `automatic gain 3.40x` so the effect is visible in logcat.

The platform's own AGC is an audio effect bound to a session, and on several modern devices it is a
no-op; this one is arithmetic and testable. It fixes level, not vocabulary — a swallowed consonant
stays a swallowed consonant.

## Conversation shape

A wake word starts a session, not a single command. Both entry points — the assistant session and
the debug activity — run a turn loop:

| Situation | Behaviour |
|---|---|
| First turn after the wake word | Waits for speech with no deadline |
| After a plain reply | 6 s follow-up window: "and the date?" needs no wake word |
| After a question (`Confirm` or `Ask`) | 20 s window, because the user is thinking |
| Nobody speaks | `FollowUpExpired`, the session closes, the wake word is needed again |
| Runaway conversation | Stops after 6 turns |

The engine reports `awaitingAnswer` on `TurnFinished`, which is what tells the loop to wait for an
answer instead of a new command. `Ask` is the free-form counterpart of `Confirm`: "I heard *k
reader*. Did you mean KOReader?" is answered with a name, not a yes/no.

## Language model

Settings live in the app, not in the code. **Language model settings** on the main screen has the
provider, address, model name and API key, with a **Test these values** button that performs a
real request before saving. Saving applies to the next turn: the router asks for a client on every
turn instead of holding one built at startup.

The values are stored in the app's private preferences. That keeps the key out of the package and
makes a model change a two-tap operation rather than a rebuild. They are not encrypted at rest, so
a rooted device exposes them; production would keep the key in the Keystore.

`local.properties` still supplies build-time defaults so a fresh checkout runs without touching the
UI. Anything saved in the screen wins.

`OpenAiCompatibleClient` speaks OpenAI's `/chat/completions` with `stream: true`. Ollama
implements that endpoint in both its local daemon and at `ollama.com`, so there is one client and
no provider-specific branching in the request code. `LlmConfig` only decides the address and
whether an API key is required.

**Cloud models are ordinary model names ending in `:cloud`.** They have no local weights: the
daemon records `remote_host: https://ollama.com` and proxies each request using the account that
ran `ollama signin`. A phone therefore gets cloud models through the daemon without holding a key.
Talking straight to `ollama.com` skips the daemon and does need a key.

**Getting the phone to a daemon on the development machine.** Ollama binds to `127.0.0.1` only,
so the phone cannot reach it by LAN address without rebinding the daemon. The safer development
route is a USB tunnel, which exposes nothing to the network:

```
adb reverse tcp:11434 tcp:11434
lacia.llm.baseUrl=http://127.0.0.1:11434/v1
```

The tunnel lasts while the USB connection and the adb server do. For a phone that must work
untethered, either bind the daemon with `OLLAMA_HOST=0.0.0.0:11434` and point the app at the
machine's LAN address, or use `ollama-cloud` with a key.

Verified on the test phone: with the tunnel up, `帮我定个三分钟的计时器` returned
`好的，计时3分钟。` after routing through the daemon to a `:cloud` model and executing the timer
skill.

Cleartext HTTP is enabled in the manifest because the daemon serves plain HTTP. Without it the
platform blocks `http://` requests and the model looks unreachable.

**Reasoning models cost latency.** Models such as `glm-5.3-flash:cloud` stream a `reasoning`
field before any `content`. The client ignores it, which is correct for speech, but the first
spoken word arrives only after that thinking finishes. Prefer a model that answers directly, or
accept a few seconds of silence on open-ended questions. Grammar-matched commands never reach the
model, so they are unaffected.

## Wake word

A phrase ("hey lacia", said *LAY-see-uh*), detected on the phone. No vendor key and no account.

There are two detectors, and the configured phrase decides which one runs:

| Phrase | Detector | Cost |
|---|---|---|
| built-in "lacia" | a 20 KB network trained for that phrase | a few hundred milliseconds of CPU per utterance, nothing while quiet |
| a phrase the user records | the speech recogniser, comparing its transcript with what it heard during enrollment | about a second of CPU per utterance, 240 MB of speech model resident while listening |

The rest of this section describes the trained detector. The recogniser-based one, which exists
because a network listens for exactly one phrase and cannot be retold, is described under
[Other phrases](#other-phrases-in-any-language).

The general recogniser cannot do this job. "Lacia" is not in its vocabulary, so it writes down the
closest English words it knows — measured on this device as `Hy Russia.` and `Hylash.` — and no
amount of tuning changes that. A detector trained on the phrase answers a different question: how
much does this second of audio sound like it? That question has an answer.

### How it runs

| Stage | What runs | Cost |
|---|---|---|
| 1 | `AdaptiveVad` — speech or silence, a few arithmetic operations per 20 ms frame | negligible, always on |
| 2 | `WakeModel` scores every 1 s window of the utterance, 100 ms apart; the best window decides | ~1 ms per window, 4738 parameters, 17 KB of weights |

| Piece | What it does |
|---|---|
| `app/wake/WakeWordService.kt` | Foreground service, `foregroundServiceType="microphone"`, permanent notification, refractory period between hits. |
| `core/wake/TrainedHotwordDetector.kt` | Voice-activity gate, segment bookkeeping, windowed scoring, threshold, wake signal. |
| `core/wake/LogMel.kt` | Log-mel features, a line-by-line translation of the training code. |
| `core/wake/WakeModel.kt` | The forward pass, in Kotlin: four convolution blocks and a linear layer, ~700 000 multiply-adds per window. |
| `core/wake/PhraseGateHotwordDetector.kt` | The custom-phrase mode: the same voice-activity gate, then the recogniser and `PhraseMatcher`. |
| `core/wake/PhraseMatcher.kt` | Compares a transcript with the enrolled transcripts: sliding window, edit distance, similarity rule. |
| `training/wake-word/` | The pipeline that produced the weights, and the scripts to produce them again. |
| `app/WakeWordSetupActivity.kt` | Onboarding: the trade-off, the microphone and notification permissions, start or stop. |

The model runs in Kotlin rather than through a runtime library because the speech recogniser already
bundles its own copy of ONNX Runtime, and two copies of that native library cannot coexist in one
APK. The network is small enough that writing the forward pass was cheaper than resolving that.

### What was measured

Positives are 42 English neural voices at three speaking rates, four pitch shifts of each clip, and
recordings of the person who uses this phone. Negatives are 8 000 one-word clips, five and a half
hours of LibriSpeech, synthetic hard negatives (`lassy`, `lasha`, `lucia`, `alicia`, `lace`, other
wake phrases), and the stretches of ordinary speech the model already found tempting.

The model answers to the name alone and to "hey lacia"; both spellings are in the training data,
and the name on its own is boosted so the half-length phrase is not outvoted by the greeting.

Everything below is on data the model never saw, scored the way the phone scores: each clip's best
1 s window decides.

| Threshold | Recall, unseen voices | False accepts, real speech (2.71 h) |
|---|---|---|
| 0.50 | 1.00 | 27 /h |
| 0.80 | 0.93 | 3.7 /h |
| 0.90 | 0.78 | 0 /h |
| 0.95 | 0.53 | 0 /h |

The threshold is a setting, because the right trade depends on the room and the distance, which only
the user knows:

| Setting | Threshold | False accepts (held-out speech) | Works at |
|---|---|---|---|
| Strict | 0.90 | 0 /h | arm's length |
| Balanced (default) | 0.87 | 0.7 /h | about arm's length |
| Far field | 0.85 | 2.1 /h | phone across a car |

At 0.90 no false accept occurred across 2.88 hours of held-out speech, and about four attempts in
five from a voice the model has not heard were caught.

The debug screen has **Test wake phrase**, which records one utterance and prints its score, and
**Record 10 wake samples**, which collects training data (see `training/wake-word/README.md`).

**Verified on the device**: a synthesised "hey lacia" that the recogniser transcribed as `Hylash.`
scores 0.46 — under the threshold, as it should be, because `espeak` does not pronounce the name
the way a person does. The same file scores 0.52 in Python against the exported weights, and the
Kotlin log-mel and forward pass are checked against the training pipeline by unit tests
(`LogMelTest`, `WakeModelTest`), so the phone and the training run agree on every number.

**What it costs.** The gate keeps the network asleep while the room is quiet; when someone speaks,
a few hundred milliseconds of CPU score the utterance. There is no milliwatt path, because the
always-on audio hardware belongs to the preinstalled assistant, and a third-party app cannot use
it.

### Other phrases, in any language

A trained network listens for one phrase because the phrase is baked into its weights; changing it
means training another network. The alternative, offered on the setup screen, is to let the speech
recogniser do the matching:

1. The setup screen records the phrase three times.
2. Each recording is transcribed by the same SenseVoice model that handles commands.
3. The transcripts are what gets stored — `Hey, Marvin.` rather than the spelling the user typed.
   The user sees them before saving, because the recogniser's version is what will be compared.
4. While listening, every short utterance is transcribed and compared with those transcripts
   (`PhraseMatcher`).

`PhraseMatcher` forgives one word that sounds similar, which is what makes the common mishearing
work: enrolled on "hey marvin", the transcript `Hey Martin, how are you?` is one step away and
wakes the phone. A word that sounds nothing like it is two steps away — out of a budget of one —
which keeps "hey darling" and "hey look at this" quiet. Chinese has no spaces, so its characters
are the units and one character may differ once the phrase has four.

Measured before the mode was added, with this model on the workstation and then on the phone:

| Test | Result |
|---|---|
| 24 English voices saying "Hey Marvin", enrolling on the transcript of one voice's phrase | 17 wrote `hey marvin` exactly, 4 were one word away, 3 were two away |
| Same speaker, 3 enrollment attempts and 2 unseen attempts, 8 voices | 8/8 matched at distance 0 — the recogniser is consistent for a given voice, which is the assumption the mode relies on |
| Ordinary speech, 10 min of LibriSpeech, one word of tolerance | 0 false matches |
| Same, two words of tolerance | 97 of 97 utterances matched — which is why the tolerance is not a setting |
| "Hey darling, how are you" | distance 2, rejected |
| "Hey look at this" | distance 2, rejected |
| Mandarin "你好小拉" recorded on the phone, transcribed `你好，小啦。` | distance 1, accepted |

**What it costs.** The recogniser decodes at about 0.7× real time on this phone — one second of
processor time for a two-second utterance — and its model is 240 MB, which must stay loaded while
the service listens. That is paid whenever somebody speaks; a room with continuous conversation
keeps it busy. The built-in phrase therefore keeps the 20 KB network, and the setup screen says
what the custom mode costs.

**Verified on the device**, through a WAV probe that runs the real detector with the real
recogniser: `Hey Martin, how are you?` → distance 1 → hit; `Hey darling` → distance 2 → no hit;
`你好，小啦。` → distance 1 → hit; a room noise burst transcribed `我。` → no distance → no hit.

## Speaking

Replies are spoken by two different engines, and the split happens per run of text, not per reply:

- **Latin runs** go to the platform engine, with the language chosen from the text — `en-US`, then
  `en-GB`, then `en`. The device locale is the last resort and not the first choice: on a phone set
  to `zh-Hant-HK`, every English reply used to be handed to a Cantonese voice, which read English
  with Chinese phonetics. That was the "bad TTS".
- **CJK runs** go to the bundled VITS model (`model-tts-zh`), whose lexicon is Simplified, so the
  text is folded from Traditional first — a `計算機` label taken from a Hong Kong phone would
  otherwise be out-of-vocabulary and silently dropped.

A mixed reply such as `正在打开 Spotify 并播放音乐。` therefore becomes three runs and two voices,
in the order written. Before that, the whole reply went to whichever engine matched its first
Chinese character, and the English words were swallowed by the Mandarin lexicon.

**Streaming.** Three things used to wait:

1. The engine waited for the language model's last token before speaking its first word. The router
   now hands over each sentence as the model writes it, and once a run passes twenty characters it
   hands over a clause too — a model that writes one long comma-separated sentence would otherwise
   keep the speaker silent until it finished. The answer the engine receives is marked
   `spoken = true`: shown on screen, not read twice.
2. The synthesiser built every sentence before playing any of them. It now queues pieces two deep
   and produces the next while the current one plays.
3. Splitting by script produced one synthesis call per punctuation mark — a reply listing apps
   became a run for `AIMP`, a run for `、`, a run for `Account Service`, and so on, about a hundred
   and forty calls that took minutes. Punctuation now attaches to the run before it, neighbouring
   runs of the same script coalesce, and `、` becomes `, ` for the English voice.

Pieces are sized to this phone's synthesis speed, which is close to real time for Mandarin: the
opening piece is about ten characters so the first sound arrives in roughly two seconds, and later
pieces are fourteen, because a piece synthesised more slowly than the previous one plays leaves a
silence between them (a 36-character piece took seven seconds to synthesise against two seconds of
playback). Each voice call is bounded by a deadline that clears the measured 0.17 s per character —
without it a stuck engine strand the turn, which is what made the assistant stop answering after a
long reply.

## Whose voice

By default the assistant acts on any voice that reaches it: the wake word answers anybody who says
it, and the recogniser does not care who spoke. On a phone that is used by more than one person
that is the wrong default, so the setup screen can enroll a voiceprint.

The check runs **after recognition, on the whole command**, not at the wake word. That is a measured
decision, not a preference:

- A wake phrase is one to one-and-a-half seconds of audio. CAM++ at that length gives a median
  same-speaker similarity of 0.667 against 0.398 for different speakers over eight LibriSpeech
  readers — roughly 15 to 19 per cent equal error. Two voices of the same sex and timbre are not
  separated at all (measured: 0.77 between two similar US female voices, against 0.17 between a
  female and a male one).
- A command is two to five seconds. The same model then reaches a same-speaker median of 0.86,
  which is what makes a gate worth having.

So the phone still wakes for anybody, and refuses to *act* for the wrong voice. The refusal is
spoken and the turn ends.

**How the threshold is chosen.** It is not a constant. Enrollment records three sentences, computes
their average embedding, and measures each recording against that average; the threshold is the
worst of those minus 0.10, clamped to the range 0.40–0.60. A person whose recordings agree closely
gets a stricter gate; someone who records on a windy street gets a looser one, and the setup screen
reports the agreement so a blurred enrollment can be redone instead of saved.

**What it costs.** 30 MB of model, loaded on the first command that needs it, and one embedding per
turn. It is the same native library the recogniser already ships, so no second copy of ONNX Runtime.

**What it is not.** It is not authentication. A recording of the enrolled voice, a close
impersonator, or a good speech synthesis will pass, and the model has no anti-spoofing stage. It can
also refuse the owner on a bad day — a cold, or holding the phone further away than usual. Read it
as "this phone answers its owner and ignores the television", not as a lock.

| Piece | What it does |
|---|---|
| `core/voice/Voiceprint.kt` | The arithmetic: unit-length embeddings, cosine similarity, centroid, threshold from the enrollment's own agreement. |
| `core/voice/SherpaSpeakerEmbedder.kt` | Loads CAM++ from assets and turns PCM into one 512-number vector. |
| `app/voice/VoiceGate.kt` | Enrollment, storage in `files/voiceprint.bin`, and the per-turn score. |
| `app/engine/AssistantEngine.kt` | Scores the utterance after recognition and before routing; refuses with a spoken reason. |

## M0 — what the SDK allows

The scaffold first assumed the system hotword APIs were usable. They are not. Verified against
`android-35`:

```
unzip -l $ANDROID_HOME/platforms/android-35/android.jar | grep service/voice
```

That lists `VoiceInteractionService`, `VoiceInteractionSession`,
`VoiceInteractionSessionService` and their nested types. `AlwaysOnHotwordDetector` and
`HotwordDetectionService` are stripped as non-public, so a normal app has no supported way to
enrol a keyphrase or receive screen-off hotword audio.

| Goal | Reachable? | How |
|---|---|---|
| Screen-off "hey X" on a normal install | no | privileged or preinstalled app only |
| Screen-off "hey X" with a permanent notification | yes | foreground service, `foregroundServiceType="microphone"`, own model |
| Long-press home / assistant button | yes | assistant role, wired up here |
| Voice button inside the app | yes | works now |

To see what your device reports:

1. Tap **Open assistant settings** on the debug screen and select Lacia.
2. `adb logcat -s Lacia.Hotword Lacia.VoiceService`
3. `HotwordCapabilityProbe` logs whether the assistant role is held, whether the service is
   active, and whether the hidden classes happen to be reachable on that ROM.

## Where the milestones plug in

| Milestone | Do this | Files touched |
|---|---|---|
| M1 | Silero VAD, if the adaptive detector is not enough in a noisy room | `core/audio/` |
| M1.5 | stream partials during VAD instead of transcribing after | `app/engine/AssistantEngine.kt` |
| M2 | timers survive process death | `skills/impl/TimerSkill.kt` → `AlarmManager` |
| M2 | more skills, one file each, both languages | `skills/impl/`, `core/common/Phrases.kt` |
| M2 | foreground service + wake word model | `core/wake/`, new service in `app/` |
| M3 | second LLM round after a tool call, so the model phrases the result | `core/router/Router.kt` |
| M3 | barge-in: duck playback, cancel TTS on speech | `core/audio/`, `core/tts/`, `AssistantEngine` |
| M4 | overlay UI instead of logcat | `app/voice/LaciaSession.kt` |
| M4 | screen context from `AssistStructure` | `LaciaSession` |

Adding a skill is the cheapest useful contribution: one class implementing `Skill`, appended to
the list in `LaciaApplication`, with patterns in both languages and every string coming from
`ctx.phrases`.

## Things that will bite

- **Adding a language means touching the grammar, not the model.** The recogniser returns Chinese
  text the moment a model that knows Chinese loads, but the matcher needs CJK-safe normalisation,
  Chinese numerals for durations, and Chinese yes/no words. `ChineseParsingTest` is the checklist.
- **Traditional characters do not match.** Patterns are simplified (`设置`, not `設置`), and the
  models emit simplified. Say so before shipping to a Traditional Chinese market.
- **The voice activity detector decides what the recogniser is allowed to hear.** Measured on a
  real recording, `EnergyVad` with a fixed threshold of 700 kept the right phrase at full volume,
  but at 15% volume it latched onto a *later* phrase and at 10% it captured nothing at all. Soft
  speech, a distant phone, or a noisy room therefore produced answers to the wrong sentence, or
  "nothing was recognised". `AdaptiveVad` tracks the room's noise floor and uses two thresholds
  (start above 3x the floor, continue until below 1.6x), which kept the correct audio at every
  volume in the same measurement. If recognition misbehaves, run
  `:core:audio:testDebugUnitTest --tests '*VadSegmenterTest*'` first: it prints the level profile
  and what each detector captured.
- **Ending a turn early costs more than ending it late.** The endpointer waits 900 ms of silence,
  and the trailing silence is handed to the recogniser rather than trimmed. Trimming it removed the
  exact margin a streaming decoder needs, which is one cause of "HI HOW" instead of "HI HOW ARE
  YOU".
- **`inputFinished()` kills the process on this sherpa build.** No tombstone, no Java exception,
  the app just dies. `SherpaTranscriber` documents this. The offline `SenseVoiceTranscriber` has no
  equivalent call, which is one reason it is the default.
- **`modelType` must stay `"zipformer"`** for the streaming model. Switching it to `"zipformer2"`
  for this stateless7 export crashes during recogniser construction on the third-party library.
- **The speech model is 240 MB**, so the app package is about 260 MB. Play distribution would need
  an asset pack or a first-run download; sideloading does not care.
- **Ollama's cloud rejects Android's default user agent.** Android's `HttpURLConnection` sends
  `Dalvik/2.1.0 (Linux; U; Android ...)`, and Ollama's cloud edge answers that with a 403 HTML page
  while accepting the byte-identical request from curl. It is easy to misread as interception,
  because the daemon relays the upstream headers, including `Via: 1.1 google`. The client now
  sends `Lacia/0.2.0 (Android)`; that one header is the difference between 403 and a working
  reply. On failure the client prints the response headers, which is what identified this.
- **Reasoning models cost latency.** Models such as `glm-5.3-flash:cloud` stream a `reasoning`
  field before any `content`. The client ignores it, which is right for speech, but the first
  spoken word arrives only after the thinking finishes. Prefer a model that answers directly for
  open-ended questions, or accept the pause.
- **The sherpa library is a third-party repackaging.** `com.bihe0832.android:lib-sherpa-onnx`
  carries the real API and native libraries, but its version number does not map to a sherpa
  release, so a configuration field added upstream may be missing here.
- **Vosk is still in the build.** It costs ~20 MB of package size for an English-only path nothing
  calls. Removing `VoskTranscriber.kt` and the `vosk.android` dependency is safe now that SenseVoice
  is the default.
- **`tts_start` is a proxy** for first audio, not a measurement of it.

## Not done on purpose

- No wake word model and no foreground service. `HotwordCapabilityProbe` explains why the system
  hotword path is closed.
- No model files in git. 200 MB of binaries is a repo nobody clones.
- No streaming partials during VAD. The recogniser runs on the buffered utterance, which costs the
  endpoint tail but keeps one owner for endpointing.
