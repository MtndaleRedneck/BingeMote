"""Project only exact test identity, fixed outcome, and bounded source line number."""
from pathlib import Path
import re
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
    valid &= state in ('PASS', 'FAIL')
sys.exit(0 if valid else 1)
