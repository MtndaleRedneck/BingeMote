#!/usr/bin/env bash
# Targeted post-stream device checks, never a release gate override.
set -euo pipefail
pkg=${1:?app package}; logs=${2:?report directory}; listener=${3:-}
mkdir -p "$logs"
adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS
adb shell settings put global hide_error_dialogs 1
adb shell settings put system font_scale 1.0
adb shell wm size 1080x2310
adb shell wm density 480
adb shell am force-stop "$pkg"
adb shell input keyevent KEYCODE_HOME
adb shell "rm -f /sdcard/Android/data/$pkg/files/post-stream-*.png /sdcard/Android/data/$pkg/files/post-stream-*.trace"
options=(); if [[ -n $listener ]]; then options=(-e listener "$listener"); fi
result="$logs/PostStreamPollEvidenceTest.txt"
failed=0
if ! adb shell am instrument -w -r -e class com.bingemote.PostStreamPollEvidenceTest "${options[@]}" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$result"; then failed=1; fi
for path in $(adb shell "ls /sdcard/Android/data/$pkg/files/post-stream-*" 2>&1 | tr -d '\r' | grep -E "^/sdcard/Android/data/$pkg/files/post-stream-(positive|negative|timeout|open|replaced|late-positive|late-negative|late-auth|late-submit|late-no-card|failed-successor|late-dismissed-paused|late-negative-withdraw)(-[a-z-]+)?\.(trace|png)$" || true); do
  out="$logs/${path##*/}"
  if adb pull "$path" "$out.tmp" && [[ -s $out.tmp ]]; then mv "$out.tmp" "$out"; fi
done
for result_type in positive negative; do
  if ! grep -q 'result-applied' "$logs/post-stream-$result_type.trace"; then failed=1; fi
done
for check in timeout:late-result-rejected open:body-opened-app replaced:replacement-survived failed-successor:original-deadline-preserved late-positive:effect-rejected-after-deadline late-negative:effect-rejected-after-deadline late-auth:effect-rejected-after-deadline late-submit:effect-rejected-after-deadline late-no-card:effect-rejected-after-deadline late-dismissed-paused:effect-rejected-after-deadline late-negative-withdraw:effect-rejected-after-deadline; do
  if ! grep -q "${check#*:}" "$logs/post-stream-${check%:*}.trace"; then failed=1; fi
done
if ! tr -d '\r' < "$result" | grep -qx 'OK (13 tests)' || grep -Eq 'FAILURES!!!|INSTRUMENTATION_STATUS_CODE: -[234]|INSTRUMENTATION_FAILED|Process crashed' "$result"; then failed=1; fi
exit "$failed"
