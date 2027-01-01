#!/usr/bin/env bash
# The runner keeps only an ephemeral local instrumentation stream. Public output is fixed.
set -euo pipefail
class=com.bingemote.stream.HostedShadeWriterLifecycleTest
method=oneKeySurvivesRecentsAndPausingThenRestoresFreshPlayingWithoutCommand
umask 077
raw=$(mktemp)
trap 'rm -f "$raw"' EXIT
setup() {
    [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34 ] &&
    [ "$(adb shell getprop ro.hardware | tr -d '\r')" = ranchu ] &&
    [ "$(adb shell getprop ro.product.cpu.abi | tr -d '\r')" = x86_64 ] &&
    adb install -r app/build/outputs/apk/debug/app-debug.apk &&
    adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk &&
    adb shell wm size 1080x2310 && adb shell wm density 480 &&
    adb shell settings put system font_scale 1.0 && adb shell settings put global hide_error_dialogs 1
}
# A freshly booted emulator can reach the test before Wi-Fi is the default network.
# Bounded wait only; the test's own Wi-Fi assertion still decides the result.
wait_wifi() {
    for _ in $(seq 1 60); do
        adb shell ip route get 8.8.8.8 2>/dev/null | grep -q 'dev wlan0' && return 0
        sleep 1
    done
    printf '%s\n' 'Hosted stock dismissal proof: Wi-Fi not default after 60s'
}
if ! setup >"$raw" 2>&1; then
    printf '%s\n' 'Hosted stock dismissal proof: fixture setup failed'
    exit 1
fi
wait_wifi
if ! timeout -k 5s 160s adb shell am instrument -w -r -e class "$class#$method" \
    -e stockShadeQualification true -e productionHostedProof true \
    com.bingemote.test/androidx.test.runner.AndroidJUnitRunner >"$raw" 2>&1; then
    printf '%s\n' 'Hosted stock dismissal proof: instrumentation transport failed'
    exit 1
fi
verdict=$(awk -v want=1 -v expected_class="$class" -v expected_test="$method" \
    -f scripts/classify-raw-instrumentation.awk "$raw")
case "$verdict" in
    pass) printf '%s\n' 'Hosted stock dismissal proof: exact one-case pass' ;;
    assertion-red)
        # Read the existing ephemeral report only after the original failure was
        # decided. The projector cannot change the gate verdict or expose raw output.
        if ! python3 scripts/project-hosted-stock-assertion.py "$raw" 2>>"$raw"; then
            printf '%s\n' 'Hosted stock assertion classification unavailable (raw output withheld)'
        fi
        printf '%s\n' 'Hosted stock dismissal proof: exact one-case assertion failure'
        exit 1 ;;
    *) printf '%s\n' 'Hosted stock dismissal proof: incomplete instrumentation result'; exit 1 ;;
esac
