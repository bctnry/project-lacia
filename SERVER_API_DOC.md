# SERVER_API_DOC — how the app client talks to the hosted-loop server

Audience: whoever implements the phone side (onboarding pairing, the decision client,
crypto envelopes). The *canonical* wire definitions are the versioned specs in
`contract/agent-decide/v1/spec.md` and `contract/gateway/v1/spec.md`, and the operational
details live in `server/README.md` — this document is the client-side walk-through of
all three, with worked examples. Nothing here requires the dashboard: a paired device is
a first-class client, and the dashboard is only where its pairing code comes from.

**Live deployment (2026-12-04): `https://lacia.canton.graphics`** — TLS via Let's
Encrypt (valid to 2027-03-03, auto-renewing); nginx on 443 serves the public static site
at `/` and proxies `/v1/`, `/console`, `/admin`, and `/health` to the app, which listens
on 127.0.0.1 only. `http://…` 301s to `https://…`. The bench machine's
`local.properties` already carries the gateway as this URL, so the app's next build
speaks TLS automatically (a valid certificate — no pinning needed).

Accounts now carry **tiers** (daily model-call quotas — `free/standard/pro/bench`
shipped, `free` the starting tier) and a dashboard **admin role** (users table,
tier management, sign-up switch); new accounts self-register in the console's
sign-up panel or `POST /v1/dashboard/signup`. §5 and §6 carry the details; the
decide path answers `402 quota` when an account's tier quota is used up for the day.

---

## 0. The two credential types, and which one the app should use

| Credential | Who holds it | How it is born | Use |
|---|---|---|---|
| **Seed token** | printed by the server at setup | `LACIA_SERVER_TOKEN(_FILE)` env | operator/testing only — never ship to devices |
| **Device token** | the paired device | the pairing flow below | **what the app stores and sends** (`Authorization: Bearer …`) |

Device tokens are stored server-side only as SHA-256 hashes, scoped to `agent:decide`
(+ `agent:self`), revocable per device from the dashboard. Losing a phone = revoking one
token; no password involved anywhere in the client.

## 1. Pairing — once per device (the onboarding step)

The user creates a code in the dashboard's *"New pairing code"* button (or
`bin/server pair-code <email>`): **8 characters, single use, ~10 minutes**, from an
alphabet without I/O/0/1. On the device, the flow is one POST plus two key decisions:

```
POST /v1/pair
{ "code": "ABCD2345",
  "name": "Pixel 6",
  "platform": "android",
  "layerB": { "pub": "<base64url, 32 bytes — OPTIONAL, see Layer B>" } }

200 → { "deviceId": 7,
        "deviceToken": "lt_<base64url>",     ← store this (private prefs / Keystore)
        "scopes": ["agent:decide", "agent:self"],
        "layerA": { "pub": "<base64url, 32 bytes>",   ← keep for Layer A envelopes
                    "curve": "x25519" } }

403 { "error": { "class": "pairingRejected" } }   ← unknown / expired / already used
404 { "error": { "class": "pairingDisabled" } }   ← server has no accounts store
429 { "error": { "class": "rateLimited" } }       ← 10 rejects per address per 10 min
```

Client rules:

- **Generate the Layer B keypair on-device and keep the private half in the Android
  Keystore.** Only the public half (32 bytes, X25519, little-endian raw) goes in
  `layerB.pub`. From this point on, the server writes episode artifacts **sealed to that
  key — the server itself cannot read them back**. There is no way to re-read server-side
  artifacts later without exporting the device key, so treat it as unrecoverable.
- Store `deviceToken` and the server's `layerA.pub` alongside it (private prefs;
  the token value is the credential, treat it like a key).
- There is **no refresh flow**: the device token is long-lived and dies by revocation.
- Wrong code? `pairingRejected` — surface "code invalid, expired or already used"; do
  NOT distinguish server-side causes (the server deliberately doesn't).

## 2. The decide API — the end-state client: send observations, get actions

Once Phase 1's decision mode is in the app, the per-step question "what now?" goes to
`POST /v1/agent/decide`. The app sends the **structured observation** — never a built
prompt — and the server owns the prompt text, the model call, the parsing, and the
episode log. Request (contract v1):

```json
{ "protocol": 1,
  "requestId": "<uuid, per step>",
  "episodeId": "<uuid, stable across the episode>",     // optional; groups server logs
  "goal": "Open VLC and create a playlist called Late Night",
  "originalUtterance": "帮我在 VLC 建一个叫 Late Night 的播放列表",
  "today": "Thursday, December 3, 2026",                // device clock — the date anchor
  "installedApps": ["VLC", "Files"],                    // step 0 only; omit later
  "browsers": ["Chrome"],                               // step 0 only
  "step": 3,
  "screen": "app=org.videolan.vlc\n[1] TextView …",
  "screenshotJpeg": "<base64 or null>",
  "history": ["step 1: {…} -> ok", …],                  // the loop's own tail (≤240 lines)
  "notes": "…",                                         // the loop's scratchpad (≤12000)
  "unchanged": false }
```

Response `200`:

```json
{ "actions": [ { "kind": "tap", "x": 540, "y": 1800, "element": "New playlist",
                 "note": "…", "raw": "{\"action\":\"tap\",…}" } ],
  "policyVersion": "…",
  "rawReply": —omitted when the model reply parsed— }
```

`actions` matches the loop's existing `Action` vocabulary (`kind` + per-kind fields —
`contract/agent-decide/v1/spec.md` holds the full table). Batch semantics are the loop's
current ones: up to 4 per reply, cut at the first `done`/`blocked`, extras run in order;
empty `actions` + present `rawReply` = the model answered unparseably, which the loop
treats exactly as it treats a bad reply today (`badReplyStreak`).

**Error classes and what the loop must do with them** — the mapping table that keeps a
hosted run indistinguishable from a direct run:

| Response | Meaning | Client behavior (mirrors the in-app loop) |
|---|---|---|
| `502 modelError` (+`hadImage`) | the provider answered with an HTTP status error | `hadImage: true` → turn the screenshot flag off for the rest of the episode, continue text-only; `hadImage: false` → counts as an **outage strike** |
| `502 modelUnreachable` | server could not reach the provider after its own 3 attempts | one **outage strike**; two consecutive strikes fail the episode |
| `402 quota` | the account's tier daily quota is used up | fail the episode with that reason |
| `401 auth` / `403 forbidden` | token invalid / scope missing | re-pair, never retry |
| `429 rateLimited` | pairing/login limiter only (not decide) | n/a for decide |
| `400 invalidRequest` | your payload failed shape validation | a client bug — fix it, never retry |
| `500 serverError` | an unexpected server bug | fail the episode; do not reclassify |

Retry ownership: the **server** retries the provider (3 attempts, 600 ms / 1 500 ms,
status errors never retried). The client retries nothing on typed errors; a
transport-level failure (client↔server) is safe to retry because the call is idempotent
(full state + `requestId`).

## 3. The gateway — what the app uses today (the zero-refactor path)

While the loop still builds its own prompts, `POST /v1/gateway/completions` behaves as
"the provider, but on the server": raw completion in, raw completion out, the server
resolves the model per account (vault credential → server default), meters it, and logs
it. `HostedLlmClient` (in `core:router`) implements this as an `LlmClient`, so the loop
and test rig can't tell it apart:

```
POST /v1/gateway/completions
{ "system": "<the caller's system prompt>",
  "messages": [ { "role": "user", "content": "first turn" },
                { "role": "assistant", "content": "…" },
                { "role": "user", "content": "next turn",
                  "imageBase64": "<base64 or omit>" } ],
  "tools": [ { "type": "function", "function": { "name": "timer", … } } ],
  "temperature": 0.0,
  "think": true,
  "requestId": "<uuid>" }
Authorization: Bearer <device token>

200 → { "content": "…",                    ← empty when the reply is only a tool call
        "toolCalls": [ { "name": "timer", "arguments": "{\"seconds\":60}" } ],
        "promptTokens": 5, "completionTokens": 3,
        "latencyMs": 4312, "requestId": "…" }

502 → { "error": { "class": "modelError" | "modelUnreachable", "hadImage": … } }
503 → { "error": { "class": "modelConfigMissing" } }      ← no per-account credential
                                                            and no server default key
```

`system` + `prompt` + `imageBase64` remain accepted for the older single-turn shape;
`messages` supersedes them when present. `HostedLlmClient` sends both, so a newer app
still works against an older gateway (text only, tools dropped) and an older app keeps
working against this one. Tool calls arrive as `LlmDelta.ToolCall`; text arrives as one
`LlmDelta.Text`; status errors → `IllegalStateException`; transport → `IOException`.
**The loop keeps its own retries** — the gateway makes one provider attempt per call.
Each call is metered and logged (`episodes/gateway/<requestId>.json` when episode
logging is on); there is no episode grouping — the caller holds the structure.

## 4. The crypto layers (§7) — how a client participates

With TLS live, **payload confidentiality in transit is already covered for plain
clients** — the remaining value of Layer A is defense in depth: payloads stay
sealed past the TLS terminator (invisible to the proxy process, its logs, and
anything nginx shares a host with). Nothing changes for a client that skips it.


- **Layer A, in transit (optional, additive).** Sealed calls keep intermediaries — even
  the TLS terminator — out of the payload. After pairing you hold the server's Layer A
  public key. Per call:
  1. generate a fresh 32-byte content key;
  2. seal it to the server's key: ephemeral X25519 keypair → ECDH → HKDF-SHA256
     (info `"lacia-layer-v1"`) → AES-256-GCM; blob = `ephemeralPub(32) || iv(12) || ct`;
  3. send headers `X-Lacia-Envelope: v1` and `X-Lacia-Key: <base64url blob>`, body =
     `{"v":1,"iv":"<b64u>","ct":"<b64u>"}` over the JSON bytes;
  4. the 200 response body is the same envelope under the same key.
  Wrong-recipient keys answer `400 invalidRequest`. Seed-token callers cannot seal
  (paired devices only).
- **Layer B, artifacts at rest.** Already taken care of by `layerB.pub` in the pairing
  request (§1): server-side episode artifacts are sealed to it per-step, and `X-Lacia-
  Diagnostics: plaintext` per request is the explicit opt-out for reproducing a bug.
- **Layer C, model credentials.** Saved per account in the dashboard's Language-models
  panel; the decide path and the gateway both route through it automatically. A client
  does nothing — but note the decide/gateway resolution order: **account credential →
  server default**, and `modelConfigMissing` means neither exists.

## 5. Limits, errors, and endpoints at a glance

| Thing | Value |
|---|---|
| Max request body | 25 MB (413 beyond) |
| Decide input caps | goal ≤ 4096 chars, screen ≤ 200 000, history ≤ 240×4 000, notes ≤ 12 000, installedApps ≤ 512, ids ≤ 128 |
| Unauthenticated limiter | pairing + login: 10 failures / 10 min per address → `429 rateLimited` |
| decide rate | bounded only by the account's tier quota (`402 quota` when exhausted, per UTC day; `bench:3, free:200, standard:2000, pro:20000` shipped) |
| Timeouts | server model call up to 180 s; client read timeout 90 s recommended |

All surfaces: `/v1/pair`, `/v1/agent/decide`, `/v1/gateway/completions`,
`/v1/dashboard/*` (accounts+console — a client never needs these), `/health`.
`/v1/dashboard/signup-info` is public and harmless if you ever want to render tier info.

The web UI has **two separate pages under the public site**: `/console` is the user
console (account, tier/quota, devices and pairing codes, language-model panel, usage, episodes with download/purge);
`/admin` is the administration console. Its **Accounts** tab holds the accounts table
with tier/role selects, pause/activate, the sign-up switch, and per-day step totals; its
**Server** tab holds the deployment-wide settings that used to be env-only: the server
default model (save, test, revert to the environment), the tier plan and default tier,
and a read-only view of the port, bind address, database, episodes directory, worker
count, proxy flag, token source, and vault-key source. The admin page is role-gated
twice: its script refuses to render for a non-admin session, and every
`/v1/dashboard/admin/*` endpoint re-checks `role` against the store per request.
Every admin control writes immediately and reports the outcome in a toast; a failed
write re-reads the store so the table never shows a value the server refused, and
**Reload from server** re-reads on demand. The sign-up switch is a stored knob and is
authoritative: `LACIA_SIGNUP_OPEN` only seeds it while the knob is unset, and a flip
applies on the next request with no restart.

## 6. Testing locally without touching production

- Run a server from the worktree: `server/build/install/server/bin/server` with env
  (`server/README.md` documents every variable); `LACIA_SERVER_TOKEN=<anything>` gives a
  seed token to point fixtures at.
- The contract fixtures (`contract/agent-decide/v1/fixtures/*.json`) are both sides'
  shared test inputs — the server tests replay them against the real endpoint; the app
  client's tests should consume the same files.
- **Live-instance facts (2026-12-07):** `https://lacia.canton.graphics` — Let's Encrypt
  TLS with automatic renewal; nginx serves the public site at `/` and proxies `/v1/`,
  `/confirm`, `/console`, `/admin`, and `/health` to the app on 127.0.0.1:8080. The
  dashboard admin account is `operator@lacia.local` (credentials in a 0600 file on the
  box, `~/lacia/etc/dashboard-credentials`). Email confirmation is **enabled** via
  Resend (`LACIA_EMAIL_API_KEY`, from `Lacia <no-reply@lacia.canton.graphics>`).
- Sign-up is **closed** on the live instance — the admin panel's switch reopens it
  without a restart. Tiers shipped `free/standard/pro/bench` with `free` as the starting
  tier (`402 quota` once a day's 200 steps are used).
- Model credentials resolve in this order: the device owner's personal vault entry, then
  the **server default** (admin console → Server → Save, or `LACIA_MODEL_*` in the env as
  the fallback), then nothing. With nothing at all, model calls answer
  `503 modelConfigMissing`; a credential pointing at a provider that rejects or does not
  answer gives `502 modelError`/`modelUnreachable`. The Server tab stores the key
  encrypted under the vault master key, like personal credentials; **Revert to
  environment** deletes the stored value without a restart.
- Tiers are editable on the same tab (`name:quota`, `-1` unlimited, plus the default
  tier). Saving applies the new quotas from the next request; an account whose tier was
  removed resolves to the default tier instead of breaking.

  From the live vault instead of the env: dashboard → **Language model** → base URL +
  model + key → **Test** → Save; the gateway and the decide path pick it up on the next
  call (the panel's **Test** performs one real tiny completion before anything saves).

## 7a. Account creation and email confirmation

When the deployment has an email sender configured (`LACIA_EMAIL_API_KEY`), an account
exists in two states: created-but-unconfirmed and confirmed.

```
POST /v1/dashboard/signup   { "email": "you@example.com", "password": "…" }
200 → { "email": "you@example.com", "verificationRequired": true }   ← no session cookie
```

A confirmation email is sent with a single-use link valid for 24 hours:

```
https://lacia.canton.graphics/confirm?token=<raw token>
```

The `/confirm` page posts the token to the API and, on success, signs the browser in:

```
POST /v1/dashboard/confirm-email   { "token": "<raw token>" }
200 → { "verified": true, "email": "you@example.com" }   + lacia_session cookie
400 → invalidToken   (unknown, already used)
400 → expiredToken   (older than 24 hours)
```

Until confirmation, `POST /v1/dashboard/login` answers `403 emailUnverified`; the
password is correct but no session is issued. The device cannot pair before that, because
pairing codes come from an account session.

Re-sending:

```
POST /v1/dashboard/resend-confirmation   { "email": "you@example.com" }
200 → { "sent": true }
```

The answer is identical for unknown, already-verified, and unverified addresses — no
account oracle. Resending replaces the previous link (old tokens stop working). Requests
are rate-limited per caller address. A provider failure during signup is
`502 emailFailed` and the account is deleted, so there is no unconfirmable half-account.

On a deployment **without** `LACIA_EMAIL_API_KEY`, signup behaves as it did before:
`200` with a session, no confirmation. The live deployment has it enabled, so the app's
CREATE ACCOUNT path stops at "check your email" and resumes at sign-in after the link is
opened. The admin console shows a **verified** column per account.

### Changing the address

A signed-in account can move to a new address; the change is two-step and the old
address stays valid until the new inbox confirms.

```
POST /v1/dashboard/change-email        (session cookie)
{ "newEmail": "new@example.com", "password": "current password" }
200 → { "sent": true, "email": "new@example.com" }
403 → auth            (wrong current password; nothing is sent)
409 → emailTaken      (another account already has it)
400 → invalidRequest  (bad address, or same as the current one)
429 → rateLimited
502 → emailFailed
```

The message contains `/confirm?mode=email-change&token=…` and states that the current
address remains in force until it is opened. Confirmation is public (the link may be
opened in any browser):

```
POST /v1/dashboard/confirm-email-change   { "token": "<raw token>" }
200 → { "changed": true, "email": "new@example.com" }
409 → emailTaken   (someone claimed the address while the link waited)
400 → expiredToken | invalidToken
```

A second request invalidates the previous pending link. The account's `email_verified`
flag is already true, so no second verification is required. The app's signup dialog is
the only app-side surface for this; address changes are made in the console, where the
password can be re-entered.

The `/confirm` page and the API both live on the app; nginx proxies `/confirm` to it
alongside `/v1/`, `/console`, `/admin`, and `/health`.

## 8. Settings and personas sync (paired devices)

Both are account-scoped libraries that every device paired to the account reads and
writes with its normal device token (scope `agent:self`). Neither uses the dashboard
session — the phone talks to these directly.

### The fresh-install bootstrap: `GET /v1/sync`, `POST /v1/sync`

One request for everything the app needs before its first frame: account summary, the
shared settings map, the persona library, and the server's capability names.

```http
GET /v1/sync
Authorization: Bearer lt_…
```
```json
{
  "account": { "email": "you@example.com", "role": "user", "tier": "free",
               "status": "active", "dailyQuota": 200, "usedToday": 3 },
  "device":  { "id": 7, "scopes": ["agent:decide", "agent:self"] },
  "settings": { "language": "ja", "tts.rate": 1.1 },
  "settingsUpdatedAt": "2026-12-07T04:10:00Z",
  "activePersona": "Night owl",
  "personas": [ { "id": 2, "name": "Night owl", "prompt": "…",
                  "updatedAt": "2026-12-06T18:00:00Z" } ],
  "server": { "policyVersion": "interim-1", "decide": "v1",
              "decidePath": "/v1/agent/decide", "gatewayPath": "/v1/gateway/completions" }
}
```

`POST /v1/sync` takes the same request with an optional body:

```json
{ "settings": { "language": "zh-Hans", "assistant.language": "zh-Hans" },
  "personas": [ { "name": "Night owl", "prompt": "Be terse after midnight." } ],
  "activePersona": "Night owl" }
```

The settings are **defaults, not overrides**: the server inserts only keys that do not
exist yet and leaves every existing value alone. That is the fresh-install case — the
language chosen during onboarding becomes the account default only if no device has set
one.

`personas` **uploads**: each entry creates the persona if the name is new, or replaces
the prompt if the account already has that name. Identity is the name, matching the
library's uniqueness rule. Limits: 32 personas per request, name ≤ 64 characters, prompt
≤ 16 KiB; duplicate names inside one request are `400 invalidRequest`. There is no
delete in this endpoint — personas are removed in the dashboard, which is the editor of
record.

`activePersona` is validated against the library **after** the upload, so a brand-new
persona and its selection can arrive in the same call. `null` clears the selection; an
unknown name answers `400 unknownPersona`. Validation happens before any write, so a
rejected request changes nothing.

The app's sequence on a fresh install: send the locally chosen language as the seed,
upload any personas created locally, send the local active persona name if there is one,
then apply the returned library and settings. Uploaded local personas come back as
server personas; the phone drops its local copy so the library has one row per name and
the account owns it. Personas created while unpaired stay local until the first sync.
The account's selection is applied only when the device has no active persona or its
current one is server-sourced, so a device-local choice is not silently overwritten.

If a stored selection's persona is renamed or deleted, `GET /v1/sync` answers
`"activePersona": null` rather than a dangling name; renaming it back restores the
selection. The response is the full payload after any writes.

### Settings: `GET /v1/settings`, `POST /v1/settings`

```http
GET /v1/settings
Authorization: Bearer lt_…
```
```json
{
  "settings": { "language": "ja", "tts.rate": 1.1, "speech.brief": true },
  "updatedAt": "2026-12-07T04:10:00Z"
}
```

```http
POST /v1/settings
Authorization: Bearer lt_…
Content-Type: application/json

{ "settings": { "language": "zh-Hans", "tts.rate": null } }
```

The response is the full map after the write, same shape as `GET`. A `null` value
deletes that key; every other value is an upsert. Rules:

- Keys are `[a-z0-9][a-z0-9_.-]{0,63}` — pick stable names (`language`, `tts.rate`,
  `speech.brief`); the server does not interpret them.
- Values are JSON scalars: string, number, or boolean. Nested objects and arrays are
  rejected, because a settings map is not a document store.
- At most 128 keys per request, each value at most 8 KiB, request body at most 64 KiB.
- Conflict policy is **last write wins per key**, with a server timestamp. `updatedAt`
  advances on any change, deletions included, so polling can trust it as a "has anything
  changed" marker. Two devices
  editing the same key race; the later write is what remains. That is acceptable for
  settings, which one person edits occasionally — it is not a merge protocol.
- The map belongs to the account, so every device paired to it sees the same values.
  Deleting the account deletes the rows.

Suggested language key: `language`, carrying exactly the tags the onboarding screen
offers (`en`, `ja`, `ko`, `yue`, `zh-Hans`, `zh-Hant`). The app is the authority on
when to push and pull; the server only stores. A device should pull at login (right
after pairing) and push on a local change; on the first sync, pushing the local value
before pulling avoids a stale server value overwriting a deliberate recent choice.

### Personas: `GET /v1/personas`

The per-account persona library is read-only over this endpoint; the dashboard's
Personas tab and `POST /v1/sync` edit it. It returns
`{ "personas": [ { "id", "name", "prompt", "updatedAt" } ] }`.
The phone stores the list locally and keys its active choice by name, not by id.

Both endpoints answer `401 auth` without a valid device token and `404
dashboardDisabled` on a personal-mode server with no accounts database.

## 7. Security posture, in one paragraph

TLS is live (`https://lacia.canton.graphics`, Let's Encrypt, auto-renewing) and the raw
app port is loopback-only — a network observer can watch transport bytes, but the
bearer and payloads ride inside TLS; Layer A remains worthwhile as defense in depth
(it keeps payloads hidden even from the TLS *terminator*, nginx, its logs, and any
future stack behind it) and turns on with the phone-side pairing step. The token is
scoped to agent calls only; the dashboard, vault, and admin sit behind HttpOnly,
`SameSite=Lax`, now-`Secure` cookie sessions a device never touches; login and pairing
are failure-limited; server logging never prints token values; body caps bound abuse.
Full audit trail: `HOSTED_LOOP_PLAN.md` (§7, the 2026-12-03 audit table and the
2026-12-04 deployment section).
