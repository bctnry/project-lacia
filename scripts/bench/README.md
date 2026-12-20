# Lacia AndroidWorld benchmark harness

`lacia_bench.py` is the harness of record for the AndroidWorld numbers in
`ANDROIDWORLD_BENCHMARK_V1.md`. It wraps Google's `android_world` package with the
fixes this project needed (wal checkpoint before DB pulls, onboarding-prefs injection,
screen-sanity gate, boot-failure retry, expense-app Room-schema probe, `--provider_mode`).

It is **not** self-contained. It needs, on the host:

- a Python 3.12 venv with `android_world` and its deps installed
  (upstream: https://github.com/google-research/android_world),
- the Android SDK emulator + an AVD named `AndroidWorldAvd` (API 34, 4 GB RAM,
  `-gpu swiftshader_indirect` — the host GPU crashes it),
- `~/.cache/android-world/accessibility_forwarder.apk` (upstream's forwarder, cached
  locally because upstream fetches it from Google storage on every env creation with no
  timeout; override the path with `LACIA_FORWARDER_APK`),
- the APK under test installed with `--install_apps=true` on first run (default), or
  `--install_apps=false` once the AVD's userdata has been seeded,
- the host networking path to the model backend: Ollama on `10.0.2.2:11435` for
  `llm-only`, or the TLS relay `scripts/lacia-tls-relay.py` (10.0.2.2:8081) for
  `--provider_mode=official`. The frozen task clock makes direct HTTPS fail cert
  validation, so hosted mode can only work through the relay.

The `android_world` package is imported from a source checkout next to this script,
not from PyPI: point `PYTHONPATH` at the directory holding `android_world/` (the bench
host uses `~/.cache/android-world`).

Example (one task, hosted mode):

    PYTHONPATH=$HOME/.cache/android-world \
    .venv/bin/python scripts/bench/lacia_bench.py \
      --serial emulator-5556 --port 5556 --grpc 8556 \
      --prefs=/tmp/opencode/aw-llm.xml \
      --apk=app/build/outputs/apk/debug/app-debug.apk \
      --tasks=SimpleCalendarAddOneEvent --timeout=650 \
      --install_apps=false --prepare=true --provider_mode=official

Numbers from this harness are only comparable when the emulator, clock freeze, and
APK build match; see ANDROIDWORLD_BENCHMARK_V1.md for the recorded sweeps and the
validity rules for each.
