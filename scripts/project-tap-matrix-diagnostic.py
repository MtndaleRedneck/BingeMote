"""Project only exact test identity, fixed outcome, and bounded source line number."""
from pathlib import Path
import re
import subprocess
import sys

klass = 'com.bingemote.NotificationTapMatrixTest'
fixture = Path('app/src/androidTest/java/com/bingemote/NotificationTapMatrixTest.kt')
source = fixture.read_text().splitlines()
methods = set(re.findall(r'@Test fun (\w+)\(', '\n'.join(source)))
assert len(methods) == 23
report = Path(sys.argv[1])
assert report.name == klass + '.txt'
lines = report.read_text(encoding='utf-8', errors='replace').splitlines()
records = {}
pairs = {}
blocks = {}
trace_name = None
seen_result = False
frame = re.compile(r'\s*at '+re.escape(klass)+r'\.[A-Za-z0-9_$<>]+\('+re.escape(fixture.name)+r':([1-9][0-9]{0,3})\)\s*')
exc = re.compile(r'(?:java\.lang\.AssertionError|junit\.framework\.AssertionFailedError|(?:org\.junit|junit\.framework)\.ComparisonFailure)(?::.*)?')
header = re.compile(r'[1-9][0-9]*\) ([A-Za-z0-9_]+)\('+re.escape(klass)+r'\)')
for line in lines:
    if line.startswith('INSTRUMENTATION_STATUS: class='):
        pairs.setdefault('class', []).append(line.split('=', 1)[1])
    elif line.startswith('INSTRUMENTATION_STATUS: test='):
        pairs.setdefault('test', []).append(line.split('=', 1)[1])
    elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
        names = pairs.get('test', [])
        if pairs.get('class') == [klass] and len(names) == 1 and names[0] in methods:
            code = line.split(': ', 1)[1]
            records.setdefault(names[0], []).append(code if code in ('1', '0', '-2') else 'other')
        pairs.clear()
    elif line.startswith('INSTRUMENTATION_RESULT: stream='):
        seen_result = True
    elif seen_result:
        m = header.fullmatch(line)
        if m and m[1] in methods:
            trace_name = m[1]
            blocks.setdefault(trace_name, []).append([])
        elif line in ('FAILURES!!!',) or line.startswith('INSTRUMENTATION_CODE:'):
            trace_name = None
        elif trace_name is not None and line.strip():
            blocks[trace_name][-1].append(line)

# Only this exact method and its authored waits are in scope for device evidence.
startup = 'startupAndStoppedPollDoNotPostUntilPlaybackIsVerified'
await_names = {
    'no playback notification': 'PREVIOUS_CARD_ABSENT',
    'service ready startup': 'SERVICE_OBSERVER_READY',
    'rendered controls card posted': 'FIRST_PAUSED_CARD_VISIBLE',
}


def project_startup_wait(attempt, site):
    expect = 'java.lang.AssertionError: Timed out: '
    assertion = attempt[0]
    condition = assertion[len(expect):] if assertion.startswith(expect) else ''
    label = await_names.get(condition)
    if site == 'UNKNOWN' or 'fail("Timed out: $what")' != source[int(site) - 1].strip() or label is None:
        print('Tap startup wait=UNKNOWN evidence=UNKNOWN')
        return
    # A fresh emulator ran this class. Only the exact named failure may own this
    # file: multiple Tap failures could overwrite the same precondition capture.
    evidence = 'RESULT_ONLY'
    if sys.argv[2:] == ['--check-startup-capture'] and sum('-2' in codes for codes in records.values()) == 1:
        try:
            # Best-effort, read the first line only, after the original suite exit
            # was saved. Never print the line, process error, or any device data.
            got = subprocess.run(['adb', 'exec-out', 'head', '-n', '1',
                '/sdcard/Android/data/com.bingemote/files/bm-precond-tapmatrix-await.txt'],
                capture_output=True, timeout=5, check=False)
            if got.returncode == 0 and got.stdout.rstrip(b'\r\n') == ('precondition timeout: ' + condition).encode('ascii'):
                evidence = 'CAPTURE_AND_RESULT'
        except (OSError, subprocess.SubprocessError):
            pass
    print(f'Tap startup wait={label} evidence={evidence}')


valid = True
for name in sorted(methods):
    record = records.get(name, [])
    state = {('1', '0'): 'PASS', ('1', '-2'): 'FAIL', ('1',): 'START_ONLY', (): 'MISSING'}.get(tuple(record), 'INCONSISTENT')
    site = 'UNKNOWN'
    kind = 'UNKNOWN'
    attempts = blocks.get(name, [])
    if state == 'FAIL' and len(attempts) == 1 and attempts[0]:
        if exc.fullmatch(attempts[0][0]):
            kind = 'ASSERTION'
        for candidate in attempts[0][1:]:
            if candidate.startswith(('Caused by:', 'Suppressed:')):
                break
            m = frame.fullmatch(candidate)
            if m and int(m[1]) <= len(source):
                site = m[1]
                break
    print(f'Tap method={name} result={state} kind={kind} source_line={site}')
    if name == startup and state == 'FAIL':
        if kind == 'ASSERTION' and len(attempts) == 1 and attempts[0]:
            project_startup_wait(attempts[0], site)
        else:
            print('Tap startup wait=UNKNOWN evidence=UNKNOWN')
    valid &= state in ('PASS', 'FAIL')
sys.exit(0 if valid else 1)
