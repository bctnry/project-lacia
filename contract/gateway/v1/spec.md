# Gateway contract, v1

The raw completion relay for clients that already shape their own prompts — the phone
agent's loop builds its per-step prompt, screenshots and all, and routes it through the
hosted server so the server holds the model keys, meters every call, and keeps the
verbatim log. The agent `decide` contract (`../agent-decide/v1/`) stays the structured
observation surface; this one is deliberately dumber.

Endpoint: `POST /v1/gateway/completions`
Auth: a bearer device token, or the seeded token (same authorization as decide;
scope `agent:decide`).

## Request

| Field | Type | Notes |
|---|---|---|
| `system` | string | the caller's system prompt, forwarded verbatim |
| `prompt` | string | legacy single-prompt field, forwarded when `messages` is absent |
| `messages` | array, optional | conversation turns: `{role: user\|assistant, content, imageBase64?}`; when present, these are forwarded instead of `prompt` |
| `tools` | array, optional | OpenAI tool schemas, forwarded verbatim; the model may answer with a tool call instead of text |
| `temperature` | number, optional | per-call sampling temperature; the server default applies when absent |
| `think` | boolean, optional | per-call reasoning toggle, forwarded when the provider understands it |
| `imageBase64` | string, optional | legacy single-prompt JPEG, forwarded as a data URL when `messages` is absent |
| `requestId` | string, optional | echoed back and used for logging; the header `X-Lacia-Request-Id` is honored the same way |

Transport encryption uses the same `X-Lacia-Envelope: v1` / `X-Lacia-Key` headers as
decide, with the content key sealed to the device's Layer A pairing key (§7).

## Response, 200

| Field | Type | Notes |
|---|---|---|
| `content` | string | the provider's completion text, verbatim (empty when the reply is only a tool call) |
| `toolCalls` | array, optional | `{name, arguments}` entries, arguments as the provider's raw JSON string; absent when the model answered in prose |
| `promptTokens` / `completionTokens` | integer or omitted | the provider's usage block, when it reports one |
| `latencyMs` | integer | the gateway's model-call duration |
| `requestId` | string | echo |

## Errors

- `502 modelError` (+ `hadImage`) — the provider answered with an HTTP status error; the
  gateway makes **one** model attempt per request and retries nothing (the calling loop
  owns the 3-attempt retry semantics).
- `502 modelUnreachable` — transport failure reaching the provider.
- `503 modelConfigMissing` — no vault credential for the device's user and no server
  default configured.
- `400 invalidRequest` — a malformed body, or a client without a Layer A key sending a
  sealed envelope.

## What this does not do

No conversation state — the client sends the turns it wants considered in `messages` —
no prompt policy (the caller's prompts and tools are forwarded verbatim), and no
retries. Episode grouping is per call (`requestId` is the episode id of the metering
row); the client's own loop holds the episode structure.
