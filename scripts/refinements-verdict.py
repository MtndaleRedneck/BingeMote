"""Reduce private AndroidJUnitRunner output to a fixed, allowlisted verdict."""
import re
import sys
from pathlib import Path

CLASS = "com.bingemote.RefinementsUiTest"
TESTS = {
    "yourPcUnpairedIsHonest": "your_pc_unpaired",
    "yourPcCaptionAndPairButtonFit": "your_pc_caption",
    "lookAndFeelCombinesAccentAndSwitchesWithoutFlashSelector": "look_and_feel",
}
MATRIX_CLASS = "com.bingemote.NotificationTapMatrixTest"
MATRIX_ALIASES = {
    "startupAndStoppedPollDoNotPostUntilPlaybackIsVerified": "matrix_startup",
    "playingCardRestoresAfterRemovalButPausedDoesNot": "matrix_playing_restore",
    "delayedDeleteEvidenceSurvivesServiceTeardown": "matrix_swipe_teardown",
    "silentPlayingPostSuppressionDoesNotRetireTheOldDelete": "matrix_silent_suppression",
    "silentlyShedUpdateKeepsTheEarlierVisibleRowsActionsLive": "matrix_retained_render",
    "backgroundItemChangeReplacesAnIncompatibleRowWithoutStoppingDiscovery": "matrix_background_replacement",
    "capPreservesTheCompatibleRetainedRowAndItsAction": "matrix_cap_preserves_actions",
    "delayedOldDeleteWithdrawsAReplacementPausedCard": "matrix_delayed_old_delete",
    "normalServiceShutdownDoesNotConcealPausedPlaybackAfterRestart": "matrix_normal_shutdown",
    "cardExpiresDuringAStalledPoll": "matrix_expiry",
    "oldVolumeReadCannotWriteAfterDismissalAndPlayingRepost": "matrix_volume_retired",
    "coldBackgroundActionDoesNotStartControls": "matrix_cold_action",
    "connectedAllFiveAcknowledgeOnce": "matrix_connected",
    "lostConnectionWithdrawsCardAndLeaksNothing": "matrix_lost_connection",
    "appOffSuppressesAllFive": "matrix_app_off",
    "systemOffSuppressesAllFive": "matrix_system_off",
    "unknownAndStartNeverAcknowledge": "matrix_unknown_and_start",
}
PREFIX_TESTS = {
    MATRIX_CLASS: tuple(MATRIX_ALIASES),
    "com.bingemote.HapticTickTest": (
        "actionFiresTick",
        "appSettingOffSuppressesTick",
        "systemSwitchOffSuppressesTick",
        "pollNeverTicks",
    ),
    "com.bingemote.ImmediateFlipTest": (
        "glyphFlipsBeforeVlcAnswersAndNeverRevertsOnSuccess",
        "disconnectedPlayIsTappableNoOp",
        "knownLostConnectionDoesNotFlip",
        "rapidDoubleTapEndsConsistentWithPc",
        "staleInflightPollDoesNotUndoFlip",
        "pollPausedAfterEpochCheckCannotOverwriteNewerPlay",
        "pollCannotRevertPlayBeforeCommandDelivery",
        "staleFailedPollCannotInvalidateNewerAction",
        "reversedDeliveryDoubleTapPreservesParity",
        "throwingOptimisticPostReleasesPendingAndPollingResumes",
        "cancelledBeforeCoroutineEntryReleasesPendingAndPollingResumes",
        "heldStatusReturnAfterDestructionCannotPost",
        "heldPlaybackFailureAfterDestructionCannotRevert",
        "lateFailureDoesNotStompNewerPress",
    ),
    "com.bingemote.DisconnectedPlaybackTest": (
        "appDisconnectedTapKeepsStateAndSendsNothing",
        "disconnectedPresentationReadsZeroButKeepsCache",
        "appLostConnectionDoesNotFlipCachedPausedState",
    ),
}
FIELDS = ("class", "test", "current", "numtests")
LOOK_AND_FEEL = "lookAndFeelCombinesAccentAndSwitchesWithoutFlashSelector"
BOUNDS = re.compile(
    r"java\.lang\.AssertionError: Accent controls should precede the three switches; "
    r"expected \[[^\r\n]*\] but was \[[^\r\n]*\]; "
    r"LF_BOUNDS: ((?:[0-4]=(?:absent|-?\d{1,5}(?:,-?\d{1,5}){3});){5}|unavailable)"
    r"(?:; LF_PREFIX: ([01]{2})((?:/[0-4x]{5}){1,24}))?",
    re.ASCII,
)


PROBES = {
    "cancel_launch": (
        "com.bingemote.CancelGestureLaunchProbeTest", "demoLaunchShowsSeededTimeAndPause",
        "CG_PROBE", ("seed_observed", "seed_present", "play_present", "pause_present"),
    ),
}


def verdict(lines, scope="isolated"):
    probe = PROBES.get(scope)
    probe_bits = None
    if probe:
        classes = {probe[0]: (probe[1],)}
    elif scope == "matrix":
        classes = {MATRIX_CLASS: tuple(MATRIX_ALIASES)}
    elif scope in ("isolated", "prefix"):
        classes = dict(PREFIX_TESTS) if scope == "prefix" else {}
        classes[CLASS] = tuple(TESTS)
    else:
        raise ValueError
    expected_tests = {(cls, name) for cls, names in classes.items() for name in names}
    expected_order = [cls for cls, names in classes.items() for _ in names]
    count = len(expected_tests)
    pending, started, ended, ordinals = {}, {}, {}, set()
    final, section = False, False
    summaries = []
    bounds, initial, samples = None, None, None
    for line in lines:
        if line.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED", "INSTRUMENTATION_RESULT: shortMsg=")):
            raise ValueError
        if line.startswith("INSTRUMENTATION_STATUS: "):
            if section or final:
                raise ValueError
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if key in ("Error", "error", "shortMsg"):
                raise ValueError
            if key in (*FIELDS, "stack"):
                if key in pending:
                    raise ValueError
                pending[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            code = line.partition(":")[2].strip()
            cls, name = pending.get("class"), pending.get("test")
            test = (cls, name)
            ordinal = pending.get("current", "")
            if (section or final or test not in expected_tests or pending.get("numtests") != str(count)
                    or not re.fullmatch(r"[1-9][0-9]?", ordinal) or int(ordinal) > count
                    or expected_order[int(ordinal) - 1] != cls):
                raise ValueError
            if "stack" in pending and code in ("0", "1"):
                raise ValueError
            if code == "1":
                if test in started or ordinal in ordinals or set(started) != set(ended) or int(ordinal) != len(started) + 1:
                    raise ValueError
                started[test] = ordinal
                ordinals.add(ordinal)
            elif code in ("0", "-1", "-2"):
                if started.get(test) != ordinal or test in ended:
                    raise ValueError
                ended[test] = code
                # Only the selected test's own terminal assertion can supply probe bits.
                if probe and test == probe[:2] and code == "-2":
                    marker = re.fullmatch(
                        rf"java\.lang\.AssertionError: {probe[2]}:([01x]{{{len(probe[3])}}})",
                        pending.get("stack", ""),
                    )
                    if marker:
                        probe_bits = marker[1]
                # Only the stack field of this test's own assertion-failure record counts.
                if test == (CLASS, LOOK_AND_FEEL) and code == "-2":
                    match = BOUNDS.fullmatch(pending.get("stack", ""))
                    if match:
                        if match[1] != "unavailable":
                            values = [entry.split("=") for entry in match[1].rstrip(";").split(";")]
                            if [key for key, _ in values] == list("01234"):
                                bounds = [value for _, value in values]
                        if scope == "prefix" and match[2]:
                            candidate = match[3].lstrip("/").split("/")
                            if all(sorted(row.replace("x", "")) == list("01234"[:len(row.replace("x", ""))]) for row in candidate):
                                initial, samples = match[2], candidate
            else:
                raise ValueError
            pending.clear()
        elif line.startswith("INSTRUMENTATION_RESULT: stream="):
            if section or pending or set(ended) != expected_tests:
                raise ValueError
            section = True
        elif line.startswith("INSTRUMENTATION_CODE:"):
            if not section or final or line != "INSTRUMENTATION_CODE: -1":
                raise ValueError
            final = True
        elif line.startswith(("OK (", "Tests run:", "FAILURES!!!")):
            if not section or final:
                raise ValueError
            summaries.append(line)
    failed = sum(code != "0" for code in ended.values())
    expected = ["FAILURES!!!", f"Tests run: {count},  Failures: {failed}"] if failed else [f"OK ({count} {'test' if count == 1 else 'tests'})"]
    if not final or len(summaries) != len(expected) or any(a.split() != b.split() for a, b in zip(summaries, expected)):
        raise ValueError
    if probe:
        label = "cancel_seed_pause" if scope == "cancel_launch" else scope
        print(f"{label}: {'PASS' if ended[probe[:2]] == '0' else 'FAIL'}")
        if probe_bits is not None:
            for label, bit in zip(probe[3], probe_bits):
                print(f"{label}: {bit}")
    if scope == "prefix":
        for cls, names in PREFIX_TESTS.items():
            passed = sum(ended[(cls, name)] == "0" for name in names)
            print(f"{cls.split('.')[-1]}: {passed}/{len(names)} passed")
    if MATRIX_CLASS in classes:
        for name, label in MATRIX_ALIASES.items():
            print(f"{label}: {'PASS' if ended[(MATRIX_CLASS, name)] == '0' else 'FAIL'}")
    if CLASS in classes:
        for name, label in TESTS.items():
            test = (CLASS, name)
            order = f" (ordinal {started[test]})" if scope == "prefix" else ""
            print(f"{label}: {'PASS' if ended[test] == '0' else 'FAIL'}{order}")
    if initial is not None:
        print(f"initial_notification_controls: {initial[0]}")
        print(f"initial_notification_permission: {initial[1]}")
        for i, row in enumerate(samples, 1):
            print(f"viewport_{i}_label_ranks: {row}")
    if bounds is not None:
        for label, value in zip(("section", "accent", "vibrate", "shade", "pc_volume"), bounds):
            print(f"{label}_bounds: {value}")
    return int(bool(failed))


if __name__ == "__main__":
    try:
        sys.exit(verdict(Path(sys.argv[1]).read_text(errors="replace").splitlines(), sys.argv[2] if len(sys.argv) > 2 else "isolated"))
    except (OSError, ValueError):
        print("Refinements diagnosis: INVALID OR INCOMPLETE RUNNER OUTPUT")
        sys.exit(1)
