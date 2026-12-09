# Peripheral BLE contract, v3

Everything in [v1](../v1/spec.md) and [v2](../v2/spec.md) still holds; v3 adds what a
peripheral *is* (capabilities) and the one thing the app must be able to tune before it
can trust a device's audio (input gain), plus the calibration clip that tuning needs.
A v2 device that never sends these fields is still a valid peer: every addition here is
an extra field or an extra command, never a change to an existing one.

## Capabilities

The STATE line (v1) grows a seventh field:

```
@@LACIA:STATE:<kind>:<battery>:<charging>:<uptime>:<fw>:<capabilities>
@@LACIA:STATE:sidecar:87:1:3600:0.1.0:audio.playback,audio.capture
```

- `<capabilities>` is a comma-separated list of tokens, or empty for "none declared".
- A six-field STATE line (v2 and earlier) means **no capabilities declared**.
- Tokens are `domain.action`, lowercase ASCII, no `:`, `,` or whitespace.
- An app **ignores tokens it does not know** and must not infer abilities from the
  device kind or name. This is the whole point: the next peripheral is a speaker with a
  different kind string, and the app still works.

Registry (v3). Two capabilities exist, and each is a *thing the device can be asked to
do for the app*, not a piece of hardware it happens to contain:

| Token | Meaning |
|---|---|
| `audio.playback` | On command, the device produces sound the user can hear (chime, or app-supplied PCM). |
| `audio.capture` | The device can capture audio and hand it to the app, live or as a finished clip. |

There is deliberately no separate "microphone" capability. A microphone that cannot
deliver audio to the app is not something the app can use, and a device that can deliver
audio without a microphone (a line-in, a file) is still `audio.capture`. Whether the
audio arrives live or as a clip is a *transport* difference; it belongs in the transfer
section, not in the capability name. A future `audio.capture.stream` sub-capability can
be added without redefining this one.

Consequences the app enforces:

- No `audio.capture`: no calibration, no recordings section, whatever the kind says.
- `audio.playback` gates nothing in the app today. Calibration's volume reference is
  the **phone's** media stream, because that is where the user judges recordings and
  the only chain every peripheral — including a microphone-only one — shares. The
  capability stays in the registry for devices that take prompts or play audio on
  command; an app that needs that will ask for it explicitly.

## Input gain

Calibration needs to change the device's microphone gain while it runs, so gain is a
runtime value with a range, not a firmware constant.

| Direction | Line | Meaning |
|---|---|---|
| app → device | `@@LACIA:GAIN?` | ask |
| app → device | `@@LACIA:GAIN:<db>` | set total input gain, `0 ≤ db ≤ 60` |
| device → app | `@@LACIA:GAIN:<total>:<min>:<max>` | current value and the range it may take |

- `<db>` is the **total** input gain in dB, integer. The device splits it internally
  between analog PGA (in the codec's own steps) and digital gain; the app never sees
  that split and must not assume a step size.
- The device persists the value (NVS) and applies it on every boot.
- Out-of-range or malformed `GAIN:<db>` is answered with `@@LACIA:ERR:gain` and no change.
- The value is reported on request; the device also includes it in the calibration
  events below so the app's slider cannot drift from the device.

Peers that do not implement `GAIN` answer `@@LACIA:ERR:unknown` (v1 behaviour); the app
then offers calibration read-only and says the device cannot be tuned.

## Calibration clip

A calibration clip is one fixed-length recording of whatever the microphone currently
hears, independent of the session library: it is not indexed, not listed, not synced,
and never appears in the recordings folder on the phone.

| Direction | Line | Meaning |
|---|---|---|
| app → device | `@@LACIA:CAL` | record `CAL_SECONDS` (5 s) right now |
| device → app | `@@LACIA:CAL:RECORDING` | accepted, capture started |
| device → app | `@@LACIA:CAL:READY:<bytes>` | clip finished, `<bytes>` is the WAV size |
| app → device | `@@LACIA:CAL_REQ:<offset>` | stream the clip from `<offset>` over TRANSFER |
| device → app | `@@LACIA:CAL_END:<bytes>` | the clip has been streamed to the end |

- The clip is stored at `REC/cal.wav` (PCM16 16 kHz mono, RIFF header like a session).
  A new `CAL` overwrites it.
- `CAL` while another `CAL` is running, or during a session transfer, is answered
  `@@LACIA:ERR:busy`.
- `CAL_REQ` frames use the v2 TRANSFER layout with the reserved id
  **`0xFFFFFFFF`** (`4294967295`), which no session id can take (session ids start at 1
  and are 8-digit filenames). Offsets are byte offsets into the whole file, header
  included, exactly like `SESSION_REQ`.
- `CAL_REQ` is refused (`ERR:no_clip`) when no clip exists yet.
- The clip is not deleted by the device; it is overwritten by the next calibration and
  removed by the retention pass along with the sessions when space is short.

Calibration is a loop the app owns, not a mode the device holds:

1. `CAL` → `CAL:READY` → `CAL_REQ:0` … `CAL_END` → the app plays the clip.
2. The user moves the gain slider → `GAIN:<db>` → repeat 1 and compare.
3. When it sounds right, the value stays: the device has persisted each `GAIN`.

Nothing about the loop binds the app to a session: a device may implement `CAL` with a
totally different microphone chain and the app cannot tell.
