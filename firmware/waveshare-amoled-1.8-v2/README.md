# Lacia Sidecar — ESP32-S3 firmware (Waveshare AMOLED 1.8 V2)

The first Lacia peripheral: a Waveshare ESP32-S3-Touch-AMOLED-1.8 (V2) that
advertises over Bluetooth LE as **Lacia Sidecar** so the Android app can find
it, pair with it, and read its state. Recording comes later; this build only
establishes that the device and the app can see each other, per the shared
wire contract [`contract/peripheral-ble/v1/spec.md`](../../../contract/peripheral-ble/v1/spec.md)
(must read before touching the GATT table — the Android side codes against it).

## What it does today

- Advertises the Lacia Peripheral service with the complete name in the scan
  response; re-advertises immediately whenever a connection drops.
- CONTROL characteristic: understands `@@LACIA:HELLO`, `@@LACIA:PING`,
  `@@LACIA:TIME:<unix-seconds>` (sets the wall clock; app re-sends after each
  connect since device time does not survive reboot), plus the contract v2
  recording commands `BEEP`, `REC:ON/OFF`, `LIST`, `SESSION_REQ:<id>:<offset>`,
  `DELETE:<id>`, `SYNCED:<id>`.
- STATE characteristic: notifies the `@@LACIA:STATE:sidecar:<battery>:<charging>:
  <uptime>:<fw>` line on subscription, on HELLO/TIME, on observed power
  changes, and as a 30-second heartbeat; contract v2 adds the `@@LACIA:REC:`
  line (capture state + free SD space) and the session list answers.
- TRANSFER characteristic (contract v2): binary session chunks
  `[id u32][offset u32][len u16][≤224 B PCM]` for the phone's sync.
- **Automatic voice memo**: the microphone is gated by energy — 2 s pre-roll,
  sessions open after 60 ms above the adaptive noise floor, close after 1.5 s
  of quiet, and are stored as `REC/r<id>.wav` on the SD card. Silence writes
  nothing. Retention evicts the oldest phone-acknowledged sessions first when
  the card nears full.
- Standard Device Information (Lacia / Sidecar / fw version) and Battery
  services; the Battery Service is real here because the board carries an
  AXP2101 gauge (reports `?`/0 semantics when no cell is attached).
- Status panel on the AMOLED: link status, peer address, battery, capture
  state, and the last received control line. The panel can fail independently
  of BLE.

## Layout

```
main/main.c             app entry: NVS, panel reset quirk, display, init order
main/sidecar_ble.c      GATT/adv/line protocol/transfer (contracts v1 + v2)
main/recorder.c         mic capture, energy gate, pre-roll, WAV sessions
main/session_library.c  SD mount, session index, retention
main/alert.c            speaker beep (the acoustic self-test)
main/power.c            AXP2101 PMU reader (battery gauge, charge flag)
main/ui.c               LVGL status panel (locked setters, BLE-safe)
```

## Build and flash

ESP-IDF 5.5.x (developed against the same 5.5.6 install used by the paseo
firmware on this machine):

```sh
. $IDF_PATH/export.sh
cd firmware/waveshare-amoled-1.8-v2
idf.py set-target esp32s3
idf.py build
idf.py -p PORT flash monitor   # PORT is the USB serial port of the S3
```

`sdkconfig.defaults` carries the board settings (PSRAM, panel buffer, FAT long
names for session files, NimBLE peripheral only); plain `idf.py build`
regenerates `sdkconfig` from them.

## Self-test

With the SD card inserted, the boot log prints the session count and free
space. Talk near the board (or send `@@LACIA:BEEP` from a GATT client) and a
session appears in `REC/`; `LIST` reports it, `SESSION_REQ` streams it back.
The gate is deliberately tunable for the wrist-worn profile: `HANGOVER_FRAMES`
(3.5 s, bridges conversational pauses), `TRIGGER_MARGIN_DB` / `END_MARGIN_DB`
(open 8 dB over the floor, stay open 4 dB over it), the absolute floors in
`recorder.c`, and `MAX_SESSION_FRAMES` (20 min, then the next session starts).
The floor falls fast and rises slowly, and never moves while a session is open.

## Capabilities and calibration (contract v3)

`contract/peripheral-ble/v3/spec.md` has the wire. On this device:

- The STATE line ends with `:audio.playback,audio.capture`. The app never infers
  abilities from the name, so a speaker-only sibling is a different line and
  nothing on the phone changes.
- `GAIN?` / `GAIN:<db>` read and set the **total** input gain (0–60 dB); the
  split between analog PGA (6 dB steps) and digital gain is the device's
  business. The value lives in NVS (`mic_gain`) and survives a power cycle.
- `CAL` records a fixed 5 s clip to `REC/cal.wav`, `CAL_REQ:<offset>` streams it
  over TRANSFER with the reserved id `0xFFFFFFFF`, and `CAL_END:<bytes>` closes
  it. Calibration clips never enter the session index and never reach the
  phone's recordings folder.

The gain has to be applied **after** both codec handles are open: the first
firmware set it during `recorder_init()`, then `alert_init()` opened the shared
ES8311 for the speaker and reset the ADC register back to 0 dB. That is why the
recordings were quiet *and* why changing the constant appeared to do nothing.
`recorder_apply_gain()` at the end of `app_main` is the authoritative write; if
it ever fails, the log says `codec refused analog gain ...`.

Default is 30 dB, not the maximum. Measured here: unity gain leaves a quiet room
at about −70 dBFS and speech at −45…−55; +30 dB puts speech at −15…−25 with room
noise around −43, which is where the gate expects it. The app's quality filter
is calibrated for the same number — see `REFERENCE_GAIN_DB` in
`RecordingQuality.kt`.

## Input gain

The gain is a runtime value (contract v3), not a compile-time knob:

| item | where | notes |
|---|---|---|
| total gain | NVS key `mic_gain`, set by `GAIN:<db>` | 0–60 dB, default `DEFAULT_GAIN_DB` = 30 |
| analog part | ES8311 PGA, before the ADC | 6 dB steps, capped at 42 dB |
| digital part | linear multiply per frame, saturating | the remainder of the total |

`gain_apply_split()` rounds the analog part down to a codec step and puts the
rest into the digital multiplier, so 1 dB changes are possible without lying
about what the chip is doing. Raising the total is worth it only up to the point
where speech clips; the calibration screen exists to find that point by ear.

The gate constants in `recorder.c` are written in the acoustic scale of
`REFERENCE_GAIN_DB`, which is **unity** — that is the chain the table was
measured on. `gate_db()` lifts every absolute dBFS clamp by the current gain, so
calibrating the microphone changes how loud the file is, never how loud a room
has to be to open a session. The serial log prints both scales
(`level -73.4 dB (raw -43.4 dBFS)`), and the panel's floor readout stays in the
acoustic one.

**The phone's quality filter is calibrated against these levels.**
`RecordingQuality.REFERENCE_GAIN_DB` is the firmware's default total gain; if you
change `DEFAULT_GAIN_DB`, move that constant by the same number of dB, or the
filter will start dropping (or keeping) the wrong recordings.

To re-measure after a calibration, record a sentence at wrist distance, sync it,
and run this script against the pulled WAV. It prints the 95th-percentile 20 ms
frame level, which is the number the phone's filter compares against the floor:

```sh
python3 - r00000042.wav <<'EOF'
import wave, struct, math, sys
w = wave.open(sys.argv[1]); raw = w.readframes(w.getnframes())
s = struct.unpack(f'<{len(raw)//2}h', raw)
frames = [math.sqrt(sum(x*x for x in s[i:i+320])/320)/32768 for i in range(0, len(s)-320, 320)]
frames.sort()
db = lambda v: 20*math.log10(v) if v else -999
print('sustained p95', round(db(frames[int(len(frames)*0.95)]), 1), 'dBFS')
EOF
```

## Pairing

First connect: Android shows a Just Works (no-input/no-output) pairing prompt;
accept once. Bonds persist on both ends (NVS, `CONFIG_BT_NIMBLE_NVS_PERSIST=y`),
so later connects are silent. `idf.py erase-flash` wipes the NVS bonds along
with everything else.
