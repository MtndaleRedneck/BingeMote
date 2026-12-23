#!/usr/bin/env bash
set -euo pipefail
umask 077
raw=$(mktemp)
verdicts=$(mktemp)
trace=$(mktemp)
trap 'rm -f "$raw" "$verdicts" "$trace"' EXIT
rc=0
BINGE_ORDINARY_STOCK_QUALIFICATION=1 BINGE_STOCK_PHASE_ONLY=1 BINGE_FOCUSED_VERDICTS="$verdicts" \
  bash scripts/focused-ui.sh >"$raw" 2>&1 || rc=$?
adb logcat -d -v brief -s BingeStockPhase:I >"$trace" 2>>"$raw" || :
if ! python3 - "$trace" "$rc" <<'M3AR'
import re, sys
cases = ('DELAYED_CLEAR','UNANSWERED_DETACH','UNHELD_LEASE')
phases = 'FIXTURE SHADE_OPEN SHADE_OPEN_FALSE READ_LEASE ROW_READY SELECT_LEASE FIND_ROW REFRESH_ROW CHECK_DISMISS_ACTION CHECK_ACTIVE_WINDOW DISPATCH SHADE_GONE OLD_CONTROLS_ABSENT OS_REASON_2 HELD_UNCREDITED REPLAY NATURAL_RECEIPT RECOVERY CLEANUP'.split()
entries={case:[] for case in cases}
order_pattern = re.compile(r'I/BingeStockPhase\(\s*[0-9]+\): STOCK_ORDER (playingSharedControlsStayOrReturnAfterPhysicalSwipe|delayedClearOfOldPausedCardRestoresOnlyTheStreamStop|newerPausedInteractionWinsAndASeparateClearRepairsWithoutControlsService|genuineSharedClearDeliveredAfterTeardownStillSuppressesSoloPaused|unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls|heldSoloStatusCannotBeCommittedToANewStreamGeneration|realOwnerExitAfterTheFinalAssertionGetsOneFollowUpPhase|heldOldStreamFailuresCannotEnterRepairOrRetargetSuccessor|admittedBadAuthNeverRepairsReplacementPairing|repeatedRecordValuesDoNotCarryAdoptAckOrClearAcrossGenerations|negativePollCannotClearAfterAGenerationOnlyWriter|pairingWriterWaitsUntilFinalNegativeWithdrawalIsFinished|sameItemVisiblePlayingOrPausedRestorationCanLoseControlsAndRestoreStopAgain|stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative|oneCardNoForegroundGapAcrossTheWholeLifecycle) (BEFORE|AFTER) ([01]{7}|UNKNOWN)')
pattern = re.compile(r'I/BingeStockPhase\(\s*[0-9]+\): STOCK_PHASE ('+'|'.join(cases)+r') ('+'|'.join(phases)+r') (ENTERED|PASS|FAIL)')
order_edges = {}
with open(sys.argv[1], encoding='utf-8', errors='replace') as src:
    for line in src:
        timing = order_pattern.fullmatch(line.rstrip('\r\n'))
        if timing:
            order_edges.setdefault(timing[1], []).append(timing[2])
            print('Stock order method='+timing[1]+' edge='+timing[2]+' state='+timing[3])
        m=pattern.fullmatch(line.rstrip('\r\n'))
        if m: entries[m[1]].append(m.groups()[1:])
fully_passed=True
for case, seq in entries.items():
    phase,result='NOT_STARTED','NO_RECORD'
    if seq:
        terminals=[x for x in seq if x[1]!='ENTERED']
        phase=seq[-1][0]
        if seq[0]!=('FIXTURE','ENTERED') or len(terminals)>1 or (terminals and (terminals[0]!=seq[-1] or len(seq)<2 or seq[-2][0]!=phase)):
            result='INCONSISTENT'
        else:
            result=terminals[0][1] if terminals else 'NO_TERMINAL'
        if ('SHADE_OPEN_FALSE','ENTERED') in seq:
            print('Stock diagnostic case='+case+' shade returned false')
    print('Stock diagnostic case='+case+' last='+phase+' result='+result)
    fully_passed &= result == 'PASS' and ('OS_REASON_2','ENTERED') in seq
order_complete = len(order_edges) == 15 and all(edges == ['BEFORE', 'AFTER'] for edges in order_edges.values())
print('Stock order coverage='+('EXACT15' if order_complete else 'INCOMPLETE'))
if sys.argv[2]=='0' and not (fully_passed and order_complete): sys.exit(1)
M3AR
then
    [ "$rc" -ne 0 ] || rc=1
fi
if [ "$rc" = 0 ]; then
    if ! awk -f scripts/qualify-named-stock-dismissals.awk focused-ui/StreamControlsCardTest.txt 2>>"$raw"; then
        printf '%s\n' 'Stock diagnostic missing exact named success records'
        rc=1
    fi
fi
if ! python3 scripts/project-focused-verdicts.py "$verdicts" focused-ui 2>>"$raw"; then
    printf '%s\n' 'Stock precursor verdicts unavailable (raw withheld)'
fi
printf 'Stock diagnostic exit=%d (raw withheld)\n' "$rc"
exit "$rc"
