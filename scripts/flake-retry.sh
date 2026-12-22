#!/usr/bin/env bash
# Bounded retry for the two tests on the standing known-flakes list, and the ONE validator both
# callers (focused-ui.sh, screenshots.sh) use. Usage:
#   flake-retry.sh <instrument-output.txt> <retry-output.txt> <expected-test-count>
# Exit 0 only when ALL hold: no crash/instrumentation-failure marker; the summary reports exactly
# <expected-test-count> tests run and N failures (1 <= N <= MAX_FLAKES); the failure list has exactly N
# entries, all in a recognized format, no duplicates, and every one is on the allowlist; and each failed
# test, re-run alone once, exits 0 with exactly "OK (1 test)" and no failure marker. Anything else exits 1
# (fail closed). The original output is never edited; the retry output is kept beside it.
set -euo pipefail
out="$1"; retry="$2"; expected="$3"
MAX_FLAKES=2
ALLOW=(
  "connectedThenDropReadsZeroThenReconnects com.bingemote.DisconnectedHomeUiTest"
  "pairEntryNeedsSelectedPcOrConfirmedAddress com.bingemote.AutomaticOnlySetupTest"
)
MARKERS='INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg|Process crashed'
ADB="${ADB:-adb}"
refuse() { echo "FLAKE RETRY REFUSED: $1"; if [ "${FOCUSED_RAW_RETRY:-0}" -eq 1 ]; then exit 42; else exit 1; fi; }
# Focused-only raw mode reports 2 for unusable evidence, not a real assertion red.
bad_retry() { echo "FLAKE RETRY INCOMPLETE: $1"; exit 2; }
: > "$retry"
clean=$(mktemp); one=$(mktemp); trap 'rm -f "$clean" "$one"' EXIT
tr -d '\r' < "$out" > "$clean"   # files, not pipes: grep -q on a pipe can SIGPIPE the writer under pipefail
! grep -Eq "$MARKERS" "$clean" || refuse "crash or instrumentation failure marker in the run output"
# Summary: exactly one "Tests run: <expected>, Failures: N" line.
sum=$(grep -E '^Tests run: [0-9]+, +Failures: [0-9]+$' "$clean" || true)
[ -n "$sum" ] && [ "$(printf '%s\n' "$sum" | wc -l)" -eq 1 ] || refuse "no single 'Tests run' summary line"
ran=$(printf '%s\n' "$sum" | sed -E 's/^Tests run: ([0-9]+),.*/\1/'); reported=$(printf '%s\n' "$sum" | sed -E 's/.*Failures: ([0-9]+)$/\1/')
[ "$ran" -eq "$expected" ] || refuse "run executed $ran tests, expected $expected"
{ [ "$reported" -ge 1 ] && [ "$reported" -le "$MAX_FLAKES" ]; } || refuse "reported failures $reported (allowed 1..$MAX_FLAKES)"
# In the raw -r stream (focused-ui) each failed test has an INSTRUMENTATION_STATUS_CODE: -2 block; when present
# that count must equal the reported failures too (a third, independent count).
codes=$(grep -c '^INSTRUMENTATION_STATUS_CODE: -2$' "$clean" || true)
if grep -q '^INSTRUMENTATION_STATUS_CODE:' "$clean"; then
  [ "$codes" -eq "$reported" ] || refuse "$codes failed status blocks (code -2) vs $reported reported"
fi
# Failure entries: every numbered entry must parse; counts must agree three ways; no duplicates.
n_entries=$(grep -cE '^[0-9]+\) ' "$clean" || true)
mapfile -t failed < <(sed -nE 's/^[0-9]+\) ([A-Za-z0-9_]+)\(([A-Za-z0-9_.]+)\)$/\1 \2/p' "$clean")
[ "$n_entries" -eq "$reported" ] || refuse "$n_entries failure entries vs $reported reported"
[ "${#failed[@]}" -eq "$reported" ] || refuse "${#failed[@]} parseable failure entries vs $reported reported (unrecognized entry)"
[ "$(printf '%s\n' "${failed[@]}" | sort -u | wc -l)" -eq "$reported" ] || refuse "duplicate failure entries"
for f in "${failed[@]}"; do
  ok=0; for a in "${ALLOW[@]}"; do [ "$f" = "$a" ] && ok=1; done
  [ "$ok" -eq 1 ] || refuse "failure outside the known-flakes list: ${f% *}"
done
for f in "${failed[@]}"; do
  m="${f% *}"; c="${f#* }"
  echo "FLAKE RETRY: re-running $c#$m once" | tee -a "$retry"
  rc=0
  if [ "${FOCUSED_RAW_RETRY:-0}" -eq 1 ]; then
    "$ADB" shell am instrument -w -r -e class "$c#$m" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner > "$one" 2>&1 || rc=$?
    tr -d '\r' < "$one" > "$clean"; cat "$clean" >> "$retry"; cat "$clean"
    [ "$rc" -eq 0 ] || bad_retry "adb exited $rc"
    result=$(awk -v want=1 -v expected_class="$c" -v expected_test="$m" -f "$(dirname "$0")/classify-raw-instrumentation.awk" "$clean") || bad_retry "could not classify output"
    case "$result" in
      pass) ;;
      assertion-red) refuse "exact isolated retry completed with assertion failure" ;;
      *) bad_retry "no terminal, complete assertion/green result" ;;
    esac
  else
    rc=0; "$ADB" shell am instrument -w -e class "$c#$m" com.bingemote.test/androidx.test.runner.AndroidJUnitRunner > "$one" 2>&1 || rc=$?
    tr -d '\r' < "$one" > "$clean"; cat "$clean" >> "$retry"; cat "$clean"
    [ "$rc" -eq 0 ] || refuse "retry of $c#$m exited $rc"
    ! grep -Eq "$MARKERS" "$clean" || refuse "failure marker in the retry output of $c#$m"
    # OK (1 test) alone is not trusted: any failure summary, failure list or -2 status block in the same output refuses.
    ! grep -Eq 'FAILURES!!!|^Tests run:.*Failures:|^There w(as|ere) [0-9]+ failure|^INSTRUMENTATION_STATUS_CODE: -2' "$clean" || refuse "retry of $c#$m output carries a failure summary or failed status block"
    [ "$(grep -cx 'OK (1 test)' "$clean" || true)" -eq 1 ] || refuse "retry of $c#$m did not return OK (1 test)"
  fi
  msg="FLAKE RETRY used: $c#$m (failed once, passed alone; reported, not hidden)"
  echo "$msg" | tee -a "$retry"
  echo "::warning::$msg"
  [ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "- $msg" >> "$GITHUB_STEP_SUMMARY"
done
exit 0
