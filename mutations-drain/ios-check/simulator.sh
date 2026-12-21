#!/bin/bash
# Runs the background checks in a booted simulator and prints the app log of each run.
# Usage: simulator.sh <path to iosApp.app>
set -euo pipefail
app="$1"
bundle=org.mobilenativefoundation.store6.draincheck.iosApp

xcrun simctl install booted "$app"
# The first launch of Settings can be slow, and the runs below depend on its speed.
xcrun simctl launch booted com.apple.Preferences
sleep 10

run() { # <check> <protection> <seconds in the background>
    local log="$RUNNER_TEMP/$1-$2.log"
    echo "== $1, protection $2"
    SIMCTL_CHILD_DRAIN_CHECK_START="$1" SIMCTL_CHILD_DRAIN_CHECK_PROTECTION="$2" \
        xcrun simctl launch --console --terminate-running-process booted "$bundle" >"$log" 2>&1 &
    local console=$!
    sleep 6
    xcrun simctl io booted screenshot "$RUNNER_TEMP/$1-$2.png" || true
    xcrun simctl launch booted com.apple.Preferences
    sleep "$3"
    xcrun simctl launch booted "$bundle"
    sleep 6
    xcrun simctl terminate booted "$bundle" || true
    wait "$console" || true
    cat "$log"
    grep -q "Started check" "$log"
}

run BACKGROUND on 30
run BACKGROUND off 30
run EXPIRY on 60
