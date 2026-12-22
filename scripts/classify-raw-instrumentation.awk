# AndroidJUnitRunner am instrument -w -r. Print pass, assertion-red, or incomplete.
# Shell/tee status is checked independently by the caller.
BEGIN {
  if (expected_scope != "") {
    size = split(expected_scope, scope_parts, ",")
    for (i = 1; i <= size; i++) {
      if (split(scope_parts[i], pair, ":") != 2 || pair[1] !~ /^[A-Za-z0-9_.$]+$/ ||
          pair[2] !~ /^[1-9][0-9]*$/ || pair[1] in class_count) bad = 1
      class_count[pair[1]] = pair[2]+0
      pinned_total += pair[2]+0
    }
    if (pinned_total != want+0) bad = 1
  }
}
{ sub(/\r$/, ""); if (NF) last = NR }
/^INSTRUMENTATION_FAILED|^INSTRUMENTATION_ABORTED|^INSTRUMENTATION_RESULT: shortMsg|^Process crashed/ { bad = 1 }
/^INSTRUMENTATION_STATUS:/ { status_fields++; if (result) bad = 1 }
/^INSTRUMENTATION_STATUS: class=/ { cls = substr($0, index($0, "=")+1); ncls++ }
/^INSTRUMENTATION_STATUS: current=/ { cur = substr($0, index($0, "=")+1); ncur++ }
/^INSTRUMENTATION_STATUS: test=/ { test = substr($0, index($0, "=")+1); ntest++ }
/^INSTRUMENTATION_STATUS: numtests=/ {
  counts++; ncount++
  if ($0 != "INSTRUMENTATION_STATUS: numtests=" want || result) bad = 1
}
/^INSTRUMENTATION_STATUS_CODE:/ {
  identity = test "(" cls ")"
  if (result || ncls != 1 || ncur != 1 || ntest != 1 || ncount != 1 ||
      cur !~ /^[1-9][0-9]*$/ || cur+0 > want+0 || cls !~ /^[A-Za-z0-9_.$]+$/ || test !~ /^[A-Za-z0-9_]+$/ ||
      (expected_class != "" && cls != expected_class) || (expected_test != "" && test != expected_test)) bad = 1
  if ($0 == "INSTRUMENTATION_STATUS_CODE: 1") {
    if (started != finished || cur+0 != started+1 || start_identity[identity]++) bad = 1
    if (expected_scope != "" && (!(cls in class_count) || ++observed_count[cls] > class_count[cls])) bad = 1
    started++; last_started = identity
  } else if ($0 == "INSTRUMENTATION_STATUS_CODE: 0" || $0 == "INSTRUMENTATION_STATUS_CODE: -2") {
    if (started != finished+1 || cur+0 != started || identity != last_started) bad = 1
    finished++
    if ($0 == "INSTRUMENTATION_STATUS_CODE: 0") succeeded++
    else { failed++; failed_identity[identity] = 1 }
  } else bad = 1
  ncls = ncur = ntest = ncount = status_fields = 0
}
/^INSTRUMENTATION_RESULT: stream=/ { if (status_fields) bad = 1; result++; result_line = NR }
/^OK \(/ { ok++; ok_line = NR; good_ok = ($0 == "OK (" want (want == 1 ? " test)" : " tests)")) }
/^FAILURES!!!$/ { red++; red_line = NR }
/^Tests run:/ {
  sums++; sum_line = NR
  good_sum = ($0 ~ ("^Tests run: " want ",[[:space:]]+Failures: [1-9][0-9]*$"))
  n = $0; sub(/^.*Failures: /, "", n)
}
/^[0-9]+\) / {
  if (pending) bad = 1
  entries++; pending = 1
  detail = $0; sub(/^[0-9]+\) /, "", detail)
  if (!result || red || $0 !~ /^[0-9]+\) [A-Za-z0-9_]+\([A-Za-z0-9_.$]+\)$/ ||
      seen[detail]++ || !failed_identity[detail]) bad = 1
  next
}
pending && NF {
  pending = 0
  if ($0 !~ /^(java\.lang\.AssertionError|junit\.framework\.AssertionFailedError|(org\.junit|junit\.framework)\.ComparisonFailure)(:|$)/) bad = 1
}
/^INSTRUMENTATION_CODE:/ { terminal++; terminal_line = NR; good_terminal = ($0 == "INSTRUMENTATION_CODE: -1") }
END {
  for (c in class_count) if (observed_count[c] != class_count[c]) bad = 1
  if (bad || status_fields || pending || result != 1 || terminal != 1 || !good_terminal || terminal_line != last ||
      counts != 2*want || started != want || finished != want || succeeded+failed != want) print "incomplete"
  else if (ok == 1 && good_ok && result_line < ok_line && ok_line < terminal_line && !red && !sums && !failed && !entries) print "pass"
  else if (!ok && red == 1 && sums == 1 && good_sum && n == entries && entries == failed &&
      result_line < red_line && red_line < sum_line && sum_line < terminal_line) print "assertion-red"
  else print "incomplete"
}
