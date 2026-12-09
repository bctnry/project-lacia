# Peripheral BLE contract, v1

How the Lacia Android app (central) talks to a Lacia hardware peripheral (peripheral)
over Bluetooth LE. The first concrete peer is the ESP32-S3 sidecar
(`firmware/waveshare-amoled-1.8-v2/`), which advertises over plain BLE before any
recording capability exists. The contract is written so later peripherals — the
always-on recorder among them — can speak it unchanged: a device declares its kind and
capabilities in its state line instead of expecting the app to know its model number.

Versioning follows the other contracts here: `v1/` is frozen; additive changes that
keep v1 peers working bump to `v2/` with its own directory.

## Identities

| UUID | Role |
|---|---|
| `9E450001-EA8F-4821-B79A-D0D6FCAC2BB0` | Lacia Peripheral service (the only one scanning filters on) |
| `9E450002-EA8F-4821-B79A-D0D6FCAC2BB0` | CONTROL (app → device writes) |
| `9E450003-EA8F-4821-B79A-D0D6FCAC2BB0` | STATE (device → app notifications) |
| `9E450004-EA8F-4821-B79A-D0D6FCAC2BB0` | reserved for audio; not in v1 GATT (see below) |

The base `9E45xxxx-…-D0D6FCAC2BB0` was minted randomly for Lacia and deliberately does
not extend the Nordic UART Service base (`6E40…`), which custom firmware the world over
already claims. The three standard services Device Information (0x180A) and Battery
(0x180F) are also present; they are discovered, never hard-coded by UUID alone.

## Advertising

- Complete local name: `Lacia Sidecar` (any peripheral may differ, but it starts with
  `Lacia `).
- The adv packet carries the Lacia Peripheral service UUID (complete 128-bit), flags
  general discoverable + BR/EDR unsupported; the scan response carries the name. An app
  scan can therefore filter on the service UUID and never needs to parse the response.
- Interval 100–150 ms, public address.
- The device re-advertises immediately on disconnect and whenever advertising completes,
  and never scans or connects on its own (peripheral only, `MAX_CONNECTIONS = 1`).

## Pairing and bonding

Just Works (I/O capability NO_INPUT_NO_OUTPUT), LE Secure Connections, bonding enabled,
ENC and ID keys distributed in both directions, bonds persisted on the device (NVS) and
by Android. Reconnects of a bonded peer are silent; the app must call `bluetoothGatt`
with transport `TRANSPORT_LE` and may not rely on the advertisement being present when a
bonded link exists — the device accepts direct connects.

## Framing (both directions)

UTF-8 text, one command or event *line* per write or notification:

- A line ends at `\n`; `\r` is ignored anywhere.
- A write or notification carries at most one chunk; the receiver assembles chunks into
  lines. A receiver whose line buffer overflows **commits the partial line** (as if
  terminated) and starts a fresh line with the overflowing byte. Devices use 256 bytes,
  which bounds every v1 event; apps may use 512.
- Every line matches `@@LACIA:<REST>`; anything without the prefix is unknown and is
  dropped with a log line, never a crash. `<REST>` is `ASCII` control tokens separated
  by `:` plus optional UTF-8 payloads; fields never contain `:` or `\n`. v1 lines fit in
  one MTU-247 ATT payload (≤ 244 bytes after the 3-byte header).

## CONTROL characteristic (app → device)

WRITE and WRITE_NO_RSP. One or more writes may assemble a v1 line. Commands:

| Line | Meaning | Device response |
|---|---|---|
| `@@LACIA:HELLO` | link sanity check after connect or CCCD subscribe | emits a `STATE` event |
| `@@LACIA:PING` | liveness probe | emits `@@LACIA:PONG` |
| `@@LACIA:TIME:<unix-seconds>` | set the wall clock; the recorder needs a real clock before it captures | emits a `STATE` event |

Unknown commands are ignored (logged on the device). v1 has
no command-acknowledgement layer: a caller that needs confirmation waits for the event
it asked for. `@@LACIA:SHOW:<text>`-style display payloads are intentionally absent in
v1 — the screen is device-local instrumentation, not a remote-controlled surface, until
a contract revision says otherwise.

## STATE characteristic (device → app)

NOTIFY only. Events, all through the same framing:

| Line | Meaning |
|---|---|
| `@@LACIA:PONG` | reply to `PING` |
| `@@LACIA:STATE:<kind>:<battery>:<charging>:<uptime>:<fw>` | the device summary, emitted on CCCD subscribe, on `HELLO`, on `TIME`, on observed power changes, and as a 30-second heartbeat |

`<kind>` is a fixed token per device model; v1 has exactly one: `sidecar`. `<battery>`
is `0`–`100` when a fuel gauge knows the level, `?` when it does not (USB-powered
units). `<charging>` is `1` (charging), `0` (not), or `?` (unknown power path).
`<uptime>` is integer seconds since boot. `<fw>` is a semver-ish string with no `:`
characters, e.g. `0.1.0`.

The 30-second heartbeat exists because GATT does not detect a half-dead link; an app
that has seen no event for 90 seconds treats the connection as lost, disconnects and
reconnects. The heartbeat doubles as the freshness proof for the app's device screen.

## Battery Service caveat

The sidecar board (Waveshare ESP32-S3-Touch-AMOLED-1.8 V2) carries an AXP2101 PMU and
reports a real gauge when a battery is physically connected. When no battery is
attached the Battery Service still exists but its level is not meaningful; clients
prefer the `<battery>` field of `STATE` (`?` = unpowered/unknown) and treat 0x180F as
advisory.

## Reserved audio characteristic

`9E450004-…` is reserved for PCM audio (planned: 16 kHz mono PCM16, notification
chunks sized to MTU-3, header-free continuous frames). It is *not* implemented in v1:
the characteristic is absent from the GATT table until a contract revision defines its
framing. Clients therefore discover, not assume: absence of the characteristic is what
"HAS_AUDIO" means for now.

## App-side lifecycle

1. connect (LE transport) → `requestMtu(247)` → discover services
2. find the Lacia service → write the STATE CCCD (enable notifications)
3. the CCCD-write completion is the moment the device emits its first `STATE`
4. send `@@LACIA:HELLO` and cross-check the state that arrives
5. thereafter: write `TIME` after connect when the app has a wall clock the device
   lacks (v1 devices get it from the paired app)

Reconnect is the app's job: on any drop of a device the user connected deliberately,
the app retries immediately, then with 2 / 5 / 10-second backoff caps, and gives up
when the process stops caring (v1 has no foreground service; v2's recorder will).

## What this does not do

No audio transfer, no command acknowledgements, no OTA, no per-device secrets (bonding
encryption already protects the link), no Wi-Fi provisioning, no discovery of anything
besides what GATT discovery returns. The line protocol is intentionally dumb and
debuggable from `nRF Connect` exactly like the paseo firmware it descends from.
