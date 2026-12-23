#!/usr/bin/env python3
"""Read a bounded synthetic-emulator log snapshot; emit fixed evidence only."""
import os
import re
import select
import shlex
import subprocess
import sys
import time
from collections import defaultdict
from decimal import Decimal

CASES = {
    "UNANSWERED_DETACH": "unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls",
    "PAUSED_STOP_ONLY": "aSwipedSharedCardRestoresOnlyTheStreamStopWhenPaused",
    "EXACT_LEASE": "exactSharedClearRetiresTheLeaseBeforeAnyLaterNegative",
}
CLASS = "com.bingemote.stream.StreamControlsCardTest"
TAIL_ROWS = {"main": 20000, "events": 4000}  # One aggregate 24,000-entry device tail budget.
TAGS = {"main": ("TestRunner", "OrdinaryShadeFailure", "OrdinaryShadeEligibility"), "events": ("notification_canceled",)}
ROW_LIMIT = 2048  # Aggregate parsed, tag-filtered output has its own lower limit.
BYTE_LIMIT = 768 * 1024
SECONDS = 6
HEADER = re.compile(r"--------- (?:beginning of|switch to) (main|events)")
# Android 14 threadtime renders tag padding before the colon and exactly one
# space after it. Preserve every payload byte after that one delimiter.
# The preceding epoch seconds field is exactly 19 columns (%19lld).
ROW = re.compile(r"^(?=[ 0-9]{19}\.) *([1-9][0-9]{8,11}\.[0-9]{6}) +([0-9]+) +([0-9]+) +([VDIWEF]) +(TestRunner|OrdinaryShadeFailure|OrdinaryShadeEligibility|notification_canceled) *: ([^\r\n]*)$")
# Only the checked ASCII JVM display-name shape is evidence. The pinned
# AndroidX LogRunListener's other rows are allowed only in their own shapes.
IDENT = r"[A-Za-z_][A-Za-z0-9_]*"
BINARY_CLASS = rf"(?:{IDENT}\.)+{IDENT}(?:\${IDENT})*"
DISPLAY = rf"{IDENT}\({BINARY_CLASS}\)"
BOUNDARY = re.compile(rf"(started|finished): ({IDENT})\(({BINARY_CLASS})\)")
RUN_INFO = re.compile(rf"(?:run started: [0-9]+ tests|run finished: [0-9]+ tests, [0-9]+ failed, [0-9]+ ignored|ignored: {DISPLAY})")
RUN_ERROR = re.compile(rf"(?:failed|assumption failed): {DISPLAY}")
EXCEPTION_BEGIN = "----- begin exception -----"
EXCEPTION_END = "----- end exception -----"
THROWABLE = r"(?:[A-Za-z_$][A-Za-z0-9_$]*\.)+[A-Za-z_$][A-Za-z0-9_$]*"
TRACE_HEADER = re.compile(rf"{THROWABLE}(?:: [^\r\n]*)?")
TRACE_LINE = re.compile(rf"(?:\t+at [A-Za-z0-9_$./<>-]+\([A-Za-z0-9_.$ -]+(?::[0-9]+)?\)|\t*Caused by: {THROWABLE}(?:: [^\r\n]*)?|\t+Suppressed: {THROWABLE}(?:: [^\r\n]*)?|\t+\.\.\. [0-9]+ more)")
WITNESS = re.compile(r"subject=(\w+);slot=(?:ABSENT|NON_CONTROLS|CONTROLS|AMBIGUOUS|UNKNOWN);render_token=(?:SAME_TOKEN|DIFFERENT_TOKEN|NOT_COMPARABLE);clear_ledger=(?:BELOW_SELECTED|AT_SELECTED|ABOVE_SELECTED|UNKNOWN)")
ELIGIBILITY = re.compile(r"subject=(\w+);row_clearable=(TRUE|FALSE|UNKNOWN);row_flags=(NONE|ONGOING|NO_CLEAR|ONGOING_NO_CLEAR|UNKNOWN);swipe_record=(DISPATCHED|NONE|UNKNOWN)")
UNKNOWN_ELIGIBILITY = ("UNKNOWN", "UNKNOWN", "UNKNOWN")
I32 = r"(?:0|-?[1-9][0-9]{0,9})"
CANCELED = re.compile(r"\[([^,\[\]\r\n]+)," + ",".join(f"({I32})" for _ in range(6)) + r",([^,\[\]\r\n]+)\]")
TARGET = re.compile(r"0\|com\.bingemote\|4101\|null\|(0|[1-9][0-9]{0,9})")
TARGET_PREFIX = "[0|com.bingemote|4101|null|"


class Unavailable(Exception):
    pass


def capture_channel(source, deadline, budget):
    logcat = ["logcat", "-b", source, "-v", "threadtime", "-v", "epoch", "-v", "usec",
              "-t", str(TAIL_ROWS[source]), *(f"{tag}:I" for tag in TAGS[source]), "*:S"]
    # Unlike `adb logcat`, shell -T rejects a legacy transport that would
    # merge remote stderr and hide the exit status. -n disables stdin.
    # Some ADB clients return zero at a clean socket EOF even without an
    # exit frame. Require a remote post-command receipt in addition to the
    # separately checked client status and the empty stderr pipe.
    receipt = f"OrdinaryNativeWindow remote={source}:OK"
    remote = ("export ANDROID_LOG_TAGS= ANDROID_PRINTF_LOG=threadtime; if " + shlex.join(logcat)
              + "; then printf '%s\\n' " + shlex.quote(receipt) + '; else exit "$?"; fi')
    command = ["adb", "shell", "-n", "-T", remote]
    if deadline <= time.monotonic():
        raise Unavailable
    chunks = bytearray()
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as adb:
        try:
            stdout, stderr = adb.stdout.fileno(), adb.stderr.fileno()
            watched = {stdout, stderr}
            while watched:
                left = deadline - time.monotonic()
                ready = select.select(list(watched), [], [], left)[0] if left > 0 else []
                if not ready:
                    raise Unavailable
                for fd in ready:
                    block = os.read(fd, 1 if fd == stderr else min(16384, budget[0] + 1))
                    if not block:
                        watched.remove(fd)
                        continue
                    if fd == stderr or b"\0" in block:
                        raise Unavailable
                    budget[0] -= len(block)
                    budget[1] -= block.count(b"\n")
                    if min(budget) < 0:
                        raise Unavailable
                    chunks.extend(block)
            if adb.wait(timeout=max(0, deadline - time.monotonic())) != 0:
                raise Unavailable
        finally:
            if adb.poll() is None:
                adb.kill()
    trailer = receipt.encode("ascii") + b"\n"
    if not chunks.endswith(trailer):
        raise Unavailable
    del chunks[-len(trailer):]
    if chunks and not chunks.endswith(b"\n"):
        raise Unavailable
    return chunks


def capture():
    deadline = time.monotonic() + SECONDS
    budget = [BYTE_LIMIT, ROW_LIMIT]
    streams = [(source, capture_channel(source, deadline, budget)) for source in TAGS]
    if not any(data for _, data in streams):
        raise Unavailable
    return ((source, line.decode("utf-8")) for source, data in streams for line in data.split(b"\n")[:-1])


def competing(windows, own, start, stop):
    for identity, boundary in windows.items():
        if identity == own:
            continue
        if any(t1 == t2 or k1 == k2 for (t1, k1), (t2, k2) in zip(boundary, boundary[1:])):
            return True
        if any(start <= t <= stop for t, _ in boundary):
            return True
        before = [kind for t, kind in boundary if t < start]
        after = [kind for t, kind in boundary if t > stop]
        if (before and before[-1] == "started") or (after and after[0] == "finished"):
            return True
    return False


def reduce(lines, eligibility_out=None):
    windows, marks, canceled = defaultdict(list), defaultdict(list), []
    elig = defaultdict(list)
    trace = {}
    for raw_count, (source, line) in enumerate(lines, 1):
        line = line.rstrip("\n")
        if raw_count > ROW_LIMIT or source not in TAGS or "\0" in line:
            raise Unavailable
        header = HEADER.fullmatch(line)
        if header:
            if header[1] != source:
                raise Unavailable
            continue
        row = ROW.fullmatch(line)
        if not row or row[5] not in TAGS[source]:
            raise Unavailable
        tick, pid, tid, priority, tag, text = row.groups()
        runner = (pid, tid)
        stamp = Decimal(tick)
        if tag == "TestRunner":
            if runner in trace:
                if priority != "E":
                    raise Unavailable
                if not trace[runner] and TRACE_HEADER.fullmatch(text):
                    trace[runner] = True
                elif trace[runner] and text == EXCEPTION_END:
                    del trace[runner]
                elif not trace[runner] or not TRACE_LINE.fullmatch(text):
                    raise Unavailable
                continue
            match = BOUNDARY.fullmatch(text) if priority == "I" else None
            if match:
                kind, method, cls = match.groups()
                windows[(runner, method, cls)].append((stamp, kind))
            elif priority == "E" and text == EXCEPTION_BEGIN:
                trace[runner] = False
            elif not ((priority == "I" and RUN_INFO.fullmatch(text)) or
                      (priority == "E" and RUN_ERROR.fullmatch(text))):
                raise Unavailable
        elif tag == "OrdinaryShadeFailure":
            match = WITNESS.fullmatch(text)
            if not match or match[1] not in CASES:
                raise Unavailable
            marks[match[1]].append((stamp, runner))
        elif tag == "OrdinaryShadeEligibility":
            match = ELIGIBILITY.fullmatch(text)
            if priority != "I" or not match or match[1] not in CASES:
                raise Unavailable
            elig[match[1]].append((stamp, runner, match.groups()[1:]))
        elif tag == "notification_canceled":
            match = CANCELED.fullmatch(text)
            if not match or any(not -(2**31) <= int(v) < 2**31 for v in match.groups()[1:7]):
                raise Unavailable
            exact = TARGET.fullmatch(match[1])
            if text.startswith(TARGET_PREFIX) and (not exact or int(exact[1]) >= 2**31):
                raise Unavailable
            if exact:
                canceled.append((stamp, int(match[2]), text))
    if trace:
        raise Unavailable
    for boundary in windows.values():
        boundary.sort()
    for case, method in CASES.items():
        candidates = [(identity, boundary) for identity, boundary in windows.items() if identity[1:] == (method, CLASS)]
        witnesses = marks[case]
        result = "UNKNOWN"
        fields = UNKNOWN_ELIGIBILITY
        if len(candidates) == len(witnesses) == 1:
            identity, boundary = candidates[0]
            if len(boundary) == 2 and [kind for _, kind in boundary] == ["started", "finished"]:
                start, stop = boundary[0][0], boundary[1][0]
                mark, witness_runner = witnesses[0]
                other_mark = any(start <= t <= mark for other, rows in marks.items() if other != case for t, _ in rows)
                if start < mark < stop and identity[0] == witness_runner and not other_mark and not competing(windows, identity, start, mark):
                    # Eligibility is logged after the witness. It is paired separately: exactly one same-subject row in the whole
                    # snapshot (any other same-subject row, anywhere, makes the fields UNKNOWN), same PID/TID, after the mark and before case stop.
                    own = [(t, f) for t, r, f in elig[case] if r == witness_runner and mark < t < stop]
                    if len(own) == 1 and len(elig[case]) == 1:
                        fields = own[0][1]
                    hits = [(t, reason, payload) for t, reason, payload in canceled if start < t < mark]
                    ties = any(t in (start, mark) for t, _, _ in canceled)
                    duplicate = len({t for t, _, _ in hits}) != len(hits) or len({p for _, _, p in hits}) != len(hits)
                    if not ties and not duplicate:
                        kinds = {"USER_CANCEL_RECORDED" if x == 2 else "APP_CANCEL_RECORDED" if x == 8 else "OTHER_CANCEL_RECORDED" for _, x, _ in hits}
                        result = "NO_MATCH_RECORDED" if not kinds else next(iter(kinds)) if len(kinds) == 1 else "MIXED_CANCEL_RECORDED"
        if eligibility_out is not None:
            eligibility_out.append((case, fields))
        yield case, result


if __name__ == "__main__":
    try:
        eligibility = []
        result = list(reduce(capture(), eligibility))
    except (Unavailable, OSError, ValueError, subprocess.TimeoutExpired):
        sys.exit(1)
    for subject, category in result:
        print(f"OrdinaryNativeWindow subject={subject};case_start_to_witness={category}")
    for subject, (clearable, flags, swipe) in eligibility:
        print(f"OrdinaryNativeWindow subject={subject};row_clearable={clearable};row_flags={flags};swipe_record={swipe}")
