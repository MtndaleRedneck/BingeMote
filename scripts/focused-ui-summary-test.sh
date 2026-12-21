#!/usr/bin/env bash
# Runs the ACTUAL strict-summary tail of scripts/focused-ui.sh under the SAME shell options as the
# script (set -euo pipefail) against fixtures. Healthy 54 must PASS; every bad shape must FAIL.
# Fixture counts mirror the EXPECTED_TESTS pin in focused-ui.sh (54, matching the EXPECTED_TESTS pin in focused-ui.sh):
# update BOTH in the same commit as any androidTest class-size change.
set -uo pipefail
# Only the pure summary/retry block belongs in this emulator-free self-test.
# Refuse a missing, repeated, or out-of-order boundary rather than executing a partial fixture.
tail_part=$(awk '
  /^# Strict summary:/ { if (started || ended) exit 2; started=1 }
  /^# Release regression coverage/ { if (!started || ended) exit 2; ended=1 }
  started && !ended { print }
  END { if (!started || !ended) exit 2 }
' scripts/focused-ui.sh) || { echo "BAD  focused-ui.sh summary boundaries"; exit 1; }
hdr=$(sed -n '1p' scripts/focused-ui.sh)   # the script's own "set -euo pipefail"
[ "$hdr" = "set -euo pipefail" ] || { echo "BAD  focused-ui.sh line 1 is not set -euo pipefail"; exit 1; }
w=$(mktemp -d); mkdir -p "$w/focused-ui"; fail=0
cp scripts/flake-retry.sh "$w/flake-retry.sh"   # the tail calls it as $(dirname "$0")/flake-retry.sh = ./flake-retry.sh
# Fake adb for the retry: prints OK (1 test) unless FAKE_RETRY=fail.
cat > "$w/adb" <<'FAKE'
#!/usr/bin/env bash
echo "$*" >> "${FAKE_ADB_LOG:-/dev/null}"
case "${FAKE_RETRY:-pass}" in
  fail) printf 'There was 1 failure:\r\nFAILURES!!!\r\nTests run: 1,  Failures: 1\r\n' ;;
  rc) printf '\r\nOK (1 test)\r\n'; exit 7 ;;
  mixed) printf 'FAILURES!!!\r\nTests run: 1,  Failures: 1\r\n\r\nOK (1 test)\r\n' ;;
  status2) printf 'INSTRUMENTATION_STATUS_CODE: -2\r\n\r\nOK (1 test)\r\n' ;;
  crash) printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n\r\nOK (1 test)\r\n' ;;
  *) printf '\r\nOK (1 test)\r\n' ;;
esac
FAKE
chmod +x "$w/adb"; export ADB="$w/adb"
run() { # $1 want(pass|fail) $2 label ; fixture on stdin
  cat > "$w/focused-ui/tests.txt"
  (cd "$w" && bash -c "$hdr"$'\n'"$tail_part" >"$w/out.txt" 2>&1); rc=$?
  if [ "$1" = pass ] && [ $rc -eq 0 ] && grep -q 'FOCUSED-UI GATE PASS' "$w/out.txt"; then echo "ok   $2 -> PASS"
  elif [ "$1" = fail ] && [ $rc -ne 0 ] && grep -q 'FOCUSED-UI GATE FAIL' "$w/out.txt"; then echo "ok   $2 -> FAIL (gate message)"
  else echo "BAD  $2: want $1 rc=$rc"; cat "$w/out.txt"; fail=1; fi
}
blocks() { for i in $(seq 1 "$2"); do printf 'INSTRUMENTATION_STATUS: numtests=%s\r\nINSTRUMENTATION_STATUS: test=t%s\r\n' "$1" "$i"; done; }
run pass "healthy 54 blocks + OK (54 tests), CRLF" < <({ blocks 54 86; printf '\r\nOK (54 tests)\r\n\r\n'; })
run fail "one block numtests=49" < <({ blocks 54 85; blocks 49 1; printf 'OK (54 tests)\r\n'; })
run fail "no numtests" < <(printf 'OK (54 tests)\r\n')
run fail "OK (49 tests)" < <({ blocks 54 86; printf 'OK (49 tests)\r\n'; })
run fail "FAILURES!!! present" < <({ blocks 54 86; printf 'FAILURES!!!\r\nTests run: 54,  Failures: 1\r\n'; })
run fail "process crashed" < <({ blocks 54 86; printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n'; })
run fail "healthy OK(54) + FAILURES!!! marker" < <({ blocks 54 86; printf 'FAILURES!!!\r\nTests run: 54,  Failures: 1\r\n\r\nOK (54 tests)\r\n'; })
run fail "healthy OK(54) + Process crashed marker" < <({ blocks 54 86; printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\nOK (54 tests)\r\n'; })
run fail "healthy OK(54) + INSTRUMENTATION_FAILED marker" < <({ blocks 54 86; printf 'INSTRUMENTATION_FAILED: com.bingemote.test\r\nOK (54 tests)\r\n'; })
run fail "empty file" < <(:)
flake() { printf 'There was 1 failure:\r\n1) %s\r\n\r\nFAILURES!!!\r\nTests run: 54,  Failures: 1\r\n' "$1"; }
two() { printf 'There were 2 failures:\r\n1) %s\r\n2) %s\r\n\r\nFAILURES!!!\r\nTests run: 54,  Failures: 2\r\n' "$1" "$2"; }
D='connectedThenDropReadsZeroThenReconnects(com.bingemote.DisconnectedHomeUiTest)'
A='pairEntryNeedsSelectedPcOrConfirmedAddress(com.bingemote.AutomaticOnlySetupTest)'
run pass "known flake D fails once, passes on retry" < <({ blocks 54 86; flake "$D"; })
run pass "known flake A fails once, passes on retry" < <({ blocks 54 86; flake "$A"; })
run pass "both known flakes, both pass on retry" < <({ blocks 54 86; two "$D" "$A"; })
FAKE_RETRY=fail run fail "known flake fails again on retry" < <({ blocks 54 86; flake "$D"; })
run fail "failure NOT on the list (SettingsScrollNavTest)" < <({ blocks 54 86; flake 'scroll(com.bingemote.SettingsScrollNavTest)'; })
run fail "known flake plus a real failure" < <({ blocks 54 86; two "$D" 'scroll(com.bingemote.SettingsScrollNavTest)'; })
run fail "known flake but run executed only 49 tests" < <({ blocks 54 86; printf 'There was 1 failure:\r\n1) %s\r\nFAILURES!!!\r\nTests run: 49,  Failures: 1\r\n' "$D"; })
run fail "known flake plus process crashed" < <({ blocks 54 86; flake "$D"; printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n'; })
FAKE_RETRY=rc run fail "retry says OK but adb exit status is nonzero" < <({ blocks 54 86; flake "$D"; })
FAKE_RETRY=mixed run fail "retry output has both a failure summary and OK (1 test)" < <({ blocks 54 86; flake "$D"; })
FAKE_RETRY=status2 run fail "retry output has a -2 status block next to OK (1 test)" < <({ blocks 54 86; flake "$D"; })
FAKE_RETRY=crash run fail "retry output carries a crash marker" < <({ blocks 54 86; flake "$D"; })
run fail "reported 2 failures but only 1 entry listed" < <({ blocks 54 86; printf 'There were 2 failures:\r\n1) %s\r\n\r\nFAILURES!!!\r\nTests run: 54,  Failures: 2\r\n' "$D"; })
run fail "second entry in an unrecognized format" < <({ blocks 54 86; printf 'There were 2 failures:\r\n1) %s\r\n2) weird[1](com.bingemote.Other)\r\n\r\nFAILURES!!!\r\nTests run: 54,  Failures: 2\r\n' "$D"; })
run fail "duplicate failure entries" < <({ blocks 54 86; two "$D" "$D"; })
run fail "no Tests run summary line" < <({ blocks 54 86; printf 'There was 1 failure:\r\n1) %s\r\nFAILURES!!!\r\n' "$D"; })
run fail "known flake with a second summary line" < <({ blocks 54 86; flake "$D"; printf 'Tests run: 54,  Failures: 1\r\n'; })
# The helper called the way screenshots.sh calls it (25 tests, derived count passed as argv 3):
printf 'There was 1 failure:\r\n1) %s\r\n\r\nFAILURES!!!\r\nTests run: 25,  Failures: 1\r\n' "$A" > "$w/auto.txt"
if bash "$w/flake-retry.sh" "$w/auto.txt" "$w/auto-retry.txt" 25 >/dev/null 2>&1 && grep -q 'FLAKE RETRY used' "$w/auto-retry.txt"; then echo "ok   screenshots-style call (25) passes and logs 'FLAKE RETRY used'"; else echo "BAD  screenshots-style call"; fail=1; fi
if bash "$w/flake-retry.sh" "$w/auto.txt" "$w/auto-retry.txt" 26 >/dev/null 2>&1; then echo "BAD  wrong expected count accepted"; fail=1; else echo "ok   wrong expected count (26) refused"; fi
# The retry must target exactly the failed class#method, once each.
: > "$w/adb.log"; export FAKE_ADB_LOG="$w/adb.log"
run pass "retry targets the right test (D)" < <({ blocks 54 86; flake "$D"; })
if [ "$(cat "$w/adb.log")" = "shell am instrument -w -e class com.bingemote.DisconnectedHomeUiTest#connectedThenDropReadsZeroThenReconnects com.bingemote.test/androidx.test.runner.AndroidJUnitRunner" ]; then echo "ok   adb was called once with exactly the failed class#method"; else echo "BAD  adb args: $(cat "$w/adb.log")"; fail=1; fi
unset FAKE_ADB_LOG
# Raw -r stream: status blocks with code -2 must equal the reported failures.
st2() { printf 'INSTRUMENTATION_STATUS_CODE: -2\r\n'; }
run pass "-r stream: one -2 block, one reported" < <({ blocks 54 86; st2; flake "$D"; })
run fail "-r stream: two -2 blocks but only one reported" < <({ blocks 54 86; st2; st2; flake "$D"; })
# The allowlist is pinned: growth needs this assertion changed in the same commit.
allow=$(sed -n '/^ALLOW=(/,/^)/p' scripts/flake-retry.sh | grep -E '^ +"' | tr -d ' ')
want=$(printf '%s\n' '"connectedThenDropReadsZeroThenReconnectscom.bingemote.DisconnectedHomeUiTest"' '"pairEntryNeedsSelectedPcOrConfirmedAddresscom.bingemote.AutomaticOnlySetupTest"')
if [ "$allow" = "$want" ]; then echo "ok   allowlist is exactly the two known flakes"; else echo "BAD  allowlist changed: update this pin in the same commit"; fail=1; fi
run fail "known flake but numtests block shrunk" < <({ blocks 54 85; blocks 49 1; flake "$D"; })
[ $fail -eq 0 ] && echo "FOCUSED-UI SUMMARY SELFTEST PASS" || { echo "FOCUSED-UI SUMMARY SELFTEST FAIL"; exit 1; }
