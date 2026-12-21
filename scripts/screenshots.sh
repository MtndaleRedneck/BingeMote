set -euo pipefail
mkdir -p screenshots
adb install -r app/build/outputs/apk/debug/app-debug.apk
# The demo bar posts a notification; on API 33+ notify() is silently dropped
# without the runtime grant, so shade captures showed no bar at all.
adb shell pm grant com.bingemote android.permission.POST_NOTIFICATIONS
dismiss_anr() { # tap "Wait" if an "isn't responding" system dialog is up
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 0
  adb shell cat /sdcard/ui.xml | grep -q "isn't responding" || return 0
  B=$(adb shell cat /sdcard/ui.xml | grep -o 'text="Wait"[^>]*bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' | grep -o "\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]" | head -1)
  [ -z "$B" ] && return 0
  X1=$(echo $B | cut -d'[' -f2 | cut -d',' -f1); Y1=$(echo $B | cut -d'[' -f2 | cut -d',' -f2 | cut -d']' -f1)
  X2=$(echo $B | cut -d'[' -f3 | cut -d',' -f1); Y2=$(echo $B | cut -d'[' -f3 | cut -d',' -f2 | cut -d']' -f1)
  adb shell input tap $(( (X1+X2)/2 )) $(( (Y1+Y2)/2 ))
  sleep 2
  return 0
}
shoot() { # $1 screen, $2 suffix
  for try in 1 2 3; do
    adb shell am force-stop com.bingemote
    adb shell am start -n com.bingemote/.MainActivity --es screen "$1"
    sleep 8
    adb shell pidof com.bingemote
    dismiss_anr
    adb exec-out screencap -p > "screenshots/$1$2.png"
    if ! black "screenshots/$1$2.png"; then break; fi
    echo "black frame on $1$2 (try $try), retrying"
    sleep 4
  done
}
# Emulate the primary tester's measured phone profile (1080x2310 @ 480dpi =
# 360dp wide, font scale 1.00) so the shots match what he sees. Restored at the end.
adb shell settings put global hide_error_dialogs 1
adb shell wm size 1080x2310
adb shell wm density 480
# Cold start after a density/font change can capture a black frame: warm up first,
# and retry any capture that comes back near-black.
black() { [ "$(stat -c%s "$1")" -lt 30000 ]; }
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.bingemote/.MainActivity --es screen main >/dev/null
sleep 6
for scale in 1.0 1.3; do
  adb shell settings put system font_scale "$scale"
  suffix=""
  [ "$scale" = "1.3" ] && suffix="-13x"
  for screen in setup main mouse settings movies keyboard subtitles update; do
    shoot "$screen" "$suffix"
  done
done
adb shell settings put system font_scale 1.0
# Scrolled Settings: the Feel section (incl. "Cancel button style") sits below
# the fold, so capture it explicitly for review.
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen settings >/dev/null
sleep 8
dismiss_anr
adb shell input swipe 540 1553 540 518 400
sleep 2
adb exec-out screencap -p > "screenshots/settings-feel.png"
# One more screenful down: the cards below Feel (lock-screen toggle lives in Feel now).
adb shell input swipe 540 1553 540 518 400
sleep 2
adb exec-out screencap -p > "screenshots/settings-after-feel.png"
# Resume/Start-over dialog (PC7) and the deferred-VLC-setup line (PC5).
shoot "movies-resume" ""
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen setup --es vlcpending true >/dev/null
sleep 8
dismiss_anr
# The deferred-VLC-setup line sits below the Done button: scroll it into view.
adb shell input swipe 540 1900 540 700 400
sleep 2
adb exec-out screencap -p > "screenshots/setup-vlcpending.png"

# Your PC status screen (the Settings pill's new destination): paired + connected demo.
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen yourpc --es pcdemo true >/dev/null
sleep 8
dismiss_anr
adb exec-out screencap -p > "screenshots/yourpc.png"
# The single pair screen with a discovered PC selected (demo, no real network needed).
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen setup --es pairdemo true >/dev/null
sleep 8
dismiss_anr
adb exec-out screencap -p > "screenshots/setup-before-selection.png"
adb shell input tap 540 680
sleep 2
adb exec-out screencap -p > "screenshots/setup-pair.png"
# One screenful down: the code card and Pair button.
adb shell input swipe 540 1900 540 700 400
sleep 2
adb exec-out screencap -p > "screenshots/setup-pair-lower.png"

# Lock-screen media controls (Phone 8): seeded session + media notification,
# then the system media surface itself: the quick-settings media card (the same
# controls the lock screen hosts; this emulator has no keyguard to capture).
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --es lockcontrols true >/dev/null
sleep 8
# Quick settings first: the media card sits at the top of this surface.
# The shade notification row itself, unlocked: the demo bar as it actually renders
# (chevron-removal pixel check - no expand affordance may sit on the row).
adb shell cmd statusbar expand-notifications
sleep 3
adb exec-out screencap -p > "screenshots/bar-shade.png"
adb shell cmd statusbar collapse
sleep 2
adb shell cmd statusbar expand-settings
sleep 3
adb exec-out screencap -p > "screenshots/lockscreen-controls.png"
adb shell cmd statusbar collapse
sleep 2
# The real keyguard: the emulator ships with no screen lock, so give it a rig-local
# PIN for exactly these two captures (cleared right after; never a user credential).
# adb root works on the google_apis (userdebug) image; if locksettings is unavailable
# the captures simply show the unlocked surface and the limitation is reported.
adb root >/dev/null 2>&1 || true
sleep 2
adb wait-for-device
sleep 2
PIN_OK=0
if adb shell locksettings set-pin 1234 2>/dev/null; then PIN_OK=1; fi
adb shell input keyevent 26
sleep 3
adb shell input keyevent 224
sleep 3
adb exec-out screencap -p > "screenshots/lockscreen-keyguard.png"
echo "keyguard pin set: $PIN_OK" > "screenshots/lockscreen-keyguard-note.txt"
adb shell cmd statusbar expand-notifications
sleep 3
adb exec-out screencap -p > "screenshots/lockscreen-controls-shade.png"
# Session evidence after the toggles: still active, with which actions.
adb shell dumpsys media_session > screenshots/media-session.txt 2>/dev/null || true
# Back to no screen lock and an unlocked device for every phase after this.
if [ "$PIN_OK" = "1" ]; then adb shell locksettings clear --old 1234 || true; fi
adb shell input keyevent 82
sleep 1
# End UNLOCKED: every phase after this launches the app and must see it.
adb shell input keyevent 4
sleep 1
adb shell input swipe 540 1900 540 600 400
sleep 2
adb shell input keyevent 3
sleep 2
# Seek drag reproduction. Demo status seeds 25:00 elapsed / -1:25:24 remaining
# (length 1:50:24). Raw pixels from the 1080x2310 emulator screenshot
# (seek track x=33..1033, center y=675). Evidence first, assertions last: every
# dump's text fields and the BMSeek log are echoed to the CI log and uploaded
# even when a check fails, so a failure stays diagnosable.
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --ez demostatus true
sleep 6
dismiss_anr
dump_texts() { # $1 basename: save the UI dump and echo its text fields to the CI log
  adb shell uiautomator dump "/sdcard/$1.xml" >/dev/null
  adb shell cat "/sdcard/$1.xml" > "screenshots/$1.xml"
  echo "--- $1 texts ---"
  grep -o 'text="[^"]*"' "screenshots/$1.xml" | sort -u | tee "screenshots/$1-text.txt" || true
}
SEEK_FAIL=0
# 1) Stationary hold past the 500ms unlock timer (a same-point swipe is a long press).
adb shell input swipe 300 675 300 675 1100
sleep 0.3
dump_texts seek-unlocked
grep -q 'Unlocked' screenshots/seek-unlocked.xml || { echo 'ASSERT FAIL: hold did not unlock the seek bar'; SEEK_FAIL=1; }
# 2) Separate 8s drag while the ~5s unlock persists, wandering >70px off the bar.
#    Two input commands cannot be one continuous hold-then-drag, so this verifies
#    retained unlock + absolute-x tracking, not the literal single-gesture path.
#    Mid captures land ~2s in, safely before release: preview counters must be live.
adb shell input swipe 300 675 851 562 8000 &
SWIPE_PID=$!
sleep 2
adb exec-out screencap -p > screenshots/main-seekdrag.png
dump_texts seek-mid
wait "$SWIPE_PID"
sleep 0.5
adb exec-out screencap -p > screenshots/main-seekdrag-up.png
dump_texts seek-up
adb logcat -d -s BMSeek:I > screenshots/seek-command.txt
echo '--- BMSeek ---'
cat screenshots/seek-command.txt
# Assertions, after all evidence exists.
grep -q 'Unlocked' screenshots/seek-mid.xml || echo 'NOTE: unlocked hint absent in mid-drag dump'
if grep -q 'text="25:00"' screenshots/seek-mid.xml; then echo 'ASSERT FAIL: drag elapsed preview stayed at seed time'; SEEK_FAIL=1; fi
if grep -q 'text="-1:25:24"' screenshots/seek-mid.xml; then echo 'ASSERT FAIL: drag remaining preview stayed at seed time'; SEEK_FAIL=1; fi
grep -q 'text="25:00"' screenshots/seek-up.xml || { echo 'ASSERT FAIL: post-release elapsed did not return to the seed poll'; SEEK_FAIL=1; }
grep -q 'text="-1:25:24"' screenshots/seek-up.xml || { echo 'ASSERT FAIL: post-release remaining did not return to the seed poll'; SEEK_FAIL=1; }
grep -Eq 'seekTo seconds=[4-6][0-9]{3}' screenshots/seek-command.txt || { echo 'ASSERT FAIL: release issued no in-range seekTo'; SEEK_FAIL=1; }

# Counter bounds ride the logcat (UiAutomation executeShellCommand does not
# interpret shell redirection on this emulator - run 39960953492). Extract the
# last logged fwd/back pair for a tag into a bounds file.
extract_bounds() { # $1 logcat file, $2 tag, $3 output file
  : > "$3"
  grep -oE "bounds $2 fwd [0-9]+ [0-9]+ [0-9]+ [0-9]+" "$1" | tail -1 | sed -E "s/^bounds $2 //" >> "$3" || true
  grep -oE "bounds $2 back [0-9]+ [0-9]+ [0-9]+ [0-9]+" "$1" | tail -1 | sed -E "s/^bounds $2 //" >> "$3" || true
}
bounds_ok() { grep -q '^fwd ' "$1" && grep -q '^back ' "$1"; }

# 3) Continuous hold-then-slide as ONE touch (the original complaint path):
#    down while locked, the 850ms unlock firing mid-press, then sliding without
#    lifting. `input swipe` cannot pause mid-gesture and the shell user may not
#    write /dev/input directly, so a UiAutomator instrumentation test performs
#    the gesture and asserts the live preview DURING it; the seekTo log check
#    happens here after the run.
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Clear only our own FailureDumpRule/test-failure outputs (any extension) so anything
# pulled later belongs to THIS run; dump file names carry the test method
# (FailureDumpRule tags with description.methodName), giving per-test attribution.
if ! adb shell "rm -f /sdcard/Android/data/com.bingemote/files/bm-dump* /sdcard/Android/data/com.bingemote/files/bm-andialog* /sdcard/Android/data/com.bingemote/files/bm-dismissed-dialogs.txt /sdcard/Android/data/com.bingemote/files/bm-setup-selected-pc-fail.* /sdcard/Android/data/com.bingemote/files/bm-setup-pin-fail.* /sdcard/Android/data/com.bingemote/files/bm-setup-viewport* /sdcard/Android/data/com.bingemote/files/bm-setup-confirmed-address-fail.*" 2>/dev/null; then
  echo "CLEAR DIAG: stale-evidence cleanup failed - this run's pulls may include files from an earlier run on this emulator"
fi

# Verified pull from the app's files dir (where FailureDumpRule and the setup tests
# write, via getExternalFilesDir): temp name, per-type signature check, keep-or-log.
# A failed or error-text pull is deleted and logged, never kept as a fake capture.
pull_device_file() { # $1=device file name under the app files dir, $2=local dir
  local name="$1" dir="$2" sz sig
  if ! adb exec-out cat "/sdcard/Android/data/com.bingemote/files/$name" > "$dir/$name.tmp" 2>/dev/null; then
    rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name transport failed - not kept"; return 0
  fi
  sz=$(stat -c%s "$dir/$name.tmp" 2>/dev/null || echo 0)
  sig=$(file -b "$dir/$name.tmp" 2>/dev/null | cut -c1-60)
  # adb exec-out of a missing/unreadable device file yields a SMALL text stub whose
  # body is the error line; a real .uix/.txt dump (window hierarchy, logcat) is KBs
  # and can legitimately MENTION these phrases, so reject only the small-stub shape.
  is_adb_error_stub() { [ "$1" -lt 200 ] && grep -qm1 'No such file\|Permission denied' "$2"; }
  case "$name" in
    *.png) echo "$sig" | grep -q 'PNG image' || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name not a PNG ($sz bytes, $sig) - not kept"; return 0; };;
    *.uix|*.xml) echo "$sig" | grep -Eq 'XML|text' && ! is_adb_error_stub "$sz" "$dir/$name.tmp" || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name not XML ($sz bytes, $sig) - not kept"; return 0; };;
    *) [ "$sz" -gt 0 ] && ! is_adb_error_stub "$sz" "$dir/$name.tmp" || { rm -f "$dir/$name.tmp"; echo "PULL DIAG: $name empty/error-stub ($sz bytes) - not kept"; return 0; };;
  esac
  mv "$dir/$name.tmp" "$dir/$name"
  echo "PULLED: $name ($sz bytes, $sig)"
}


adb logcat -c
adb shell am instrument -w -e class com.bingemote.SeekGestureTest \
  com.bingemote.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee screenshots/seek-slide-instrument.txt \
  || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
# Keep the full logcat whatever happened: a crashed test process leaves its stack here.
adb logcat -d > screenshots/seek-slide-logcat.txt
grep -q '^OK (1 test)' screenshots/seek-slide-instrument.txt || { echo 'ASSERT FAIL: continuous hold-then-slide test failed (see seek-slide-instrument.txt)'; SEEK_FAIL=1; }
# Evidence the test captured inside the instrument (mid-slide, release, post-release),
# written to the target app's internal files dir and retrieved via run-as (debug build
# is debuggable). Each extraction is verified by size and file signature BEFORE the
# pixels are interpreted; a bad pull is a loud rig defect, never a silent NOTE.
extract_bounds screenshots/seek-slide-logcat.txt seek-slide screenshots/seek-slide-bounds.txt
for f in seek-slide-mid.png seek-slide-release.png seek-slide-post.png \
         seek-slide-pixels-before.png seek-slide-pixels-after.png; do
  adb exec-out cat "/sdcard/bm-$f" > "screenshots/$f" 2>/dev/null || echo "PULL DIAG: exec-out failed: $f"
  sz=$(stat -c%s "screenshots/$f" 2>/dev/null || echo 0)
  sig=$(file -b "screenshots/$f" 2>/dev/null | cut -c1-60)
  if [ "$sz" -gt 20 ] && echo "$sig" | grep -Eq 'PNG image|text'; then
    echo "PULLED: $f ($sz bytes, $sig)"
  else
    echo "PULL DIAG: failed/invalid: $f ($sz bytes, $sig)"
  fi
done
# Post-release seed-return: the counter regions must pixel-match the baseline.
if file -b screenshots/seek-slide-pixels-before.png 2>/dev/null | grep -q 'PNG image' \
   && file -b screenshots/seek-slide-pixels-after.png 2>/dev/null | grep -q 'PNG image' \
   && bounds_ok screenshots/seek-slide-bounds.txt; then
  python3 scripts/pixel_region_compare.py \
    screenshots/seek-slide-pixels-before.png \
    screenshots/seek-slide-pixels-after.png \
    screenshots/seek-slide-bounds.txt 2>&1 | tee screenshots/pixel-compare-seek-slide.txt \
    || { echo 'ASSERT FAIL: post-release counters did not pixel-match the seed'; SEEK_FAIL=1; }
else
  echo 'ASSERT FAIL: missing/invalid seek-slide pixel-compare inputs'; SEEK_FAIL=1
fi
adb exec-out screencap -p > screenshots/main-seekslide-up.png
adb logcat -d -s BMSeek:I > screenshots/seek-slide-command.txt
echo '--- BMSeek (continuous) ---'
cat screenshots/seek-slide-command.txt
grep -Eq 'seekTo seconds=[4-6][0-9]{3}' screenshots/seek-slide-command.txt || { echo 'ASSERT FAIL: continuous release issued no in-range seekTo'; SEEK_FAIL=1; }
# 4) The 1.9 cancel circle: release inside keeps the place (no seekTo/toggle),
#    counters live inside the circle, an interrupted drag does nothing; plus the
#    settings migration checks. Each test clears logcat first, so this runs AFTER
#    the seek-slide log checks above.
adb logcat -c
adb shell am instrument -w -e class com.bingemote.CancelGestureTest,com.bingemote.StoreMigrationTest \
  com.bingemote.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee screenshots/cancel-instrument.txt \
  || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
adb logcat -d > screenshots/cancel-logcat.txt
grep -q '^OK (6 tests)' screenshots/cancel-instrument.txt || { echo 'ASSERT FAIL: cancel-circle/migration tests failed (see cancel-instrument.txt)'; SEEK_FAIL=1; }
for tag in ring fills interrupted; do
  extract_bounds screenshots/cancel-logcat.txt "$tag" "screenshots/cancel-bounds-$tag.txt"
done
# 4b) Mouse cadence diagnosis (jerky-mouse report): steady synthetic drags against a
#     fake helper on localhost; emitted frames' step sizes and inter-arrival gaps
#     land in logcat under BMMouse. Assertions are minimal by design - the numbers
#     are the deliverable, not a gate on the cadence itself.
adb logcat -c
adb shell am instrument -w -e class com.bingemote.MouseCadenceTest \
  com.bingemote.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee screenshots/mouse-cadence-instrument.txt \
  || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
adb logcat -d -s BMMouse:I > screenshots/mouse-cadence.txt
cat screenshots/mouse-cadence.txt
grep -q '^OK (1 test)' screenshots/mouse-cadence-instrument.txt || { echo 'ASSERT FAIL: mouse cadence test failed (see mouse-cadence-instrument.txt)'; SEEK_FAIL=1; }

# 4c) Notification feedback proofs: the haptic tick fires on bar
#     actions only (app "Vibrate on press" and the system haptic switch both
#     suppress it; the 2 s poll never ticks), and the play/pause glyph flips before
#     VLC answers the command + reverts when the PC never takes it. The felt buzz
#     itself is untestable on an emulator - a seam records the exact calls.
adb shell am instrument -w -e class com.bingemote.HapticTickTest,com.bingemote.ImmediateFlipTest \
  com.bingemote.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee screenshots/haptic-flip-instrument.txt \
  || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
# Exact expected inventory, computed from source so the check neither goes stale
# when the suite grows (the hardcoded 9 did, Nov 23) nor passes a partial/zero
# run on a bare '^OK (' match. Both run classes live in this one file.
expected_haptic=$(grep -c '@Test' app/src/androidTest/java/com/bingemote/NotificationFeedbackTest.kt)
[ "${expected_haptic:-0}" -gt 0 ] || { echo 'ASSERT FAIL: could not count haptic/glyph @Test inventory'; SEEK_FAIL=1; }
grep -Eq "^OK \($expected_haptic tests?\)" screenshots/haptic-flip-instrument.txt || { echo "ASSERT FAIL: haptic/glyph feedback tests failed or ran partially (expected $expected_haptic tests; see haptic-flip-instrument.txt)"; SEEK_FAIL=1; }
for f in cancel-inside-ring.png cancel-after-ring.png \
         cancel-inside-fills.png cancel-after-fills.png \
         cancel-interrupted.png \
         cancel-pixels-ring-before.png cancel-pixels-ring-after.png \
         cancel-pixels-fills-before.png cancel-pixels-fills-after.png \
         cancel-pixels-interrupted-before.png cancel-pixels-interrupted-after.png; do
  adb exec-out cat "/sdcard/bm-$f" > "screenshots/$f" 2>/dev/null || echo "PULL DIAG: exec-out failed: $f"
  sz=$(stat -c%s "screenshots/$f" 2>/dev/null || echo 0)
  sig=$(file -b "screenshots/$f" 2>/dev/null | cut -c1-60)
  if [ "$sz" -gt 20 ] && echo "$sig" | grep -Eq 'PNG image|text'; then
    echo "PULLED: $f ($sz bytes, $sig)"
  else
    echo "PULL DIAG: failed/invalid: $f ($sz bytes, $sig)"
  fi
done
# Automatic-only setup: keep the PC-address fallback and Done, with no manual VLC fields.
# Diagnostic only: input-publisher trace marks actual Android window channels.
ADDRESS_ATRACE=0
if adb shell atrace --async_start -a com.bingemote -b 16384 input > screenshots/automatic-setup-atrace-status.txt 2>&1; then
  ADDRESS_ATRACE=1
fi
adb shell am instrument -w -e class com.bingemote.AutomaticOnlySetupTest,com.bingemote.AutoSetupCheckTest,com.bingemote.HelperMoveFixtureTest \
  com.bingemote.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee screenshots/automatic-setup-instrument.txt \
  || echo "INSTRUMENT DIAG: adb/instrument pipeline failed (rc=$?) - partial output above; the grep assert below records the failure"
# Named setup captures via the same verified pull: a missing/failed/error pull is
# logged and NOT kept (never an empty stub), and never aborts the run before the
# failure-evidence pull below; the instrument grep assert keeps the exit semantics.
for capture in setup-before-selection setup-selected-pc setup-selected-address setup-cancel-settings updates-success updates-expired; do
  pull_device_file "bm-$capture.png" screenshots
done
# FailureDumpRule evidence (screenshot + window hierarchy + logcat, plus the paired
# 4s-later recurrence capture) is written on ANY instrumented failure, and the setup
# tests write their own *-fail captures on reveal failures - none of it was ever
# pulled: runs 45547260244 and 45549797139 failed with zero failure pixels (the old
# lines also read /sdcard root while the writers use the files dir). Placement: after
# all instrument asserts, before the script's existing exit checks, so a failure is
# collected first and still propagates through the unchanged grep asserts.
if dump_listing=$(adb shell "ls /sdcard/Android/data/com.bingemote/files/ 2>/dev/null"); then :; else
  ls_rc=$?; echo "PULL DIAG: evidence dir listing failed (rc=$ls_rc) - cannot confirm which failure evidence exists this run"; dump_listing=""
fi
dumps=$(printf '%s\n' "$dump_listing" | tr -d '\r' | grep -E '^bm-(dump|andialog|dismissed-dialogs|setup-selected-pc-fail|setup-pin-fail|setup-viewport|setup-confirmed-address-fail)' || true)
if [ -z "$dumps" ]; then echo "PULL DIAG: no FailureDumpRule/test-failure evidence files listed (none written, or listing failed above)"; fi
for dump in $dumps; do pull_device_file "$dump" screenshots; done
if ! grep -q '^OK (' screenshots/automatic-setup-instrument.txt; then
  # Runs AFTER the capture and failure-evidence pulls above, so the retry cannot overwrite the original run's evidence.
  # Known-flake retry, same validator as focused-ui.sh. Expected count is derived from SOURCE (the @Test
  # methods of the two classes named in the -e class list above), never from the run's own summary.
  AUTO_TESTS=$(cat app/src/androidTest/java/com/bingemote/AutomaticOnlySetupTest.kt app/src/androidTest/java/com/bingemote/AutoSetupCheckTest.kt app/src/androidTest/java/com/bingemote/HelperMoveFixtureTest.kt | grep -cE '^[[:space:]]*@Test' || true)
  if bash scripts/flake-retry.sh screenshots/automatic-setup-instrument.txt screenshots/automatic-setup-flake-retry.txt "$AUTO_TESTS"; then
    echo 'ASSERT NOTE: automatic-only setup known flake(s) passed on retry; see automatic-setup-flake-retry.txt'
  else
    echo 'ASSERT FAIL: automatic-only setup tests failed'; SEEK_FAIL=1
  fi
fi
# Preserve the original instrumentation/retry verdict even if tracing is unavailable.
adb logcat -d -s BMAddrTrace:I > screenshots/automatic-setup-address-probe.txt || true
if [ "$ADDRESS_ATRACE" -eq 1 ]; then
  trace_file=$(mktemp)
  if adb shell atrace --async_stop input > "$trace_file" 2>> screenshots/automatic-setup-atrace-status.txt; then
    grep -E 'entries-in-buffer|BMAddrTrace:|publishMotionEvent\(inputChannel=|publishKeyEvent\(inputChannel=|prepareDispatchCycleLocked\(inputChannel=' "$trace_file" > screenshots/automatic-setup-input-targets.txt || true
  fi
  rm -f "$trace_file"
fi
# Counter-region pixel proof: the seed counters after cancel/interruption must
# match the pre-gesture baseline exactly. This is the tree-independent check -
# a stale accessibility tree cannot fake pixels.
for tag in ring fills interrupted; do
  if file -b "screenshots/cancel-pixels-$tag-before.png" 2>/dev/null | grep -q 'PNG image' \
     && file -b "screenshots/cancel-pixels-$tag-after.png" 2>/dev/null | grep -q 'PNG image' \
     && bounds_ok "screenshots/cancel-bounds-$tag.txt"; then
    python3 scripts/pixel_region_compare.py \
      "screenshots/cancel-pixels-$tag-before.png" \
      "screenshots/cancel-pixels-$tag-after.png" \
      "screenshots/cancel-bounds-$tag.txt" 2>&1 | tee "screenshots/pixel-compare-$tag.txt" \
      || { echo "ASSERT FAIL: counters did not pixel-match the seed ($tag)"; SEEK_FAIL=1; }
  else
    echo "PULL DIAG: missing pixel-compare inputs for $tag"; SEEK_FAIL=1
  fi
done
# 6) Status-notice proposal renders (notification-simplification design review):
#    current vs proposed captures at the exact phone profile (1080x2310 @ 480).
#    "cur-*" states are forced through the REAL UI; "prop-*" use DEBUG-only mock
#    state (the proposed hero note line) - illustrative, not shipped UI.
adb shell wm size 1080x2310
adb shell wm density 480
for case in cur-g prop-g cur-e prop-e prop-unpaired prod-e prod-unpaired; do
  adb shell am force-stop com.bingemote
  adb shell am start -n com.bingemote/.MainActivity --es screen main --es statuscase "$case" >/dev/null
  sleep 6
  dismiss_anr
  adb exec-out screencap -p > "screenshots/status-$case.png" 2>/dev/null || echo "PULL DIAG: status-$case"
  sz=$(stat -c%s "screenshots/status-$case.png" 2>/dev/null || echo 0)
  if [ "$sz" -gt 20 ] && file -b "screenshots/status-$case.png" | grep -q 'PNG image'; then
    echo "PULLED: status-$case.png ($sz bytes)"
  else
    echo "PULL DIAG: failed/invalid: status-$case.png ($sz bytes)"
  fi
done
adb shell wm size reset
adb shell wm density reset
[ "$SEEK_FAIL" -eq 0 ] || exit 1
# Small phone, same aspect ratio as the reference (~2.14): everything should
# shrink to one uniform scale (296/360 ~ 0.82), gaps included.
adb shell wm size 740x1583
adb shell wm density 400
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main >/dev/null
sleep 8
dismiss_anr
adb exec-out screencap -p > screenshots/main-small.png
# Taller phone, same width: nothing scales, the equal gaps just grow.
adb shell wm size 1080x2800
adb shell wm density 480
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main >/dev/null
sleep 8
dismiss_anr
adb exec-out screencap -p > screenshots/main-tall.png

# --- Prototype review captures (verify branches only): 420dpi settings redesign,
# pressed states, and a short press recording. 420dpi per the design owner's ask. ---
adb shell wm size 1080x2310
adb shell wm density 420
adb shell settings put system font_scale 1.0
shoot "settings" "-420"
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen settings --es pcdemo true >/dev/null
sleep 8
dismiss_anr
adb exec-out screencap -p > "screenshots/settings-top-420.png"
adb shell input swipe 540 1553 540 518 400
sleep 2
adb exec-out screencap -p > "screenshots/settings-power-420.png"
adb shell input swipe 540 1553 540 518 400
sleep 2
adb exec-out screencap -p > "screenshots/settings-feel-420.png"
adb shell input swipe 540 1553 540 700 400
sleep 2
adb exec-out screencap -p > "screenshots/settings-feel2-420.png"

center_of() { # $1 text or content-desc, prints "X Y" center of the first match
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 1
  local B
  B=$(adb shell cat /sdcard/ui.xml | tr '<' '\n' | grep "$1" | grep -o 'bounds="\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]"' | head -1 | grep -o '[0-9]*' | tr '\n' ' ')
  [ -z "$B" ] && return 1
  echo "$B" | awk '{printf "%d %d", ($1+$3)/2, ($2+$4)/2}'
}

# Pressed-state stills on the main screen (demo status so Play is live).
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --ez demostatus true >/dev/null
sleep 8
dismiss_anr
PLAY=$(center_of '"Play"') || PLAY=$(center_of '"Pause"')
GEAR=$(center_of 'content-desc="Settings"')
echo "play=$PLAY gear=$GEAR" > screenshots/proto-coords.txt
if [ -n "${PLAY:-}" ]; then
  adb shell input swipe $PLAY $PLAY 9000 &
  HOLD=$!
  for i in 1 2 3 4; do
    sleep 1.6
    adb exec-out screencap -p > screenshots/play-pressed-420-$i.png
  done
  wait $HOLD || true
fi
if [ -n "${GEAR:-}" ]; then
  adb shell input swipe $GEAR $GEAR 5000 &
  HOLD=$!
  for i in 1 2; do
    sleep 1.6
    adb exec-out screencap -p > screenshots/gear-pressed-420-$i.png
  done
  wait $HOLD || true
fi

# Short recording: play sink, gear sink into settings, both toggles flipped.
adb shell am force-stop com.bingemote
adb shell am start -n com.bingemote/.MainActivity --es screen main --ez demostatus true --es pcdemo true >/dev/null
sleep 8
dismiss_anr
PLAY=$(center_of '"Play"') || PLAY=$(center_of '"Pause"')
GEAR=$(center_of 'content-desc="Settings"')
adb shell screenrecord --time-limit 60 /sdcard/proto.mp4 &
REC=$!
sleep 2
[ -n "${PLAY:-}" ] && adb shell input swipe $PLAY $PLAY 1200
sleep 2
[ -n "${GEAR:-}" ] && adb shell input tap $GEAR
sleep 3
flip() { # $1 label: tap its row twice (off, back on) if it is on screen
  local C
  C=$(center_of ""$1"") || return 0
  [ -z "$C" ] && return 0
  adb shell input tap $C
  sleep 2
  adb shell input tap $C
  sleep 1
}
flip "Vibrate on press"
flip "Controls on lock screen"
flip "Show volume on PC screen"
sleep 1
adb shell input swipe 540 1553 540 900 400
sleep 2
wait $REC || true
adb pull /sdcard/proto.mp4 screenshots/proto-press.mp4 >/dev/null 2>&1 || true
adb shell rm /sdcard/proto.mp4 || true

adb shell wm size reset
adb shell wm density reset
adb logcat -d | grep BMLayout > screenshots/layout-metrics.txt || true
adb logcat -d -s AndroidRuntime:E > screenshots/runtime-errors.txt
if grep -q 'FATAL EXCEPTION' screenshots/runtime-errors.txt; then cat screenshots/runtime-errors.txt; exit 1; fi
