#!/usr/bin/env bash
#
# Voice responsiveness suite.
#
# Drives the real PhoneUseSkill loop with a scripted model, a fake phone and the production
# speech chokepoint, then prints the scorecard. No emulator, microphone or model server needed:
# the suite runs as a JVM unit test in a few seconds.
#
# Usage: scripts/voice-responsiveness.sh
#
# The scorecard is also written to core/router/build/reports/voice-responsiveness.txt.

set -euo pipefail
cd "$(dirname "$0")/.."

JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}" \
    ./gradlew :core:router:testDebugUnitTest --tests "dev.lacia.core.router.responsiveness.*"

echo
cat core/router/build/reports/voice-responsiveness.txt
