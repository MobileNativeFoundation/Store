#!/bin/bash
# Runs the background checks in a booted simulator and prints the app log of each run.
# Usage: simulator.sh <path to iosApp.app>
set -euo pipefail
app="$1"
bundle=org.mobilenativefoundation.store6.draincheck.iosApp

open_app() { # <bundle id>
    echo "$(date +%T)  Opening $1"
    xcrun simctl launch booted "$1"
}

wait_for() { # <regex> <file>
    local i
    for ((i = 0; i < 40; i++)); do
        if grep -qE "$1" "$2"; then return 0; fi
        sleep 1
    done
    echo "No line matches after 40 s: $1"
}

run() { # <run name> <check> <protection> <seconds in the background>
    local log="$RUNNER_TEMP/$1.log"
    echo "== $1: $2, protection $3"
    : >"$log"
    SIMCTL_CHILD_DRAIN_CHECK_START="$2" SIMCTL_CHILD_DRAIN_CHECK_PROTECTION="$3" \
        xcrun simctl launch --console --terminate-running-process booted "$bundle" >"$log" 2>&1 &
    local console=$!
    wait_for "Started check" "$log"
    open_app com.apple.Preferences
    sleep "$4"
    open_app "$bundle"
    wait_for "Passed|Not passed" "$log"
    xcrun simctl io booted screenshot "$RUNNER_TEMP/$1.png" || true
    xcrun simctl terminate booted "$bundle" || true
    sleep 2
    kill "$console" 2>/dev/null || true
    wait "$console" || true
    cat "$log"
    echo "-- system log of $1"
    xcrun simctl spawn booted log show --last 3m --info --debug --style compact \
        --predicate 'process == "runningboardd" AND eventMessage CONTAINS "draincheck"' |
        grep -iE "suspend|resum|store6-drain|running-active" | cut -c1-260 | tail -40 || true
    grep -q "Started check" "$log"
}

xcrun simctl install booted "$app"
# The first launch of Settings can be slow, and the runs below depend on its speed.
open_app com.apple.Preferences
sleep 10

run control BACKGROUND off 30
if ! grep -q "stalled" "$RUNNER_TEMP/control.log"; then
    echo "WARNING: the unprotected push did not stall, so the protected runs prove nothing."
fi
run background-1 BACKGROUND on 30
run background-2 BACKGROUND on 30
run expiry EXPIRY on 60
