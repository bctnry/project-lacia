# Lacia

An Android voice assistant. Speech recognition, wake detection and the command grammar run on the
phone; an OpenAI-compatible model handles open-ended requests; phone control uses the accessibility
service. An optional hosted deployment adds accounts, device pairing, personas, settings sync, email
confirmation and a web console.

## Status

| Area | What works | Notes |
|---|---|---|
| Speech in | SenseVoice ASR for Mandarin, English, Cantonese, Japanese and Korean | offline, ~240 MB model, verified on a Pixel 6 |
| Voice activity | adaptive noise-floor gate with hysteresis | an energy detector, not a neural VAD |
| Wake word | foreground service; trained model for the built-in phrase, recogniser matching for a recorded phrase | permanent notification, no vendor key |
| Routing | grammar → hashed n-gram intent classifier → LLM with tools | grammar and classifier run offline |
| Speaking | split by script: platform English voice, bundled VITS for CJK; streams per sentence | mixed replies use both engines |
| Phone control | accessibility screen reading, screenshots on Android 11+, tap/swipe/type/open | asks for confirmation before a loop |
| Hosted mode | decide/gateway, accounts, pairing, personas, settings sync, email confirmation, dashboard | live at `https://lacia.canton.graphics` |
| UI | onboarding, home, provider/language/persona/wake settings | English, Japanese, Korean, Cantonese, Simplified and Traditional Chinese |
| Peripherals | BLE scan, Just Works pairing, connect with live state on a devices screen; the sidecar auto-records speech (energy-gated, 2 s pre-roll, WAV on SD) and the phone lists and syncs sessions over BLE (contract v2) | wire specs `contract/peripheral-ble/v1` + `v2`, first device: ESP32-S3 "Lacia Sidecar" in `firmware/waveshare-amoled-1.8-v2/`; verified on hardware (Pixel 6 ↔ sidecar) |
| Checks | JVM/unit tests, a responsiveness harness, an AndroidWorld-derived device suite | see [Tests](#tests) |

## Repository map

| Path | Purpose |
|---|---|
| `app/` | Android app: onboarding, home, settings, services, engine wiring |
| `core/common/` | traces, events, every user-facing phrase |
| `core/audio/` | capture, automatic gain, adaptive VAD, segmentation |
| `core/wake/` | trained wake model and the recogniser-based phrase matcher |
| `core/voice/` | speaker embedding and voiceprint check |
| `core/asr/`, `core/tts/` | speech-recognition and synthesis contracts and implementations |
| `core/router/` | intent classifier, conversation state, LLM clients, phone-use loop |
| `skills/` | timer, clock, app-open and phone-control skills |
| `server/` | the hosted-loop server (decide, gateway, accounts, dashboard, email) |
| `contract/` | versioned wire specs and shared fixtures |
| `firmware/` | hardware peripheral firmware, one directory per board (first: the ESP32-S3 "Lacia Sidecar") |
| `site/` | the public static site served at the domain root |
| `docs/` | server reference and documentation index |
| `training/` | wake-word and intent-model pipelines, with exported weights |
| `scripts/` | model fetches, responsiveness suite, device task suite |
| `models/` | why model weights are not in git and how to obtain them |

## Quick start

Requirements: Android Studio with its bundled JDK, a physical arm64 device on **Android 11
(API 30) or newer**, and roughly 400 MB of free space for the packaged model. The floor is API 30
because screen control's screenshots are an API 30 feature; the app does not claim full support on
older releases.

**1. Fetch the models.** The speech model and the Mandarin voice are needed for the normal
experience; the rest are optional:

```bash
./scripts/fetch-sensevoice-model.sh          # speech recognition, ~240 MB
./scripts/fetch-tts-model.sh                 # Mandarin TTS voice, ~14 MB
./scripts/fetch-speaker-model.sh             # voiceprint check, ~30 MB
mkdir -p app/src/main/assets/model-wake app/src/main/assets/model-intents
cp training/wake-word/out/lacia-wake.bin app/src/main/assets/model-wake/
cp training/intent-router/out/lacia-intents.bin app/src/main/assets/model-intents/
```

Each asset directory is gitignored. Without the speech model the app starts and reports that speech
is unavailable instead of pretending to listen; without the intent model it falls back to the
grammar plus the LLM.

**2. Build and install.**

```bash
./gradlew :app:installDebug
```

**3. Configure.** Onboarding covers the UI language, provider mode, wake phrase and permissions.
Provider modes: the official hosted deployment, your own deployment, an on-device language model,
or no model. Build-time defaults can go in `local.properties` (gitignored) and are overridden by
anything saved in the app:

```properties
lacia.llm.provider=ollama-cloud
lacia.llm.model=glm-5.3-flash
lacia.llm.apiKey=<key>
lacia.agent.gateway=https://your-server.example
lacia.agent.gatewayToken=<device token>
```

**4. Try it.** Tap **Talk** or use the wake phrase and say `设置一个五分钟的计时器` or
`set a timer for five minutes`.

## How a turn moves

| Stage | What runs | Cost |
|---|---|---|
| 1 | `SkillRegistry.fastMatch` — exact grammar templates | microseconds, offline |
| 2 | `IntentClassifier` — hashed character n-grams | about 150 lookups, offline |
| 3 | The language model, with tool schemas | a network round trip |

An exact match beats a probable one, and both beat a round trip. Skills can also fill their own
arguments from free text, so a routed intent without a usable parameter falls through rather than
running on a guess.

The hosted server exposes the model-facing half as `POST /v1/agent/decide` (observation in, next
action out) and a lower-cost raw relay as `POST /v1/gateway/completions`, which is the path the app
uses today. Both contracts live under `contract/`.

## Phone control

The accessibility service reads the current screen as text, attaches a screenshot where Android
allows it, and performs one JSON action at a time (`tap`, `swipe`, `type`, `back`, `home`, `open`,
`wait`, `blocked`, `done`). It asks for confirmation before starting, because the action space
includes sending messages and spending money.

Enable it in Android settings → Accessibility → **Lacia phone control**; no app can act inside
another app without it. Lock screens, canvas-drawn UIs and inconsistent accessibility trees remain
limits, and reinstalling the APK requires granting the service again.

## Hosted mode

`server/` is a JVM server that can answer decisions itself, proxy a device's model calls, and host
accounts and the dashboard. It is deployed at `https://lacia.canton.graphics`; the public site is
served at `/`, the user console at `/console`, and administration at `/admin`.

- Client guide: [`SERVER_API_DOC.md`](SERVER_API_DOC.md)
- Server operations, build and deployment: [`docs/server/README.md`](docs/server/README.md)
- Wire contracts: [`contract/agent-decide/v1/spec.md`](contract/agent-decide/v1/spec.md),
  [`contract/gateway/v1/spec.md`](contract/gateway/v1/spec.md)

The in-app loop remains the default. Hosted mode is optional and does not require a server for
timers, clock, offline commands or the wake word.

## Tests

```bash
./gradlew \
  :core:audio:testDebugUnitTest \
  :core:router:testDebugUnitTest \
  :core:wake:testDebugUnitTest \
  :core:voice:testDebugUnitTest \
  :core:tts:testDebugUnitTest \
  :app:testDebugUnitTest \
  :skills:test

./gradlew :server:test        # see docs/server/README.md for the PostgreSQL smoke-test property
```

`scripts/voice-responsiveness.sh` runs the speech-behaviour scorecard with a scripted model and a
fake phone — no emulator or microphone. `scripts/agent-suite.sh -s <serial>` runs AndroidWorld
derived tasks against a real device and checks the device state, not the agent's claim.

## Where the detail lives

- Behaviour measurements and the wake-word training: [`training/wake-word/README.md`](training/wake-word/README.md)
- Intent classifier data and retraining: [`training/intent-router/README.md`](training/intent-router/README.md)
- Model acquisition and sizes: [`models/README.md`](models/README.md)
- Server reference: [`docs/server/README.md`](docs/server/README.md)
- Documentation index: [`docs/README.md`](docs/README.md)

## Known gaps

- Vosk still ships (~20 MB) for an English-only path nothing calls now that SenseVoice is the
  default.
- Voice activity detection is still an energy/adaptive gate rather than a neural VAD.
- Accessibility is the only phone-control surface; canvas UIs and the lock screen are out of reach.
- The packaged speech model makes the APK large; distribution would need an asset pack or a
  first-run download.
- The hosted server has no process supervisor in the current deployment: if the JVM exits, nothing
  restarts it.
