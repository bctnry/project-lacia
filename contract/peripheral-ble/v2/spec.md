# Peripheral BLE contract, v2 — automatic voice memo

Recording for the Lacia sidecar: the device watches its microphone, records
**speech, not silence**, and keeps the sessions on its SD card for the phone to
collect. v2 is additive over [`../v1/spec.md`](../v1/spec.md): identities, GATT
core, framing, pairing and the STATE characteristic are unchanged, so a v1 phone
keeps working against a v2 device (it simply ignores the new lines it cannot
parse, and nothing it sends is broken by v2). Read v1 first; this document only
adds to it.

## Capture model

The device gates capture on its microphone's energy, using the same philosophy
as the phone's adaptive VAD:

- **Frames** are 20 ms of 16 kHz mono PCM16.
- An **adaptive noise floor** tracks quiet frames — dropping quickly toward quiet,
  climbing only slowly toward noise — and is **frozen while a session is open**,
  so the threshold cannot drift up under a soft speaker.
- A session **triggers** after 3 consecutive frames more than 8 dB above the
  floor, and **stays open** while frames remain above floor + 4 dB. It **ends**
  after 3.5 s below that hold threshold, which bridges conversational pauses
  (the wrist-worn case puts the microphone at arm's length and adds sleeve and
  movement noise, so the gate is deliberately tolerant). Sessions shorter than
  800 ms are discarded, and a single session is capped at 20 minutes — a sound
  that continues past the cap opens the next session immediately.
- A **2-second pre-roll ring** in PSRAM is written into the session first, so
  speech that started just before the trigger is not lost.
- While no session is open, **nothing is written to storage**.

Silence therefore costs no storage; the only continuous cost is the microphone
chain and the slow BLE link.

## Sessions

One file per session, RIFF/WAVE, PCM16 16 kHz mono, named `r<id>.wav` where
`<id>` is the device-monotonic session number (8 digits, zero-padded). Device
path: `REC/r00000042.wav` under the SD mount point. Start time comes from the
device clock, which the app sets with `@@LACIA:TIME`; sessions created before
any `TIME` keep `startUtc = 0` (the phone must not treat 0 as a valid date).

The device keeps an index (`REC/index.txt`) of
`id|startUtc|durationMs|bytes|synced`. **`synced` is only ever set by the
phone** through `SYNCED:<id>`, and is what makes a session cheap to evict.

## Retention

When free space drops below 256 MB, the device deletes the **oldest synced
sessions first**; only when no synced session remains does it delete the oldest
unsynced one (and reports that in the log and on the next connection). Recording
never stops because the card is full — the newest audio survives, the oldest
memory is lost.

## New GATT piece

`9E450004-EA8F-4821-B79A-D0D6FCAC2BB0` — **TRANSFER**, notify only. Binary
frames, one session chunk per notification:

| Bytes | Field |
|---|---|
| 4 | session id, little-endian |
| 4 | file offset, little-endian |
| 2 | payload length, little-endian |
| ≤224 | PCM payload |

The receiver reassembles by `(id, offset)`; chunks arrive in order but the
header makes order irrelevant. A phone must subscribe to TRANSFER's CCCD before
requesting a session.

## Control additions (CONTROL characteristic)

| Line | Meaning | Response |
|---|---|---|
| `@@LACIA:REC:ON` / `REC:OFF` | enable/disable the gate | a `REC` event |
| `@@LACIA:BEEP` | play a short tone (bring-up and pairing feedback) | acoustic |
| `@@LACIA:LIST` | list sessions | one `SESSION` event per session, then `LIST_END` |
| `@@LACIA:SESSION_REQ:<id>:<offset>` | stream the file from offset through TRANSFER until EOF | TRANSFER chunks, then `SESSION_END` |
| `@@LACIA:DELETE:<id>` | delete a session (storage management) | `DELETED:<id>` |
| `@@LACIA:SYNCED:<id>` | the phone has the session safely; it may be evicted | `SYNCED:<id>` |

## Event additions (STATE characteristic)

| Line | Meaning |
|---|---|
| `@@LACIA:REC:<state>:<freeKB>` | capture state `listening`/`recording`/`off`/`fault` and free SD KiB; emitted on subscribe, on every state change, and with the 30-second heartbeat |
| `@@LACIA:SESSION:<id>:<startUtc>:<durMs>:<bytes>:<synced>` | one session; `synced` is `1`/`0` |
| `@@LACIA:LIST_END:<count>` | end of a `LIST` reply |
| `@@LACIA:SESSION_END:<id>` | end of a `SESSION_REQ` transfer |
| `@@LACIA:DELETED:<id>` | delete confirmation |

The v1 `@@LACIA:STATE:…` line is unchanged, byte for byte.

## What v2 does not do

No live streaming (transfer is file-based, resumable), no on-device
compression (raw PCM on the card; transcoding is the phone's job), no
multi-connection, no recording while the gate is off, no deletion of a session
the phone has not acknowledged beyond the retention rule above.
