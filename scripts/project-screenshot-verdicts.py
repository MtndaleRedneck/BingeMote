"""Classify private screenshot evidence without replaying process output or test payloads."""
from pathlib import Path
import re
import sys

raw = Path(sys.argv[1]).read_text(encoding='utf-8', errors='replace').splitlines()
script = Path(sys.argv[2]).read_text().splitlines()
rc = int(sys.argv[3]); assert 0 <= rc <= 255

# Each message is approved at this exact source scope. Source text is never printed.
checks = {
    'hold did not unlock the seek bar':'SEEK_UNLOCK',
    'drag elapsed preview stayed at seed time':'SEEK_ELAPSED_PREVIEW',
    'drag remaining preview stayed at seed time':'SEEK_REMAINING_PREVIEW',
    'post-release elapsed did not return to the seed poll':'SEEK_ELAPSED_RETURN',
    'post-release remaining did not return to the seed poll':'SEEK_REMAINING_RETURN',
    'release issued no in-range seekTo':'SEEK_COMMAND',
    'continuous hold-then-slide test failed (see seek-slide-instrument.txt)':'SEEK_INSTRUMENT',
    'post-release counters did not pixel-match the seed':'SEEK_PIXEL_RETURN',
    'missing/invalid seek-slide pixel-compare inputs':'SEEK_PIXEL_INPUT',
    'continuous release issued no in-range seekTo':'CONTINUOUS_SEEK_COMMAND',
    'cancel-circle/migration tests failed (see cancel-instrument.txt)':'CANCEL_INSTRUMENT',
    'mouse cadence test failed (see mouse-cadence-instrument.txt)':'MOUSE_INSTRUMENT',
    'could not count haptic/glyph @Test inventory':'FEEDBACK_INVENTORY',
    'automatic-only setup tests failed':'AUTOMATIC_SETUP',
}

def source_line(needle):
    hits = [i for i, line in enumerate(script, 1) if needle in line]
    return hits[0] if len(hits) == 1 else 'UNKNOWN'

checks_seen = set()
errors = set()
transport = set()
raw_assertions = set()
for line in raw:
    assertion = line.removeprefix('ASSERT FAIL: ')
    if line.startswith('ASSERT FAIL: '):
        if assertion in checks:
            checks_seen.add((checks[assertion], source_line(assertion)))
        elif re.fullmatch(r'haptic/glyph feedback tests failed or ran partially \(expected [1-9][0-9]* tests; see haptic-flip-instrument[.]txt\)', assertion):
            checks_seen.add(('FEEDBACK_INSTRUMENT', source_line('haptic/glyph feedback tests failed or ran partially')))
        elif re.fullmatch(r'counters did not pixel-match the seed \((?:ring|fills|interrupted)\)', assertion):
            checks_seen.add(('COUNTER_PIXELS', source_line('counters did not pixel-match the seed ($tag)')))
    err = re.fullmatch(r'SCREENSHOT_ERR_OBSERVED ([1-9][0-9]{0,3}) ([1-9][0-9]{0,2})', line)
    if err and int(err[1]) <= len(script) and int(err[2]) <= 255:
        stmt = script[int(err[1])-1].lstrip()
        category = 'ADB_COMMAND' if stmt.startswith('adb ') else 'PIXEL_TOOL' if stmt.startswith('python3 scripts/pixel_region_compare.py') else 'SHELL_COMMAND'
        errors.add((category,int(err[1]),int(err[2])))
    for pattern, tag in (
        (r'(?:adb: )?(?:error: )?(?:failed to read command: )?device offline', 'ADB_DEVICE_OFFLINE'),
        (r'(?:adb: )?(?:error: )?no devices/emulators found', 'ADB_NO_DEVICE'),
        (r'(?:adb: )?error: (?:closed|protocol fault.*)', 'ADB_TRANSPORT'),
        (r'INSTRUMENTATION_(?:FAILED|ABORTED)(?::.*)?', 'INSTRUMENTATION_ABORTED'),
        (r'INSTRUMENTATION_RESULT: shortMsg=.*', 'INSTRUMENTATION_SHORT_MESSAGE'),
        (r'Process crashed[.]?', 'INSTRUMENTATION_CRASH'),
    ):
        if re.fullmatch(pattern, line): transport.add(tag)

# Test names are constrained to the exact source inventory, not accepted from raw logs.
inputs = {
 'seek-slide-instrument.txt': ('SeekGestureTest',),
 'cancel-instrument.txt': ('CancelGestureTest','StoreMigrationTest'),
 'mouse-cadence-instrument.txt': ('MouseCadenceTest',),
 'haptic-flip-instrument.txt': ('HapticTickTest','ImmediateFlipTest'),
 'automatic-setup-instrument.txt': ('AutomaticOnlySetupTest','AutoSetupCheckTest','HelperMoveFixtureTest'),
 'automatic-setup-flake-retry.txt': ('AutomaticOnlySetupTest','AutoSetupCheckTest','HelperMoveFixtureTest'),
}
known = set(sum(inputs.values(), ()))
inventory = {}
for f in Path('app/src/androidTest').rglob('*.kt'):
    txt = f.read_text(); pkg = re.search(r'^package com[.]bingemote\s*$', txt, re.M)
    if not pkg: continue
    cls = list(re.finditer(r'^class (\w+)\b', txt, re.M))
    for i,m in enumerate(cls):
        if m[1] not in known: continue
        last = cls[i+1].start() if i+1 < len(cls) else len(txt)
        methods = set(re.findall(r'@(?:org[.]junit[.])?Test\s+fun (\w+)\(',txt[m.end():last]))
        if methods: inventory[m[1]] = (methods,f.name,len(txt.splitlines()))

# The named setup test includes multiline viewport/gesture trace text in some
# assertion messages. Wait for an actual top-level JUnit assert frame rather
# than abandoning the record at the first continuation line of its message.
# Bound everything to this one failure entry and this exact authored method.
setup_class = 'AutomaticOnlySetupTest'
setup_method = 'pairEntryNeedsSelectedPcOrConfirmedAddress'
entry_end = re.compile(r'\s*(?:[1-9][0-9]*\) |FAILURES!!!|Tests run:|INSTRUMENTATION_(?:CODE|RESULT|STATUS))')
assert_frame = re.compile(r'\s*at (?:org[.]junit|junit[.]framework)[.]Assert[.][A-Za-z0-9_$]+\([^()]+\)\s*')
java_frame = re.compile(r'\s*at [A-Za-z0-9_.$<>]+\([^()]+\)\s*')
setup_frame = re.compile(r'\s*at com[.]bingemote[.]AutomaticOnlySetupTest(?:[.]' + setup_method + r'(?:\$[A-Za-z0-9_$]+)?|\$'
    + setup_method + r'\$[A-Za-z0-9_$]+[.]invoke(?:Suspend)?)\(AutomaticOnlySetupTest[.]kt:([1-9][0-9]{0,3})\)\s*')
setup_checks = (
    (144, 175, 'DEMO_SELECTION_REVEAL'), (176, 242, 'EDITOR_REVEAL'),
    (243, 365, 'PRE_TYPE_VIEWPORT'), (366, 490, 'ADDRESS_EDIT'),
    (491, 578, 'IME_OR_ADDRESS_READBACK'), (579, 629, 'SELECTION_CLEAR_OR_VISIBILITY'),
    (630, 737, 'APP_WINDOW_INPUT_OR_REVEAL'), (738, 760, 'ADDRESS_CONFIRMATION'),
    (761, 789, 'CONFIRMED_PAIR_REVEAL'), (790, 807, 'CONFIRMED_POSITIVE_CONTROL'),
)


def setup_site(block, nlines):
    in_trace = False
    for candidate in block:
        if entry_end.match(candidate) or candidate.lstrip().startswith(('Caused by:', 'Suppressed:')):
            break
        if not in_trace:
            in_trace = bool(assert_frame.fullmatch(candidate))
            continue
        if not java_frame.fullmatch(candidate):
            break
        m = setup_frame.fullmatch(candidate)
        if m and int(m[1]) <= nlines:
            return next(((m[1], label) for lo, hi, label in setup_checks if lo <= int(m[1]) <= hi), ('UNKNOWN', 'UNKNOWN'))
    return 'UNKNOWN', 'UNKNOWN'


setup_receipts = set()
for filename, classes in inputs.items():
    path = Path('screenshots') / filename
    if not path.is_file(): continue
    rec = path.read_text(encoding='utf-8', errors='replace').splitlines()
    for i, line in enumerate(rec[:-1]):
        m = re.fullmatch(r'[1-9][0-9]*\) (\w+)\(com[.]bingemote[.](\w+)\)', line)
        if not m or m[2] not in classes or m[2] not in inventory: continue
        names, basename, nlines = inventory[m[2]]
        if m[1] not in names: continue
        kind = 'ASSERTION' if re.match(r'^(?:java[.]lang[.]AssertionError|junit[.]framework[.]AssertionFailedError|(?:org[.]junit|junit[.]framework)[.]ComparisonFailure)(?::|$)', rec[i+1]) else 'OTHER_TEST_FAILURE'
        source = 'UNKNOWN'
        frame = re.compile(r'\s*at com[.]bingemote[.]'+re.escape(m[2])+r'[.][\w$]+\('+re.escape(basename)+r':([1-9][0-9]{0,3})\)\s*')
        for candidate in rec[i+2:i+22]:
            if not candidate.startswith(('\t',' ')) or candidate.lstrip().startswith(('Caused by:', 'Suppressed:')): break
            match = frame.fullmatch(candidate)
            if match and int(match[1]) <= nlines:
                source = int(match[1]); break
        attempt = 'RETRY' if filename == 'automatic-setup-flake-retry.txt' else 'INITIAL'
        if m[2] == setup_class and m[1] == setup_method and kind == 'ASSERTION':
            source, checkpoint = setup_site(rec[i+2:i+130], nlines)
            setup_receipts.add((attempt, source, checkpoint))
        raw_assertions.add((m[2],m[1],kind,basename,source,attempt))

runtime = Path('screenshots/runtime-errors.txt')
if runtime.is_file() and 'FATAL EXCEPTION' in runtime.read_text(encoding='utf-8', errors='replace'):
    checks_seen.add(('APP_FATAL_SCAN',source_line("if grep -q 'FATAL EXCEPTION'")))
for category, line in sorted(checks_seen): print(f'Screenshot check category={category} script_line={line}')
for category, line, status in sorted(errors): print(f'Screenshot runner category={category} script_line={line} exit={status}')
for category in sorted(transport): print(f'Screenshot transport observed={category}')
for cls, method, kind, basename, line, attempt in sorted(raw_assertions, key=lambda row:tuple(map(str,row))):
    print(f'Screenshot test class={cls} method={method} category={kind} source={basename} line={line} attempt={attempt}')
for attempt, line, checkpoint in sorted(setup_receipts):
    print(f'Screenshot setup checkpoint={checkpoint} line={line} attempt={attempt}')
print('Screenshot evidence result=' + ('PASS' if rc == 0 else 'CLASSIFIED_FAILURE' if checks_seen or errors or raw_assertions else 'UNCLASSIFIED_FAILURE'))
