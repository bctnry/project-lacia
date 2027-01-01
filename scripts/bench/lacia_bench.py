"""Runs AndroidWorld tasks through the Lacia agent that lives on the device.

AndroidWorld normally drives an agent that returns one action per step. Lacia is a closed loop
inside the app: it observes, acts and decides when it is done by itself. So one AndroidWorld step
maps to one whole Lacia run, and the harness validates the device state afterwards, unchanged.

The agent is reached through a file the app watches: a goal written to files/prompt.txt, and the
outcome read from logcat under the Lacia.Sample tag. The app is started through its exported
launcher, which opens the home screen (onboarding must already be completed on the device).
"""

from __future__ import annotations

import os
import subprocess
import time

from absl import app as absl_app
from absl import flags
from absl import logging

# The accessibility forwarder is fetched from Google storage on every env creation, with no
# timeout: one stalled connection hung a 116-task run for ten hours. Serve it from disk instead.
import android_env.wrappers.a11y_grpc_wrapper as _a11y

_FORWARDER = os.environ.get("LACIA_FORWARDER_APK", os.path.expanduser("~/.cache/android-world/accessibility_forwarder.apk"))
if os.path.exists(_FORWARDER):
    def _local_forwarder() -> bytes:
        with open(_FORWARDER, "rb") as handle:
            return handle.read()

    _a11y._get_accessibility_forwarder_apk = _local_forwarder  # noqa: SLF001

from android_world import checkpointer as checkpointer_lib
from android_world import registry
from android_world import suite_utils
from android_world.agents import base_agent
from android_world.env import env_launcher
from android_world.env.setup_device import apps as aw_apps
from android_world.env.setup_device import setup as aw_setup

# /data/data/android_world is reaped by the boot process on this AVD (verified: the
# directory vanishes across cold boots while /data itself persists), which silently
# wiped the snapshot store on every chunk boot and forced a broken re-seed each time.
# Keep snapshots on /data/local/tmp, which persists across cold boots.
from android_world.env import device_constants as _device_constants
_device_constants.SNAPSHOT_DATA = "/data/local/tmp/android_world_snapshots"

_ADB = os.path.expanduser("~/Android/Sdk/platform-tools/adb")
_SERIAL = flags.DEFINE_string("serial", "emulator-5556", "Device serial.")
_PORT = flags.DEFINE_integer("port", 5556, "Emulator console port.")
_GRPC = flags.DEFINE_integer("grpc", 8556, "Emulator gRPC port.")
_PACKAGE = flags.DEFINE_string("package", "dev.lacia.app", "Lacia's package name.")
_APK = flags.DEFINE_string(
    "apk",
    os.path.expanduser("~/workspace/project-lacia/app/build/outputs/apk/debug/app-debug.apk"),
    "APK to install before running.",
)
_PREFS = flags.DEFINE_string(
    "prefs",
    "/tmp/opencode/llm-deepseek.xml",
    "lacia.llm.xml holding the model configuration, copied into the app.",
)
_TASKS = flags.DEFINE_string("tasks", "MarkorCreateNote", "Comma separated task names.")
_SEED = flags.DEFINE_integer("seed", 30, "Task seed.")
_TIMEOUT = flags.DEFINE_integer("timeout", 360, "Seconds to wait for one Lacia run.")
_INSTALL_APPS = flags.DEFINE_boolean("install_apps", True, "Install AndroidWorld's apps.")
_PROVIDER_MODE = flags.DEFINE_string(
    "provider_mode",
    "llm-only",
    "provider-mode for the agent: 'llm-only' (local forwarder) or 'official' (hosted server).",
)
_PREPARE = flags.DEFINE_boolean("prepare", True, "Install Lacia and configure it first.")
_ALL_TASKS = flags.DEFINE_boolean("all_tasks", False, "Run every task in the suite.")


def adb(*args: str, check: bool = True, timeout: int = 600) -> str:
    result = subprocess.run(
        [_ADB, "-s", _SERIAL.value, *args], capture_output=True, text=True, timeout=timeout
    )
    if check and result.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def prepare_device() -> None:
    """Installs Lacia, gives it the model configuration and turns phone control on."""
    # Disable accessibility FIRST. Otherwise the system respawns the app for the
    # service re-bind between the APK install (which force-stops the app) and the
    # preferences push below; that fresh process reads lacia.llm.xml before it is
    # written, caches "no model" for its whole lifetime, and every episode of the
    # chunk then fails instantly with "I need a language model configured".
    adb("shell", "settings", "put", "secure", "accessibility_enabled", "0")
    adb("install", "-r", _APK.value)
    # Push a real file, not /dev/stdin: adb >= 35 skips special files ("skipping special
    # file '/dev/stdin'") and exits 0, silently leaving the previous prefs in place.
    subprocess.run(
        [_ADB, "-s", _SERIAL.value, "push", _PREFS.value,
         "/data/local/tmp/lacia.llm.xml"],
        check=True, capture_output=True,
    )
    # A fresh install has no preferences directory until the app writes one.
    adb("shell", "run-as", _PACKAGE.value, "mkdir", "-p", "shared_prefs", "files")
    adb("shell", "run-as", _PACKAGE.value, "cp",
        "/data/local/tmp/lacia.llm.xml", "shared_prefs/lacia.llm.xml")
    adb("shell", "run-as", _PACKAGE.value, "chmod", "660",
        "shared_prefs/lacia.llm.xml")
    # Drop any host-pushed frame left by another benchmark harness. The app only trusts
    # frame.png when its mtime is in the current clock's recent past, but stale frames from
    # another frozen clock are a trap; AndroidWorld uses the a11y screenshot path.
    adb("shell", "rm", "-f", "/data/local/tmp/lacia-frame.png", check=False)
    adb("shell", "run-as", _PACKAGE.value, "rm", "-f", "files/frame.png", check=False)
    # MobileWorld's Fossify Calendar also carries the launcher label "Calendar"; with both
    # installed, open("Calendar") can resolve to Fossify and the AndroidWorld calendar tasks
    # see an empty calendar. Keep only AndroidWorld's Simple Calendar Pro enabled here.
    adb("shell", "pm", "disable-user", "--user", "0", "org.fossify.calendar", check=False)
    adb("shell", "pm", "enable", "com.simplemobiletools.calendar.pro", check=False)
    # The model client is chosen by the onboarding provider mode, not by the llm prefs file.
    # The hosted gateway baked into release builds (AGENT_GATEWAY_URL) is not always
    # reachable; the recorded benchmark numbers were all produced with the phone pointed at
    # the local forwarder (10.0.2.2:11435), so the prepare writes llm-only explicitly rather
    # than leaving an unpaired device to fall back to the build-time gateway URL. (An
    # earlier version rewrote this to "official"; that path is unreachable from the bench
    # host and produces instant ConnectExceptions on every task.)
    # Generate the onboarding prefs instead of relying on a hand-maintained file in
    # /tmp. Crucially this sets completed=true: without it every LauncherActivity start
    # routes into onboarding, the agent swipes through it on its own, and one unlucky
    # tap lands on "No LLM" — which silently turns the provider off for the rest of the
    # run (observed: sweep12/sweep13 degrading mid-chunk once the agent flipped it).
    mode = _PROVIDER_MODE.value
    onboarding_prefs = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        "    <string name=\"language\">en</string>\n"
        "    <string name=\"language-label\">English</string>\n"
        f"    <string name=\"provider-mode\">{mode}</string>\n"
        "    <boolean name=\"completed\" value=\"true\" />\n"
        "</map>\n"
    ).encode()
    with open("/tmp/opencode/lacia.onboarding.xml", "wb") as handle:
        handle.write(onboarding_prefs)
    subprocess.run(
        [_ADB, "-s", _SERIAL.value, "push", "/tmp/opencode/lacia.onboarding.xml",
         "/data/local/tmp/lacia.onboarding.xml"],
        check=True, capture_output=True,
    )
    adb("shell", "run-as", _PACKAGE.value, "cp",
        "/data/local/tmp/lacia.onboarding.xml", "shared_prefs/lacia.onboarding.xml")
    # Verify what actually landed on disk: the agent must never see onboarding again.
    check = adb("shell", "run-as", _PACKAGE.value, "cat", "shared_prefs/lacia.onboarding.xml")
    if 'name="completed" value="true"' not in check:
        raise RuntimeError(f"onboarding prefs not as expected after push: {check!r}")
    if f'name="provider-mode">{mode}' not in check:
        raise RuntimeError(f"provider-mode not {mode} after push: {check!r}")
    print(f"[lacia] provider mode asserted: {mode}, onboarding completed=true",
          flush=True)
    # One bound service at a time drops the other: Lacia's phone control and the harness's
    # a11y forwarder (the harness's whole screen-state capture) must sit side by side, or the
    # validators that read ui_elements see nothing.
    adb("shell", "settings", "put", "secure", "enabled_accessibility_services",
        f"{_PACKAGE.value}/.accessibility.PhoneUseService:"
        "com.google.androidenv.accessibilityforwarder/com.google.androidenv."
        "accessibilityforwarder.AccessibilityForwarder")
    adb("shell", "settings", "put", "secure", "accessibility_enabled", "1")
    adb("shell", "pm", "grant", _PACKAGE.value, "android.permission.RECORD_AUDIO")
    adb("shell", "am", "start", "-n", f"{_PACKAGE.value}/.LauncherActivity")
    time.sleep(8)
    bound = adb("shell", "dumpsys", "accessibility").count("Lacia phone control")
    logging.info("accessibility bound: %s", bound)
    if not bound:
        raise RuntimeError("the accessibility service did not bind on the device")


def _debug_validator_state(task, env, verdict) -> None:
    """What the validator actually saw, for state-checked tasks."""
    try:
        import json as _json
        st = env.get_state()
        act = adb_utils.get_current_activity(env.controller)[0]
        rows = []
        for e in (st.ui_elements or [])[:80]:
            t = (e.text or '').strip()
            cd = (e.content_description or '').strip()
            if t or cd:
                rows.append({'t': t[:40], 'cd': cd[:40]})
        payload = {'task': task.name, 'verdict': verdict, 'activity': act,
                   'n_elements': len(st.ui_elements or []), 'rows': rows[:40]}
        with open('/tmp/opencode/validator-state.log', 'a') as h:
            h.write(_json.dumps(payload) + "\n")
        print(f"[lacia] debug validator state written: {task.name}", flush=True)
    except Exception as exc:
        print(f"[lacia] debug validator state FAILED: {exc}", flush=True)


def _candidate_answer(goal: str, spoken: str) -> str:
    """The answer in the form the validator wants.

    check_agent_answer splits on commas and casts to the expected type. Lacia answers in a
    sentence, which is correct for a voice assistant and wrong for this harness: "Your next
    upcoming event is Board meeting." scores zero against the expected title "Board meeting".
    The sentence is reduced here, following what the task wording asks for.
    """
    import re

    text = spoken.strip().strip('"').strip("'").strip()

    # "When is ..." answered as a sentence carrying a month-name date and time: the
    # validator parses "<Month> <day> <year> <HH:MM>" and the sentence around it breaks
    # the parse. Reduce to the date-time itself.
    if re.search(r"\bwhen\b|date and time|month name", goal, re.I):
        dt = re.search(r"\b([A-Z][a-z]+ \d{1,2}(?:st|nd|rd|th)? \d{4},? \d{1,2}:\d{2})", text)
        if dt:
            piece = dt.group(1)
            piece = re.sub(r"(st|nd|rd|th)\b", "", piece)
            piece = piece.replace(",", "")
            return piece

    if re.search(r"either '?true'? or '?false'?|true or false|yes or no", goal, re.I):
        match = re.search(r"\b(true|false|yes|no)\b", text, re.I)
        if match:
            word = match.group(1).lower()
            return {"yes": "True", "no": "False"}.get(word, word.capitalize())

    if re.search(r"single number|how many|how much|how long|number of|count|total|quantity"
                 r"|what time|what date", goal, re.I):
        # "What quantity of X" — the validator string-matches the quantity *with its unit*
        # ("3/4 cup", "1 cup"), so the answer carries the unit the sentence named. For bare
        # count questions ("how many") the number alone is what the validator casts.
        # "What quantity of X" — the validator string-matches the quantity *with its unit*
        # ("3/4 cup", "1 cup"), so the answer carries the unit the sentence named. For bare
        # count questions ("how many") the number alone is what the validator casts.
        quantity = re.search(
            r"(\d+\s*/\s*\d+|\d+(?:\.\d+)?)\s+([A-Za-z]{2,12})\b(?![A-Za-z])", text)
        if quantity and re.search(r"quantity", goal, re.I):
            # "3/4 cup of spirulina" -> "3/4 cup"; the unit stops at a preposition or end.
            head = text[quantity.start(1):quantity.end(1)].strip()
            tail_start = quantity.end(1)
            unit_match = re.match(r"\s+([A-Za-z]{2,12})", text[tail_start:])
            unit = unit_match.group(1) if unit_match else ""
            if unit.lower() in ("of", "and"):
                unit = ""
            return f"{head} {unit}".rstrip() if unit else head
        # A verbal answer may carry the quantity as a bare fraction ("3/4"). The validator
        # casts to float, so the fraction must arrive as a decimal.
        frac = re.search(r"(\d+)\s*/\s*(\d+)", text)
        if frac:
            value = int(frac.group(1)) / int(frac.group(2))
            return repr(round(value, 6))
        # Numbers inside date context ("Mon Oct 9 – Sun Oct 15") name the window, not the
        # measured value; strip those spans before scanning, and prefer a number that carries
        # the unit the goal asks for ("105 minutes").
        asked_unit = re.search(
            r"\bin (minutes|hours|meters|miles|feet|kilometers|steps|calories)\b", goal, re.I)
        if asked_unit:
            unit_candidate = re.search(
                r"(-?\d+(?:[.,]\d+)?)\s*" + asked_unit.group(1) + r"\b", text, re.I)
            if unit_candidate:
                return unit_candidate.group(1).rstrip(",.").replace(",", ".")
        cleaned = re.sub(
            r"\b(?:(?:mon|tues?|wed(?:nes)?|thur?s?|fr?i|sat(?:ur)?|sun)\.?[,:\-–]?\s*)?"
            r"(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?\s+\d{1,2}\b",
            " ", text, flags=re.I,
        )
        match = re.search(r"-?\d+(?::\d+)?(?:[.,]\d+)*", cleaned.replace(",", ""))
        if match:
            return match.group(0)
        match = re.search(r"-?\d+(?::\d+)?(?:[.,]\d+)*", text.replace(",", ""))
        if match:
            return match.group(0)

    # "Answer with the title only", "just the name": the value is the tail of the sentence.
    if re.search(r"\bonly\b|just the (title|name|value)", goal, re.I):
        # A list answer ("answer with the activity type only ... comma separated list") is
        # the list itself: take what the sentence labels as the list, split its "and", and
        # drop the prose around it.
        if re.search(r"type only|comma separated list", goal, re.I):
            m = re.search(r":\s*([^:]+)$", text)
            candidate = m.group(1) if m else text
            candidate = candidate.strip().rstrip(".")
            candidate = re.sub(r"^(?:it was|there (?:were|was)|you (?:did|logged)|i (?:did|logged|found|see))\s+",
                               "", candidate, flags=re.I)
            candidate = candidate.strip().lstrip("-").strip()
            # " and " is a separator only between bare category words ("snow boarding and
            # cycling"); inside titles ("Organize files and folders") it is the title's own
            # text, and splitting on it corrupts the items.
            if re.search(r"activity type", goal, re.I):
                candidate = re.sub(r"\s+and\s+", ", ", candidate, flags=re.I)
            if candidate:
                return candidate
        parts = re.split(r"\b(?:is|are|was|were)\b", text, maxsplit=1)
        candidate = (parts[1] if len(parts) == 2 else text).strip().lstrip(":").strip()
        # "… is Call with the Team, starting at 16:32": the title is the part before the clause,
        # unless the task explicitly asks for a list of titles.
        if not re.search(r"the titles only", goal, re.I):
            candidate = candidate.split(",")[0]
        candidate = candidate.strip().rstrip(".")
        if candidate:
            return candidate

    return text.rstrip(".")


class LaciaAgent(base_agent.EnvironmentInteractingAgent):
    """One AndroidWorld step per Lacia run; the app does the observing and acting."""

    def __init__(self, env, adb_serial: str, package: str, timeout: int):
        super().__init__(env, name="lacia", transition_pause=None)
        self._serial = adb_serial
        self._package = package
        self._timeout = timeout
        self.last_outcome = ""

    def _adb(self, *args: str) -> str:
        result = subprocess.run(
            [_ADB, "-s", self._serial, *args],
            capture_output=True, text=True, timeout=60,
        )
        return result.stdout

    def _push_goal(self, goal: str) -> None:
        with open("/tmp/lacia-goal.txt", "w", encoding="utf-8") as handle:
            handle.write(goal)
        self._adb("push", "/tmp/lacia-goal.txt", "/data/local/tmp/lacia-goal.txt")
        self._adb("shell", "run-as", self._package, "cp",
                  "/data/local/tmp/lacia-goal.txt", "files/prompt.txt")

    def _wait_for_outcome(self) -> str:
        deadline = time.time() + self._timeout
        while time.time() < deadline:
            log = self._adb("logcat", "-d", "-s", "Lacia.Sample")
            for line in reversed(log.splitlines()):
                if "llm outcome" in line:
                    return line.split("llm outcome:", 1)[1].strip()
            time.sleep(2)
        return "timeout"

    def _outcome_lines(self) -> list:
        log = self._adb("logcat", "-d", "-s", "Lacia.Sample")
        return [line for line in log.splitlines() if "llm outcome" in line]

    def _wait_for_next_outcome(self, previous_count: int) -> str:
        """Waits for the turn after [previous_count] logged outcomes and returns it."""
        deadline = time.time() + self._timeout
        while time.time() < deadline:
            lines = self._outcome_lines()
            if len(lines) > previous_count:
                return lines[-1].split("llm outcome:", 1)[1].strip()
            time.sleep(2)
        return "timeout"

    _FORWARDED = ('dev.lacia.app/.accessibility.PhoneUseService:'
                  'com.google.androidenv.accessibilityforwarder/'
                  'com.google.androidenv.accessibilityforwarder.AccessibilityForwarder')

    def _ensure_control(self) -> None:
        """Phone control is what the agent acts through; re-assert it before every run.

        Both services stay in the list: the phone agent and the harness's a11y forwarder.
        Writing one alone unbinds the other and silently empties the state capture the
        screen-checked validators read.
        """
        # A headless emulator reports itself unplugged: stay-on does nothing, the display
        # sleeps after the idle timer, and accessibility gestures do not count as user input
        # to wake it — every screen-reading episode then burns its budget staring at black
        # ("the screen stays black and nothing brings it back"). Assert the power state like
        # the rest of the delivery contract.
        self._adb("shell", "dumpsys", "battery", "set", "ac", "1")
        self._adb("shell", "settings", "put", "system", "screen_off_timeout", "2147483647")
        self._adb("shell", "settings", "put", "global", "stay_on_while_plugged_in", "7")
        self._adb("shell", "input", "keyevent", "224")
        self._adb("shell", "wm", "dismiss-keyguard")
        self._adb("shell", "input", "keyevent", "82")
        # The forwarder can die with a "keeps stopping" dialog over everything; that dialog
        # also makes the next a11y capture fail, which the suite books as a SKIPPED task — a
        # zero that is not the agent's. Force-stop it so the dialog goes away; the settings
        # re-assert below rebinds the service fresh.
        window = self._adb("shell", "dumpsys", "window")
        if "keeps stopping" in window:
            print("[lacia] dismissing a crash dialog before the run", flush=True)
            self._adb("shell", "am", "force-stop",
                      "com.google.androidenv.accessibilityforwarder")
            self._adb("shell", "input", "keyevent", "4")
        for _ in range(10):
            dump = self._adb("shell", "dumpsys", "accessibility")
            if (dump.count("Lacia phone control") > 0
                    and dump.count("AccessibilityForwarder") > 0):
                return
            self._adb("shell", "settings", "put", "secure",
                      "enabled_accessibility_services", self._FORWARDED)
            self._adb("shell", "settings", "put", "secure", "accessibility_enabled", "1")
            time.sleep(3)
        # The bind usually lands on the first re-put once the app is alive; if it does not,
        # restart the app once and try again. Walking away while Lacia's service is dead
        # means the episode runs 650 s and fails for a harness reason.
        print("[lacia] accessibility not bound after retries; restarting app and retrying",
              flush=True)
        self._adb("shell", "am", "force-stop", self._package)
        time.sleep(2)
        self._adb("shell", "am", "start", "-n", f"{self._package}/.LauncherActivity")
        time.sleep(3)
        for _ in range(10):
            dump = self._adb("shell", "dumpsys", "accessibility")
            if (dump.count("Lacia phone control") > 0
                    and dump.count("AccessibilityForwarder") > 0):
                return
            self._adb("shell", "settings", "put", "secure",
                      "enabled_accessibility_services", self._FORWARDED)
            self._adb("shell", "settings", "put", "secure", "accessibility_enabled", "1")
            time.sleep(3)
        dump = self._adb("shell", "dumpsys", "accessibility")
        if "Lacia phone control" not in dump:
            print("[lacia] WARNING: Lacia accessibility service not bound; "
                  "episode will likely fail with 'phone control is off'", flush=True)

    def _warm_state(self) -> None:
        """Read the a11y state once before the suite's own capture.

        A capture taken immediately after a service (re)bind can time out, and the suite
        treats that as a skipped task — 27–33 s zeros with no verdict. The first read here
        pays that cost outside the episode; a failed one re-asserts forwarding and retries.
        """
        for attempt in range(4):
            try:
                self.env.get_state()
                return
            except Exception as error:  # noqa: BLE001 - the suite's own skip path
                print(f"[lacia] a11y state warm-up {attempt + 1} failed: {error}", flush=True)
                self._ensure_control()
                time.sleep(3)

    def _system_health(self) -> None:
        """Recover the device from a Bluetooth-stack crash loop.

        The suite toggles Bluetooth in several fixture tasks; the stack responds by entering
        a rapid restart loop (`AdapterProperties` events at ~1/s with a new pid each). The
        loop starves every binder call — a11y reads hang, model turns never start, whole
        suites die at 650 s while the phone sits on the launcher. Cheap first aid is to
        force-stop the stack; escalation is one reboot, after which the per-episode asserts
        rebind everything.
        """
        tail = self._adb("shell", "logcat", "-d", "-t", "500")
        if tail.count("BT_PROPERTY_LOCAL_LE") < 150:
            return
        print("[lacia] Bluetooth stack crash loop detected; force-stopping", flush=True)
        self._adb("shell", "am", "force-stop", "com.android.bluetooth")
        time.sleep(6)
        tail = self._adb("shell", "logcat", "-d", "-t", "200")
        if tail.count("BT_PROPERTY_LOCAL_LE") < 60:
            return
        reboots = getattr(self, "_system_reboots", 0) + 1
        self._system_reboots = reboots
        if reboots > 1:
            print("[lacia] Bluetooth stack still looping; not rebooting again", flush=True)
            return
        print("[lacia] Bluetooth loop persists; rebooting once", flush=True)
        self._adb("reboot")
        deadline = time.time() + 300
        while time.time() < deadline:
            if self._adb("shell", "getprop", "sys.boot_completed").strip() == "1":
                break
            time.sleep(10)
        time.sleep(15)

    def step(self, goal: str) -> base_agent.AgentInteractionResult:
        # A harness-side timeout does not stop the app: the episode keeps running with no
        # one listening. Its late "llm outcome" line lands in the NEXT task's log buffer
        # and is returned as that task's outcome — run_20261214T100134039515 scored
        # RecipeAddMultipleRecipes with the answer to OsmAndTrack (its predecessor in the
        # chunk) and timed out for its own goal. Force-stopping before setup makes every
        # episode boundary deterministic: no previous episode can outlive its slot.
        self._adb("shell", "am", "force-stop", self._package)
        time.sleep(2)
        self._system_health()
        # A stopped package's accessibility service is silently dropped from the enabled
        # services list, and re-enabling it while the app is still stopped does not stick.
        # The app must be alive BEFORE the accessibility assert, or the service never binds
        # and the episode burns its whole budget on "phone control is off".
        self._adb("shell", "am", "start", "-n", f"{self._package}/.LauncherActivity")
        time.sleep(2)
        self._ensure_control()
        self._warm_state()
        # A stale goal file from a crashed earlier episode is executed at launch BEFORE the
        # fresh push lands — the app then runs the previous task while its own goal is never
        # read, and the harness's "consumed" check (file gone) cannot tell the difference.
        # The file is always written after the launch, so anything present now is stale.
        self._adb("shell", "run-as", self._package, "rm", "-f", "files/prompt.txt")
        self._adb("logcat", "-c")
        self._push_goal(goal)
        print(f"[lacia] goal: {goal}", flush=True)

        # Goal-delivery race: the engine reads the pushed goal at launch, but a mid-launch
        # process restart kills the episode coroutine mid-turn ("JobCancellationException",
        # dead at 7-9 s). Wait for the app to consume the goal file; if it has not been
        # consumed in 30 s, deliver it once more to the live app.
        consumed = False
        for _ in range(10):
            listing = self._adb("shell", "run-as", self._package,
                                "ls", "files")
            if "prompt.txt" not in listing:
                consumed = True
                break
            time.sleep(3)
        if not consumed:
            print("[lacia] goal file was not consumed in 30 s; redelivering", flush=True)
            self._push_goal(goal)

        outcome = self._wait_for_outcome()
        if outcome == "timeout":
            # A timed-out episode keeps running in the app. Kill it now so it cannot
            # outlive its slot and leak its outcome into the next task's buffer.
            self._adb("shell", "am", "force-stop", self._package)

        # A transport death is not a task result: the episode never ran. The local provider's
        # cloud edge cuts streams in bursts (a whole tail of a long suite died at 17–24 s with
        # "unexpected end of stream"), and three in-app retries inside one burst all fail. One
        # clean retry, after the burst has a chance to pass, turns an outage into a delayed
        # episode instead of a zero. The bind blip ("phone control is off") gets the same
        # treatment — the service rebinds on its own.
        for transport_retry in range(2):
            dead = ("could not reach my brain" in outcome
                    or "could not reach my language model" in outcome
                    or "phone control is off" in outcome
                    # Any Failed that carries a transport cause (a11y-grpc or model stream) is
                    # plumbing, not task failure: retry at episode level.
                    or ("unexpected end of stream" in outcome.lower())
                    or ("ioexception" in outcome.lower()))
            if not dead:
                break
            print(f"[lacia] transport death; clean retry {transport_retry + 1}/2 in 20 s",
                  flush=True)
            time.sleep(20)
            self._adb("shell", "am", "force-stop", self._package)
            time.sleep(2)
            self._adb("shell", "run-as", self._package, "rm", "-f", "files/prompt.txt")
            self._adb("shell", "am", "start", "-n", f"{self._package}/.LauncherActivity")
            time.sleep(2)
            self._ensure_control()
            self._push_goal(goal)
            consumed = False
            for _ in range(10):
                listing = self._adb("shell", "run-as", self._package, "ls", "files")
                if "prompt.txt" not in listing:
                    consumed = True
                    break
                time.sleep(3)
            if not consumed:
                self._push_goal(goal)
            outcome = self._wait_for_outcome()

        # A cancellation that survives means the app died after consuming the goal: restart
        # it once and deliver again, so a 9-second coroutine crash never ends a task.
        cancellations = 0
        while ("JobCancellationException" in outcome or "did not go through" in outcome) \
                and cancellations < 2:
            cancellations += 1
            print(f"[lacia] goal-delivery race ({cancellations}/2): restart and redeliver",
                  flush=True)
            self._adb("shell", "am", "force-stop", self._package)
            time.sleep(2)
            self._adb("shell", "am", "start", "-n", f"{self._package}/.LauncherActivity")
            time.sleep(2)
            self._ensure_control()
            time.sleep(2)
            self._push_goal(goal)
            seen = len(self._outcome_lines())
            outcome = self._wait_for_next_outcome(seen)


        # Before anything it cannot undo, the agent asks the user. A benchmark run has no user to
        # answer, and the goal is the request the task's user already made; so the suite says yes.
        # On a phone the question is still asked.
        if outcome.startswith("Confirm("):
            seen = len(self._outcome_lines())
            print("[lacia] answering the confirm prompt with \"yes\"", flush=True)
            self._push_goal("yes")
            outcome = self._wait_for_next_outcome(seen)

        self.last_outcome = outcome
        print(f"[lacia] finished: {outcome}", flush=True)

        # Debug: the expense tasks' saves were reported but the database read empty at validation.
        # Snapshot the row table right after the run, before any teardown.
        try:
            self._adb("shell", "cp", "/data/data/com.arduia.expense/databases/accounting.db",
                      "/data/local/tmp/laciacheck.db")
            rows = self._adb("shell", "sqlite3", "/data/local/tmp/laciacheck.db",
                             'select name,amount,category from expense')
            print(f"[lacia] debug expense rows: {rows.strip()!r}", flush=True)
        except Exception as error:
            print(f"[lacia] debug expense rows unavailable: {error}", flush=True)

        # Information-retrieval tasks are scored from the answer the environment receives, not
        # from anything on screen; without this every such task is zero however right Lacia is.
        import re as _re
        from android_world.env import json_action as _json_action
        spoken = outcome
        match = _re.search(r"Spoken\(text=(.*?)(?:, spoken=|, alreadySpoken=|\)$)", outcome)
        if match:
            spoken = match.group(1)
        answer = _candidate_answer(goal, spoken)
        try:
            self.env.execute_action(
                _json_action.JSONAction(action_type=_json_action.ANSWER, text=answer)
            )
            print(f"[lacia] submitted answer: {answer}", flush=True)
        except Exception as error:  # noqa: BLE001 - an answer is best effort
            logging.warning("could not submit the answer: %s", error)

        return base_agent.AgentInteractionResult(
            True, {"goal": goal, "outcome": outcome}
        )


def install_apps(env) -> None:
    """Installs every app AndroidWorld knows about, tolerating ones this image refuses.

    A failing app must not abort the run: the benchmark skips the tasks that need it and reports
    them, which is more useful than losing the other hundred.
    """
    app_classes = [
        value for value in vars(aw_apps).values()
        if isinstance(value, type) and issubclass(value, aw_apps.AppSetup)
        and value is not aw_apps.AppSetup
    ]
    for app in app_classes:
        try:
            aw_setup.maybe_install_app(app, env)
            # setup_app() seeds the app and then saves the clean per-app snapshot that
            # AndroidWorld restores before each task. Calling app.setup() alone leaves
            # /data/data/android_world/snapshots empty and every task starts dirty.
            aw_setup.setup_app(app, env)
            logging.info("prepared %s", app.app_name)
        except Exception as error:  # noqa: BLE001 - one missing app must not abort the run
            logging.warning("could not prepare %s: %s", app.app_name, error)


# Debug instrument: the expense validator compares before/after/reference rows. When it fails,
# this prints the three sides of the comparison so the mismatch is visible instead of guessable.
import android_world.task_evals.single.expense as _expense_mod
_orig_validate = _expense_mod._ExpenseAddMultiple.validate_addition_integrity

def _log_validate(cls, before, after, reference_rows):
    try:
        return _log_validate_inner(cls, before, after, reference_rows)
    except Exception as error:  # noqa: BLE001 - debugging must never fail a task
        print(f"[expense] instrumentation error (validator runs anyway): {error}", flush=True)
        return _orig_validate(cls, before, after, reference_rows)

def _log_validate_inner(cls, before, after, reference_rows):
    def show(row, prefix):
        return (f"{prefix} name={getattr(row, 'name', None)!r} "
                f"amount={getattr(row, 'amount', None)!r} "
                f"category={getattr(row, 'category', None)!r}/{getattr(row, 'category_name', None)!r} "
                f"note={getattr(row, 'note', None)!r}")
    print(f"[expense] REFERENCE ({len(reference_rows)}):", flush=True)
    for row in reference_rows:
        print("   " + show(row, "R"), flush=True)

    def key(row):
        return (getattr(row, 'name', ''), getattr(row, 'amount', None),
                getattr(row, 'category', None), getattr(row, 'note', ''))
    before_keys = {key(row) for row in before}
    added = [row for row in after if key(row) not in before_keys]
    gone = [row for row in before if key(row) not in {key(a) for a in after}]
    print(f"[expense] added since before: {len(added)}; rows vanished: {len(gone)}", flush=True)
    for row in added[:6]:
        print("   + " + show(row, "+"), flush=True)
    from android_world.utils import fuzzy_match_lib as _fm

    def fields_ok(ref, row):
        note = (f"note={getattr(ref, 'note', None)!r} vs {getattr(row, 'note', None)!r} "
                f"(fuzzy={_fm.fuzzy_match(getattr(ref, 'note', None), getattr(row, 'note', None))})")
        name = (f"name={getattr(ref, 'name', None)!r} vs {getattr(row, 'name', None)!r} "
                f"(fuzzy={_fm.fuzzy_match(getattr(ref, 'name', None), getattr(row, 'name', None))})")
        return name + ' | ' + note
    for ref in reference_rows:
        for a in after:
            if getattr(ref, 'name', None) and _fm.fuzzy_match(getattr(ref, 'name', ''), getattr(a, 'name', '')):
                amount_match = getattr(ref, 'amount', None) == getattr(a, 'amount', None)
                category_match = getattr(ref, 'category', None) == getattr(a, 'category', None)
                print(f"   reference {getattr(ref, 'name', '')!r}: candidate {getattr(a, 'name', '')!r} "
                      f"amount match={amount_match} category {getattr(ref, 'category', None)!r}?={getattr(a, 'category', None)!r} "
                      f"→ {fields_ok(ref, a)}", flush=True)
                break
    print(f"[expense] BEFORE ({len(before)}):", flush=True)
    for row in before:
        print("   " + show(row, "B"), flush=True)
    print(f"[expense] AFTER ({len(after)}):", flush=True)
    for row in after:
        print("   " + show(row, "A"), flush=True)
    ok = _orig_validate(cls, before, after, reference_rows)
    print(f"[expense] validator verdict: {ok}", flush=True)
    return ok

_expense_mod._ExpenseAddMultiple.validate_addition_integrity = classmethod(_log_validate)


# Room keeps its SQLite data in WAL mode and this emulator's apps are force-stopped between
# steps, so the main .db file on disk can lag the -wal behind by a whole schema. The benchmark
# validators pull only the .db file; without a checkpoint first they see an empty database and
# every expense/playlist/budget task scores zero. Checkpoint on-device before every pull.
import android_world.task_evals.utils.sqlite_utils as _sqlite_utils

def _wal_checkpoint(db_path):
    if not db_path:
        return
    try:
        # adb joins argv with spaces and the *remote* shell re-parses them, so the
        # SQL must be quoted for that shell, not for this one.
        subprocess.run(
            [_ADB, "-s", _SERIAL.value, "shell",
             f"sqlite3 '{db_path}' 'PRAGMA wal_checkpoint(TRUNCATE);'"],
            capture_output=True, timeout=30,
        )
    except Exception:
        pass  # a missing db is fine; the pull will surface the real error


def _with_checkpoint(fn):
    def wrapper(*args, **kwargs):
        db = kwargs.get("remote_db_file_path")
        if db is None and len(args) >= 2:
            db = args[1]
        _wal_checkpoint(db)
        return fn(*args, **kwargs)
    return wrapper


_sqlite_utils.get_rows_from_remote_device = _with_checkpoint(
    _sqlite_utils.get_rows_from_remote_device)
_sqlite_utils.insert_rows_to_remote_db = _with_checkpoint(
    _sqlite_utils.insert_rows_to_remote_db)
_sqlite_utils.delete_all_rows_from_table = _with_checkpoint(
    _sqlite_utils.delete_all_rows_from_table)


def _snapshot_count() -> int:
    """Number of per-app snapshots AndroidWorld can restore; <=0 means dirty state."""
    try:
        out = subprocess.run(
            [_ADB, "-s", _SERIAL.value, "shell",
             "ls /data/local/tmp/android_world_snapshots 2>/dev/null | wc -l"],
            capture_output=True, text=True, timeout=30,
        )
        return int(out.stdout.strip() or 0)
    except (OSError, ValueError):
        return 0


def main(_) -> None:
    if _PREPARE.value:
        prepare_device()

    env = env_launcher.load_and_setup_env(
        console_port=_PORT.value,
        emulator_setup=False,
        freeze_datetime=True,
        grpc_port=_GRPC.value,
    )
    snapshots = _snapshot_count()
    if snapshots < 5:
        print(f"[lacia] device snapshot store holds {snapshots} apps; tasks would run on dirty "
              "app state (filters, notes, playlists left by earlier episodes). Reseeding and "
              "recapturing snapshots.", flush=True)
        install_apps(env)
        print(f"[lacia] reseeded; snapshot store now {_snapshot_count()} apps.", flush=True)
    elif _INSTALL_APPS.value:
        install_apps(env)

    if _ALL_TASKS.value:
        tasks = list(registry.TaskRegistry().get_registry(family="android_world"))
    else:
        tasks = [name.strip() for name in _TASKS.value.split(",") if name.strip()]
    suite = suite_utils.create_suite(
        registry.TaskRegistry().get_registry(family="android_world"),
        n_task_combinations=1,
        seed=_SEED.value,
        tasks=tasks,
    )
    suite.suite_family = "android_world"

    agent = LaciaAgent(env, _SERIAL.value, _PACKAGE.value, _TIMEOUT.value)
    agent.transition_pause = None

    directory = checkpointer_lib.create_run_directory(
        os.path.expanduser("~/AndroidWorldRuns")
    )
    suite_utils.run(
        suite,
        agent,
        checkpointer=checkpointer_lib.IncrementalCheckpointer(directory),
        demo_mode=False,
    )
    print(f"results in {directory}")
    env.close()


if __name__ == "__main__":
    absl_app.run(main)
