# Server

The hosted-loop server: it turns an episode step (a goal, the screen, an optional
screenshot) into the next JSON action, so the phone can ask a server for decisions
instead of calling language models itself. `HOSTED_LOOP_PLAN.md` §4 is the design;
`contract/agent-decide/v1/spec.md` is the wire contract this serves.

Status of this directory: the Phase 2a minimum. It has no accounts, no dashboard, no
subscription enforcement yet — those are Phase 2b/2c. What it has:

- `POST /v1/agent/decide` — bearer-token auth, the stateless decide contract, error
  classes, a root `GET /` health line.
- One seeded device token per run: `LACIA_SERVER_TOKEN`, or a random token printed at
  startup.
- **Episode logging** (`LACIA_EPISODES_DIR`, opt-in): one JSON per decide call under
  `episodes/<episodeId>/` — the verbatim request (screen, screenshot as received), the
  prompt built from it, the model's reply, the actions as decided, both latencies, and
  the outcome. Plaintext on purpose for the personal mode; Hosted-mode logging turns into
  Layer B ciphertext at Phase 2d (`HOSTED_LOOP_PLAN.md` §7). Unset means nothing is
  stored. `episodeId` is the client's stable id for the episode; when absent, the request
  id groups a single-step episode.
- The interim engine: the app loop's prompt (byte-identical, extracted; see
  `InterimSystemPrompt.kt`), a non-streaming OpenAI-compatible model call with the app's
  retry semantics (3 attempts, 600 ms / 1 500 ms, status errors never retried), and the
  app parser's batch/truncation semantics.
- The contract test: every fixture under `../contract/agent-decide/v1/fixtures/` runs
  through this real endpoint with the model stubbed — and now also asserts the step was
  logged verbatim.

Marked interim (`HOSTED_LOOP_PLAN.md` §12.4): `InterimPrompt.kt`, `InterimSystemPrompt.kt`,
`Actions.kt`, and the model client in `Model.kt` are replaced by the shared `core/agent`
and `core/llm` code at Phase 1. The contract fixtures are what prove nothing broke in the
swap.

## Run

```
./gradlew :server:test          # tests, no network needed (the model is stubbed)

./gradlew :server:installDist
cd server/build/install/server && bin/server
# or for development: ./gradlew :server:run
```

On this machine the pure-Kotlin JVM module compiles on JDK 21, because Kotlin 2.0.21's
module-graph reader cannot parse the daemon JDK 25's version string ("25.0.4" — an
`IllegalArgumentException` in `CoreJrtFileSystem`), so server-side Gradle invocations pass
the home of the toolchain JDK 21 (auto-downloaded into `~/.gradle/jdks` by the resolver):

```
JDK21=/home/bctnry/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2
./gradlew :server:test -Dorg.gradle.java.home=$JDK21
```

The Android modules are unaffected (AGP compiles them against `android.jar`). This
scaffold applies to every pure-Kotlin JVM module and will be revisited with Phase 1, when
`core/agent` and `core/llm` add more of them — the durable options at that point (Kotlin
2.1+, or a JDK change for the whole build) touch app-visible build behavior and are
therefore coordinated decisions, not server-stream ones.

Environment: `LACIA_SERVER_PORT` (8080), `LACIA_SERVER_TOKEN` (random when absent,
printed), `LACIA_MODEL_BASE_URL`, `LACIA_MODEL_MODEL`, `LACIA_MODEL_API_KEY`. The same
provider presets the app's language-model settings screen holds (ollama-cloud,
ollama-local, any OpenAI-compatible endpoint).

## Try it

```
curl -s http://127.0.0.1:8080/v1/agent/decide \
  -H 'Authorization: Bearer my-token' \
  -H 'Content-Type: application/json' \
  -d @contract/agent-decide/v1/fixtures/tap.json
```

A 401 with `{"error":{"class":"auth"}}` is the token check refusing a wrong bearer; the
fixture's own request body is a valid decide call (the wrapper is a test artifact, so
strip to its `request` value for a hand-run — or trust the contract test, which does the
stripping correctly).
