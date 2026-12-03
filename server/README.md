# Server

The hosted-loop server: it turns an episode step (a goal, the screen, an optional
screenshot) into the next JSON action, so the phone can ask a server for decisions
instead of calling language models itself. `HOSTED_LOOP_PLAN.md` §4 is the design;
`contract/agent-decide/v1/spec.md` is the wire contract this serves.

Status of this directory: the Phase 2a decision API, the 2b accounts skeleton, the 2c
dashboard and subscription-stub work, and the 2d crypto layers (A/B/C) — the server
side of the plan's §7 table is complete. What remains is billing integration on the
subscription stub (open decision 5) and the device side of the crypto layers (onboarding
pairing in the app). What it has:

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
- **Usage metering** (`usage_records`): every store-backed decide call writes one row —
  user and device from the token (never the payload), the provider's token counts when
  it reports them, byte sizes, outcome, model name. The seeded personal token meters
  nothing. This is the input the dashboard's usage table and any Phase 2c billing read.
- **The dashboard console** (served at `/`, bundled in the jar): sign-in with the same
  accounts (HttpOnly session cookie, `users`-backed), self-service sign-up
  (`LACIA_SIGNUP_OPEN`, default open), account deletion (confirm-gated; wipes devices,
  tokens, sessions, pairing codes, usage, subscription and episode artifacts in one
  transaction), devices panel (list, revoke, new pairing code), episodes list / purge /
  zip-export (tenancy-checked against the step index), and a 14-day usage rollup. The
  JSON API lives under `/v1/dashboard/`; no webfonts — system Archivo/Plex Mono stacks,
  matching the site's paper-and-ink palette.
- **The subscription stub** (`subscriptions`): a row per user seeded at creation
  (plan `default`, status `active`) and self-healed on read for pre-existing users.
  The decide path enforces it — a paused owner answers 402 `quota` — and the admin CLI's
  `set-subscription <email> <active|paused>` is the control. Billing integration, real
  plan definitions and the payment provider are the Phase 2c decision still open
  (open decision 5: pooled vs BYO vs both); this stub exists so the enforcement point,
  the metering input and the code path around them are all real today.
- **The credential vault** (Layer C, `Vault.kt`): one saved model config per user
  (`llm_credentials`), AES-256-GCM under a server-held master key (`LACIA_VAULT_KEY` hex
  env, or the auto-generated 0600 `~/.lacia/server-vault.key` file — back it up), stored
  as `v1:<keyId>:<iv>:<ciphertext>` so a rotated or foreign key makes a row *detectably*
  unreadable. The decide path honors a readable personal credential over the server's
  default model, and the metering row names the model actually used. The honest boundary
  stands (§7): this shields credentials from database compromise, not from the operator.
- The interim engine: the app loop's prompt (byte-identical, extracted; see
  `InterimSystemPrompt.kt`), a non-streaming OpenAI-compatible model call with the app's
  retry semantics (3 attempts, 600 ms / 1 500 ms, status errors never retried), and the
  app parser's batch/truncation semantics.
- The contract test: every fixture under `../contract/agent-decide/v1/fixtures/` runs
  through this real endpoint with the model stubbed — and now also asserts the step was
  logged verbatim.
- **Layer A + Layer B** (§7, `KeyExchange.kt`): pairing publishes a per-device Layer A
  public key and accepts the device's Layer B public key; a decide call may arrive as an
  `X-Lacia-Envelope: v1` body (content key sealed in `X-Lacia-Key`) and the response is
  sealed the same way — intermediaries see ciphertext only. Episode artifacts written for
  a device with a Layer B key are sealed per-step to it (the server writes ciphertext it
  cannot open); `X-Lacia-Diagnostics: plaintext` is the explicit per-request opt-out.
  All JDK primitives (X25519 XDH, HKDF from HmacSHA256, AES-GCM).

Dependencies note for the next person: sqlite-jdbc 3.54.x dropped the Linux/x86_64 native
library from its main jar, so the catalog pins 3.47.1.0; bump only after checking the
native directory inside the jar.

Marked interim (`HOSTED_LOOP_PLAN.md` §12.4): `InterimPrompt.kt`, `InterimSystemPrompt.kt`,
`Actions.kt`, and the model client in `Model.kt` are replaced by the shared `core/agent`
and `core/llm` code at Phase 1. The contract fixtures are what prove nothing broke in the
swap.

## The gateway (`/v1/gateway/completions`)

`contract/gateway/v1/spec.md` — the raw completion relay for clients that shape their own
prompts (the phone agent's loop does). A paired device token or the seeded token
authenticates; the body is `{"system": …, "prompt": …, "imageBase64": …?, "requestId": …}`,
the answer is `{"content": …, "promptTokens": …, "completionTokens": …, "latencyMs": …,
"requestId": …}`. Resolution matches the decide path (vault credential → server default);
one model attempt per request, statuses surfaced as `modelError` / `modelUnreachable`
(502), no config as `503 modelConfigMissing`; the loop owns its retry semantics.
Gateway calls are metered (`usage_records`, per call) and logged verbatim under
`episodes/gateway/<requestId>.json` when episode logging is on; Layer A envelopes apply
to paired devices exactly as on decide.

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

Environment:
- `LACIA_SERVER_PORT` (8080), `LACIA_SERVER_TOKEN` (seeded device token; random when
  absent, printed), `LACIA_MODEL_BASE_URL`, `LACIA_MODEL_MODEL`, `LACIA_MODEL_API_KEY`
  (the same provider presets the app's language-model settings screen holds),
  `LACIA_EPISODES_DIR` (opt-in episode logging).
- Accounts (Phase 2b): `LACIA_DB_PATH` (a SQLite file; the personal zero-infra mode) or
  `LACIA_DB_URL` + `LACIA_DB_USER` + `LACIA_DB_PASSWORD` (PostgreSQL; the multi-user
  target). With no database configured the server is single-token and `/v1/pair` answers
  `pairingDisabled`.

## Accounts and the admin CLI

The dashboard (2c) does not exist yet; the accounts layer is drivable from the same
binary against the database above:

```
bin/server add-user <email> [password]       # password printed random when absent
bin/server pair-code <email>                 # 8 chars, single use, 10 minutes
bin/server device-token <email> [name]       # a personal access token for harness/CLI
bin/server revoke-device <token>             # revokes the device token's hash
bin/server list-users                        # email / status / since
bin/server list-devices <email>              # id / name / platform / status / last seen
```

Pairing from any client:

```
POST /v1/pair   { "code": "ABCD2345", "name": "Pixel 6", "platform": "android" }
→ 200 { "deviceId": 7, "deviceToken": "lt_…", "scopes": ["agent:decide", "agent:self"] }
→ 403 { "error": { "class": "pairingRejected" } }   # unknown / expired / already used
→ 404 { "error": { "class": "pairingDisabled" } }   # no database configured
```

Auth on `agent:decide` accepts the seeded static token, or any active, unrevoked device
token in scope; a scope-missing token answers 403 `forbidden`. Both dialects run the same
portable SQL — timestamps as ISO-8601 text, identity columns as the only dialect
difference — and the PostgreSQL smoke test in `AccountFlowTest` runs the identical
user/pair/authenticate/revoke flow against a real server when one is provided
(`-Dlacia.test.postgres.url` or `LACIA_TEST_POSTGRES_URL`).

Dependencies note for the next person: sqlite-jdbc 3.54.x dropped the Linux/x86_64 native
library from its main jar, so the catalog pins 3.47.1.0; bump only after checking the
native directory inside the jar. Note also that `/tmp` on this machine is mounted
`noexec`, which breaks the driver's own native extraction (it extracts into `java.io.tmpdir`
and loads); `Db.kt` extracts the native to `~/.lacia/native-cache/` and points the driver
at it via `org.sqlite.lib.path`. Update that bootstrap when the driver version changes.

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
