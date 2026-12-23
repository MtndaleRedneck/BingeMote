# Run only after the full strict instrumentation suites have passed. Report only
# predeclared test identities, never instrument output, axes, keys or receipts.
BEGIN {
    legacy = "com.bingemote.stream.StreamControlsCardTest"
    hosted = "com.bingemote.stream.HostedShadeWriterLifecycleTest"
    order[1] = legacy "#delayedClearOfOldPausedCardRestoresOnlyTheStreamStop"
    order[2] = legacy "#unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls"
    order[3] = legacy "#stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative"
    order[4] = hosted "#oneKeySurvivesRecentsAndPausingThenRestoresFreshPlayingWithoutCommand"
    for (i = 1; i <= 4; i++) wanted[order[i]] = 1
}
{ sub(/\r$/, "") }
FNR == 1 { cls = test = ""; ncls = ntest = 0 }
/^INSTRUMENTATION_STATUS: class=/ { cls = substr($0, index($0, "=")+1); ncls++ }
/^INSTRUMENTATION_STATUS: test=/ { test = substr($0, index($0, "=")+1); ntest++ }
/^INSTRUMENTATION_STATUS_CODE:/ {
    identity = cls "#" test
    if (identity in wanted) {
        if (ncls != 1 || ntest != 1) bad = 1
        if ($0 == "INSTRUMENTATION_STATUS_CODE: 1" && !started[identity] && !passed[identity]) started[identity]++
        else if ($0 == "INSTRUMENTATION_STATUS_CODE: 0" && started[identity] == 1 && !passed[identity]) passed[identity]++
        else bad = 1
    }
    cls = test = ""; ncls = ntest = 0
}
END {
    for (i = 1; i <= 4; i++) if (started[order[i]] != 1 || passed[order[i]] != 1) bad = 1
    if (bad) exit 1
    for (i = 1; i <= 4; i++) print "Stock dismissal qualification PASS " order[i]
}
