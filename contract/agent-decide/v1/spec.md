# Decide contract, v1

The agent decision API between the hosted-loop server (`server/`) and its clients — the
app's hosted decision client, and later the benchmark harness. This directory is the
single sync point between the two workstreams (`HOSTED_LOOP_PLAN.md` §12.3): both sides'
tests consume the same fixtures, and any field change here is a deliberate `protocol`
bump, with spec and fixtures updated together.

Endpoint: `POST /v1/agent/decide`
Auth: a bearer device token (the account layer is `HOSTED_LOOP_PLAN.md` §5; this contract
does not repeat it). Scope: `agent:decide`.

Evolution rule, recorded explicitly so it is not re-decided per change: **adding an
optional field or response member keeps `protocol` at 1**, because existing servers ignore
unknown request fields and existing clients ignore unknown response members — only an
incompatible change (a required field, a removed member, redefined semantics) bumps the
protocol.

## Vocabulary note

The model's own JSON — what the upstream language model answers with — names the action
type `"action"`. The decide response renormalizes to `"kind"`. Every response action
carries `"raw"`, the model's JSON object with newlines stripped, capped at 160 characters;
`raw` is the debugging record, not a data channel — a long action's `raw` can be cut off
mid-field. Known kinds carry their own typed fields (see the table); unknown kinds pass
the model's own scalar fields through unchanged (nested objects and arrays are dropped),
so a client that knows a newer action can execute it without a server release.

## Request fields

| Field | Type | Notes |
|---|---|---|
| `protocol` | integer | 1 |
| `requestId` | string | client-generated; lets the server de-duplicate a retried decide call in its logs |
| `episodeId` | string, optional | client-generated and stable across one episode's steps; groups the server's episode logs. Optional so a single-step caller can omit it |
| `goal` | string | the task, in the user's words |
| `originalUtterance` | string | the user's full spoken sentence (verbatim-value restoration uses it) |
| `today` | string | the client's clock, English format; the date anchor for the whole episode |
| `installedApps` | array of strings | step 0 only; later requests omit it |
| `browsers` | array of strings | step 0 only |
| `step` | integer | 0-based |
| `screen` | string | the screen listing text, as produced by the device |
| `screenshotJpeg` | string or null | base64 JPEG, or null when the device has none |
| `history` | array of strings | the episode's step log tail, as the client keeps it |
| `notes` | string | the episode's scratchpad, as the client keeps it |
| `unchanged` | boolean | whether the screen listing is identical to the previous step's |
| `planItem` | object, optional | the item the client is filling, when the goal decomposes into several. Shape: `{ "name": string, "fields": { field: value, ... }, "index": int, "total": int }`; `fields` ≤ 16 entries, strings capped (name 300, values 400 chars, keys 64); `index` is 0-based, `total` ≥ 1. Malformed or absent means no plan: the server skips plan-aware verification, never errors. Adding this field is a compatible v1 extension (this section is the one place clients may now see it) |

An idempotent repeat of the same `request` must produce the same response; the payload
carries full state, so the server keeps no per-episode state (the reasoning is
`HOSTED_LOOP_PLAN.md` §4, "Why stateless per call").

## Server-side verification (stateless)

When `planItem` is present, the server may judge a save-shaped action in the model's
reply before returning it: one extra model call asks whether the visible form matches
the expected values. A refusal replaces the save action (and everything after it in the
batch) with a `note` carrying the marker `verify: save refused`. The client shows the
note to the model; three refusals end the verification for the episode (the save then
goes through). The same rewrite applies to `done` against artifacts-bearing goals
(`verify: done refused`). Both are fail-open: a verifier that errors or answers
anything unparseable leaves the model's action untouched. Clients must not strip
either marker from notes; the server counts them to bound verification.
Both checks can be disabled per deployment (`LACIA_VERIFY_FORMS=0`, `LACIA_VERIFY_DONE=0`).

## Response, 200

| Field | Type | Notes |
|---|---|---|
| `actions` | array of action objects | possibly empty; see below |
| `rawReply` | string | present only when the model's reply parsed to no actions; omitted otherwise |
| `policyVersion` | string | the server's prompt/policy stamp; tests match on `*` |

## Action objects

Every action carries `"kind"` and `"raw"`; `"note"` appears when the model attached one.
Beyond the common fields, only the kinds' own fields appear — a client maps the object
onto its `Action` defaults. Unknown fields are ignored, so a newer server can extend a
kind without breaking an older client.

| kind | fields |
|---|---|
| `tap` | `x`, `y`, `element` (optional) |
| `click` | `element` |
| `long_press` | one of `x`,`y` or `element` |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `duration_ms` |
| `type` / `insert` | `text` |
| `type_into` | `element`, `text` |
| `set_slider` | `element`, `percent` |
| `scroll` | `element`, `direction` |
| `open` | `app` |
| `open_url` | `url` |
| `open_file` | `name` |
| `read` | `element` |
| `clipboard` | `text` |
| `paste` / `paste_clipboard` | `x`, `y`; `paste` also `text` |
| `set_date` | `month`, `day`, `element` (optional) |
| `vlc_add` | `file`, `playlist` |
| `alarm_set` | `hour`, `minute`, `days` (optional), `vibrate`, `ringtone` (optional) |
| `wait` | `ms` |
| `note` | `text` |
| any action, verified | optional `planVerified: true` — the server's form verifier passed this save against the current `planItem` (or the item's refusal cap was reached); the client uses it to advance its plan item. Optional response member; clients that ignore it lose only plan tracking |
| `ask` | `reply`, `text` (the fallback when the model answered with an empty `reply`) |
| `done` | `reply`, `proof` (optional, on-screen evidence text) |
| `blocked` | `reply` |

Kinds beyond this table pass the model's own fields straight through (strings, numbers,
booleans, nested objects and arrays verbatim; JSON null dropped), with `"action"` renamed
to `"kind"`, plus `raw` for the debugging record. A client that recognises the kind should
build its action from those fields; a client that does not must ignore it, never misread
it. Nested values round-trip, so an action may carry structured payloads (e.g. a `plan`
action with an `items` array).

## Errors

Status plus `{"error": {"class": "..."}}`; `modelError` additionally carries `"hadImage"`.
Statuses: 200 success, 400 `invalidRequest`, 401 `auth`, 402 `quota`, 429 `rateLimited`,
500 `serverError`, 502 `modelUnreachable` / `modelError`.

| class | meaning | client behavior (mirrors the in-app loop) |
|---|---|---|
| `modelUnreachable` | the server could not reach the model at the transport level, after its own 3 attempts (600 ms, then 1 500 ms backoff) | counts as one outage strike; the second consecutive strike fails the episode |
| `modelError` | the model answered with an HTTP status error; the server never retries such an error | with `"hadImage": true`, the client's screenshot flag turns off for the rest of the episode (same coarse rule the in-app loop applies); without an image, it counts as an outage strike |
| `auth` / `quota` / `rateLimited` | access, subscription, or limit rejection | the episode fails with that reason |
| `serverError` | an unexpected server bug, never a model condition | the episode fails; this class exists so a bug is never reclassified as a model condition and mistakenly retried or attributed to the user's key |
| `invalidRequest` | the payload failed server-side shape validation | the episode fails; a contract bug rather than a model problem |

The retry rule that lives in the server, not the client: transport failures get the 3
attempts with backoff; status errors get none. The client retries a decide call only when
it failed at the client→server transport level (the call is idempotent by design); a typed
error response is final.

## Fixtures

`fixtures/*.json`, each holding:

```
{ "name": "...", "request": {...}, "modelReply": "..." | "modelFailure": "...", "expected": {...} }
```

- **Client-side tests** run `request` through a fake HTTP server that answers with
  `expected` (status + body), and assert what their decision object (the `Action` list or
  error) looks like.
- **Server-side tests** stub the model to return `modelReply` — or to fail per
  `modelFailure` — then run `request` through the real endpoint and compare against
  `expected`.
- `"policyVersion": "*"` is the wildcard every test matches with.
- Screenshots in fixtures are base64 of trivial bytes; tests may ignore their content.
  Vision fixtures (a real JPEG that changes an outcome) can be added later without
  breaking this shape.
