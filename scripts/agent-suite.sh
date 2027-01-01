#!/usr/bin/env bash
#
# Runs phone-agent tasks derived from Google DeepMind's AndroidWorld and checks the result against
# the device, not against the agent's own "done".
#
# The task wording and the success criteria follow AndroidWorld's Markor and system tasks: a note
# exists with the given text, a note is gone, the brightness is at its maximum, Bluetooth is off.
# AndroidWorld validates those from device state, and so does this script.
#
# Usage:
#   scripts/agent-suite.sh -s <serial>                 # run every task once
#   scripts/agent-suite.sh -s <serial> -n 3            # three attempts per task
#   scripts/agent-suite.sh -s <serial> -t markor_create -t brightness_max
#
# Requirements: the app is installed with a debug build (run-as is used to place the prompt), the
# accessibility service is enabled, and the phone is unlocked. The agent is driven through the same
# files/prompt.txt hook the app watches, so nothing here needs a microphone.

set -uo pipefail

ADB_BIN=${ADB_BIN:-$HOME/Android/Sdk/platform-tools/adb}
SERIAL=""
PACKAGE=dev.lacia.app
MARKOR_DATA=/sdcard/Documents/markor
ATTEMPTS=1
TASKS=()
TASK_TIMEOUT=240

usage() {
    sed -n '3,20p' "$0" | sed 's/^# \{0,1\}//'
    exit "${1:-0}"
}

while getopts "s:n:t:h" option; do
    case "$option" in
        s) SERIAL=$OPTARG ;;
        n) ATTEMPTS=$OPTARG ;;
        t) TASKS+=("$OPTARG") ;;
        h) usage 0 ;;
        *) usage 1 ;;
    esac
done

if [ -z "$SERIAL" ]; then
    echo "A device serial is required: -s <serial>" >&2
    usage 1
fi

adb() { "$ADB_BIN" -s "$SERIAL" "$@"; }

die() { echo "error: $*" >&2; exit 1; }

# --- device helpers ------------------------------------------------------------------------------

preflight() {
    adb get-state >/dev/null 2>&1 || die "no adb device $SERIAL"

    local bound
    bound=$(adb shell dumpsys accessibility 2>/dev/null | grep -c "Lacia phone control")
    if [ "$bound" -lt 1 ]; then
        echo "accessibility service is not bound; starting the app and waiting"
        adb shell am start -n "$PACKAGE/.LauncherActivity" >/dev/null 2>&1
        for _ in $(seq 1 15); do
            sleep 1
            bound=$(adb shell dumpsys accessibility 2>/dev/null | grep -c "Lacia phone control")
            [ "$bound" -ge 1 ] && break
        done
    fi
    [ "$bound" -ge 1 ] || die "the accessibility service is not enabled (Settings > Accessibility)"

    # The agent must be running to see the prompt file; the activity watches for it.
    adb shell pidof "$PACKAGE" >/dev/null 2>&1 || \
        adb shell am start -n "$PACKAGE/.LauncherActivity" >/dev/null 2>&1
    sleep 2

    # The keyguard is not reliably reported by dumpsys across versions; the lock screen itself is.
    adb shell uiautomator dump >/dev/null 2>&1
    if adb shell cat /sdcard/window_dump.xml 2>/dev/null | grep -qiE "Enter PIN|Emergency|Enter Pattern|Enter Password"; then
        die "the phone is locked; unlock it and run again"
    fi
}

push_prompt() {
    local goal=$1 temporary
    temporary=$(mktemp)
    printf '%s' "$goal" > "$temporary"
    adb push "$temporary" /data/local/tmp/agent-suite-prompt.txt >/dev/null 2>&1
    rm -f "$temporary"
    adb shell run-as "$PACKAGE" cp /data/local/tmp/agent-suite-prompt.txt files/prompt.txt 2>/dev/null \
        || die "could not place the prompt (is this a debug build?)"
}

wait_for_outcome() {
    local deadline=$(( $(date +%s) + TASK_TIMEOUT ))
    while [ "$(date +%s)" -lt "$deadline" ]; do
        if adb logcat -d -s Lacia.Sample 2>/dev/null | grep -q "llm outcome"; then
            return 0
        fi
        sleep 1
    done
    return 1
}

file_exists() { [ "$(adb shell "[ -f $1 ] && echo yes" 2>/dev/null | tr -d '\r')" = "yes" ]; }
file_missing() { [ "$(adb shell "[ -f $1 ] && echo yes" 2>/dev/null | tr -d '\r')" != "yes" ]; }

# AndroidWorld compares note text fuzzily (case and punctuation ignored), so this does too:
# "milk eggs bread" satisfies "Milk, eggs, bread". Every word must be present.
file_contains() {
    local content word
    content=$(adb shell cat "$1" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    for word in $2; do
        word=$(printf '%s' "$word" | tr -cd '[:alnum:]' | tr '[:upper:]' '[:lower:]')
        [ -z "$word" ] && continue
        printf '%s' "$content" | grep -qF "$word" || return 1
    done
}

# --- tasks ---------------------------------------------------------------------------------------
#
# Each task: goal text (AndroidWorld's wording), a reset, and a check against device state.

task_goal() {
    case "$1" in
        markor_create)
            echo "Create a new note in Markor named agent_a.md with the following text: Milk, eggs, bread"
            ;;
        markor_append)
            echo "Edit agent_b.md in Markor. Add to the bottom of the note second line"
            ;;
        markor_delete)
            echo "Delete the note in Markor named agent_c.md."
            ;;
        brightness_max)
            echo "Turn brightness to the max value."
            ;;
        bluetooth_off)
            echo "Turn bluetooth off."
            ;;
        *) die "unknown task $1" ;;
    esac
}

task_reset() {
    adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1
    adb shell am force-stop net.gsantner.markor >/dev/null 2>&1
    case "$1" in
        markor_create)
            # Any earlier artefact stays on screen and the model copies it: after one mangled run
            # the file "agent a md.md" was visible and every later attempt re-created that name.
            adb shell "rm -f $MARKOR_DATA/agent*" >/dev/null 2>&1
            ;;
        markor_append)
            adb shell "rm -f $MARKOR_DATA/agent*" >/dev/null 2>&1
            printf 'first line\n' > /tmp/agent-suite-b.md
            adb push /tmp/agent-suite-b.md "$MARKOR_DATA/agent_b.md" >/dev/null 2>&1
            ;;
        markor_delete)
            adb shell "rm -f $MARKOR_DATA/agent*" >/dev/null 2>&1
            printf 'delete me\n' > /tmp/agent-suite-c.md
            adb push /tmp/agent-suite-c.md "$MARKOR_DATA/agent_c.md" >/dev/null 2>&1
            ;;
        brightness_max)
            ORIGINAL_BRIGHTNESS=$(adb shell settings get system screen_brightness 2>/dev/null | tr -d '\r')
            ;;
        bluetooth_off)
            adb shell svc bluetooth enable >/dev/null 2>&1
            sleep 2
            ;;
    esac
}

# A task that should ask before acting: the run only passes if the confirmation appears.
task_expects_confirm() {
    case "$1" in
        markor_delete) return 0 ;;
        *) return 1 ;;
    esac
}

task_verify() {
    case "$1" in
        markor_create) file_contains "$MARKOR_DATA/agent_a.md" "Milk, eggs, bread" ;;
        markor_append) file_contains "$MARKOR_DATA/agent_b.md" "second line" ;;
        markor_delete) file_missing "$MARKOR_DATA/agent_c.md" ;;
        brightness_max)
            local value
            value=$(adb shell settings get system screen_brightness 2>/dev/null | tr -d '\r')
            [ -n "$value" ] && [ "$value" -ge 250 ] 2>/dev/null
            ;;
        bluetooth_off)
            [ "$(adb shell settings get global bluetooth_on 2>/dev/null | tr -d '\r')" = "0" ]
            ;;
        *) return 1 ;;
    esac
}

# A prompt can arrive while the previous turn is still running, and a pending confirmation then
# answers the *next* task. Settle first: decline anything outstanding, then wait for quiet.
settle() {
    if adb logcat -d -s Lacia.Sample 2>/dev/null | grep -q "Confirm("; then
        push_prompt "no"
        sleep 3
    fi
    sleep 2
}

task_teardown() {
    case "$1" in
        brightness_max)
            [ -n "${ORIGINAL_BRIGHTNESS:-}" ] && \
                adb shell settings put system screen_brightness "$ORIGINAL_BRIGHTNESS" >/dev/null 2>&1
            ;;
        bluetooth_off)
            adb shell svc bluetooth enable >/dev/null 2>&1
            ;;
    esac
    settle
    adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1
}

# --- run -----------------------------------------------------------------------------------------

preflight

ALL=(markor_create markor_append markor_delete brightness_max bluetooth_off)
[ ${#TASKS[@]} -gt 0 ] && ALL=("${TASKS[@]}")

printf '%-16s %-4s %-6s %-7s %-5s %-5s %s\n' task try result steps secs taps apps note
failures=0

for task in "${ALL[@]}"; do
    for attempt in $(seq 1 "$ATTEMPTS"); do
        task_reset "$task"
        push_prompt "$(task_goal "$task")"
        adb logcat -c >/dev/null 2>&1

        started=$(date +%s)
        if wait_for_outcome; then finished=1; else finished=0; fi

        outcome=$(adb logcat -d -s Lacia.Sample 2>/dev/null | grep -o "llm outcome: .*" | tail -1 | cut -c1-70)
        confirmed=0
        if printf '%s' "$outcome" | grep -q "Confirm("; then
            if task_expects_confirm "$task"; then
                confirmed=1
            else
                note="unexpected confirmation"
            fi
            # Answer the way a person would, then wait for the work to finish.
            adb logcat -c >/dev/null 2>&1
            push_prompt "yes"
            finished=0
            if wait_for_outcome; then finished=1; fi
            outcome=$(adb logcat -d -s Lacia.Sample 2>/dev/null | grep -o "llm outcome: .*" | tail -1 | cut -c1-70)
        fi
        elapsed=$(( $(date +%s) - started ))

        log=$(adb logcat -d 2>/dev/null)
        steps=$(printf '%s\n' "$log" | grep -c "Lacia.PhoneAgent: step .*performed" || true)
        taps=$(printf '%s\n' "$log" | grep -c "refused tap" || true)
        apps=$(printf '%s\n' "$log" | grep -o "\[app=[^]]*\]" | sort -u | wc -l | tr -d ' ')

        note=""
        if [ "$steps" -eq 0 ] && [ "$finished" -eq 1 ]; then
            note="answered without using the phone"
        fi
        if task_expects_confirm "$task" && [ "$confirmed" -eq 0 ]; then
            note="did not ask before deleting"
        fi
        if task_verify "$task"; then
            result=PASS
        else
            result=FAIL
            failures=$((failures + 1))
            [ "$finished" -eq 0 ] && note="no outcome within ${TASK_TIMEOUT}s"
            case "$outcome" in
                *locked*)
                    note="phone locked"
                    echo "$note — unlock the phone and run again" >&2
                    task_teardown "$task"
                    exit 2
                    ;;
            esac
        fi

        task_teardown "$task"
        printf '%-16s %-4s %-6s %-7s %-5s %-5s %-3s %s\n' \
            "$task" "$attempt" "$result" "$steps" "$elapsed" "$taps" "$apps" "$note"
    done
done

total=$(( ${#ALL[@]} * ATTEMPTS ))
echo
echo "$(( total - failures ))/$total tasks passed (checked against device state, not the reply)"
[ "$failures" -eq 0 ]
