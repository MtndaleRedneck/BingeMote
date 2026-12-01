#!/usr/bin/env bash
# Runs the ACTUAL strict-summary tail of scripts/focused-ui.sh under the SAME shell options as the
# script (set -euo pipefail) against fixtures. Healthy 43 must PASS; every bad shape must FAIL.
set -uo pipefail
tail_part=$(sed -n '/^# Strict summary/,$p' scripts/focused-ui.sh)
hdr=$(sed -n '1p' scripts/focused-ui.sh)   # the script's own "set -euo pipefail"
[ "$hdr" = "set -euo pipefail" ] || { echo "BAD  focused-ui.sh line 1 is not set -euo pipefail"; exit 1; }
w=$(mktemp -d); mkdir -p "$w/focused-ui"; fail=0
run() { # $1 want(pass|fail) $2 label ; fixture on stdin
  cat > "$w/focused-ui/tests.txt"
  (cd "$w" && bash -c "$hdr"$'\n'"$tail_part" >"$w/out.txt" 2>&1); rc=$?
  if [ "$1" = pass ] && [ $rc -eq 0 ] && grep -q 'FOCUSED-UI GATE PASS' "$w/out.txt"; then echo "ok   $2 -> PASS"
  elif [ "$1" = fail ] && [ $rc -ne 0 ] && grep -q 'FOCUSED-UI GATE FAIL' "$w/out.txt"; then echo "ok   $2 -> FAIL (gate message)"
  else echo "BAD  $2: want $1 rc=$rc"; cat "$w/out.txt"; fail=1; fi
}
blocks() { for i in $(seq 1 "$2"); do printf 'INSTRUMENTATION_STATUS: numtests=%s\r\nINSTRUMENTATION_STATUS: test=t%s\r\n' "$1" "$i"; done; }
run pass "healthy 43 blocks + OK (43 tests), CRLF" < <({ blocks 43 86; printf '\r\nOK (43 tests)\r\n\r\n'; })
run fail "one block numtests=42" < <({ blocks 43 85; blocks 42 1; printf 'OK (43 tests)\r\n'; })
run fail "no numtests" < <(printf 'OK (43 tests)\r\n')
run fail "OK (42 tests)" < <({ blocks 43 86; printf 'OK (42 tests)\r\n'; })
run fail "FAILURES!!! present" < <({ blocks 43 86; printf 'FAILURES!!!\r\nTests run: 43,  Failures: 1\r\n'; })
run fail "process crashed" < <({ blocks 43 86; printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\n'; })
run fail "healthy OK(43) + FAILURES!!! marker" < <({ blocks 43 86; printf 'FAILURES!!!\r\nTests run: 43,  Failures: 1\r\n\r\nOK (43 tests)\r\n'; })
run fail "healthy OK(43) + Process crashed marker" < <({ blocks 43 86; printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\r\nOK (43 tests)\r\n'; })
run fail "healthy OK(43) + INSTRUMENTATION_FAILED marker" < <({ blocks 43 86; printf 'INSTRUMENTATION_FAILED: com.bingemote.test\r\nOK (43 tests)\r\n'; })
run fail "empty file" < <(:)
[ $fail -eq 0 ] && echo "FOCUSED-UI SUMMARY SELFTEST PASS" || { echo "FOCUSED-UI SUMMARY SELFTEST FAIL"; exit 1; }
