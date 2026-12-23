"""Emit fixed enum diagnostics, never runner text or unlisted identities."""
import sys
from pathlib import Path

legacy = 'com.bingemote.stream.StreamControlsCardTest'
hosted = 'com.bingemote.stream.HostedShadeWriterLifecycleTest'
phases = {
    'fixture': {'started', 'ready'},
    'focused54': {'started', 'pass', 'assertion-red', 'incomplete', 'transport-error'},
    'post54-capture': {'started', 'ready'},
    'known-flake-retry': {'started', 'pass', 'assertion-red', 'incomplete'},
}
for cls in (
    'com.bingemote.NotificationTapMatrixTest', 'com.bingemote.OwnershipNotificationTest',
    legacy, 'com.bingemote.stream.StreamServiceLifecycleTest', hosted,
):
    phases[cls] = phases['focused54']
aggregate_classes = {
    'com.bingemote.AutomaticOnlySetupTest': 5, 'com.bingemote.AutoSetupCheckTest': 19,
    'com.bingemote.HelperMoveFixtureTest': 1, 'com.bingemote.ImmediateFlipTest': 14,
    'com.bingemote.DisconnectedPlaybackTest': 3, 'com.bingemote.HapticTickTest': 4,
    'com.bingemote.DisconnectedHomeUiTest': 3, 'com.bingemote.SettingsScrollNavTest': 1,
    'com.bingemote.HeaderGeometryTest': 4,
}
methods = (
    ('com.bingemote.DisconnectedHomeUiTest', 'connectedThenDropReadsZeroThenReconnects'),
    (legacy, 'delayedClearOfOldPausedCardRestoresOnlyTheStreamStop'),
    (legacy, 'unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls'),
    (legacy, 'stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative'),
    (hosted, 'oneKeySurvivesRecentsAndPausingThenRestoresFreshPlayingWithoutCommand'),
)
limits = {'1': 'started', '0': 'pass-record', '-2': 'failure-record'}
summary = {key: 'not-reached' for key in phases}
with open(sys.argv[1], encoding='utf-8', errors='replace') as src:
    for line in src:
        key, _, value = line.strip().partition(' ')
        if key in phases and value in phases[key]:
            if value == 'started' and summary[key] == 'not-reached':
                summary[key] = 'started'
            elif value != 'started' and summary[key] == 'started':
                summary[key] = value
            else:
                summary[key] = 'incomplete'
root = Path(sys.argv[2])
seen = {pair: [] for pair in methods}
aggregate = {key: {} for key in aggregate_classes}
inputs = (
    ('focused54', 'tests.txt', set(aggregate_classes)),
    (legacy, 'StreamControlsCardTest.txt', {legacy}),
    (hosted, 'HostedShadeWriterLifecycleTest.txt', {hosted}),
)
for section, filename, classes in inputs:
    dotted = root / (section + '.txt')
    path = dotted if len(classes) == 1 and dotted.is_file() else root / filename
    if summary[section] == 'not-reached' or not path.is_file():
        continue
    klass, method = [], []
    with path.open(encoding='utf-8', errors='replace') as src:
        for line in src:
            if line.startswith('INSTRUMENTATION_STATUS: class='):
                klass.append(line.strip().split('=', 1)[1])
            elif line.startswith('INSTRUMENTATION_STATUS: test='):
                method.append(line.strip().split('=', 1)[1])
            elif line.startswith('INSTRUMENTATION_STATUS_CODE:'):
                if len(klass) == len(method) == 1 and klass[0] in classes:
                    record = limits.get(line.rstrip().split(':', 1)[1].strip(), 'other')
                    pair = (klass[0], method[0])
                    if pair in seen:
                        seen[pair].append(record)
                    if section == 'focused54':
                        aggregate[klass[0]].setdefault(method[0], []).append(record)
                klass, method = [], []
for phase in phases:
    print('Focused phase', phase, summary[phase])
for klass, expected in aggregate_classes.items():
    records = [tuple(test) for test in aggregate[klass].values()]
    if any(test == ('started', 'failure-record') for test in records):
        verdict = 'failure-record-present'
    elif len(records) == expected and all(test == ('started', 'pass-record') for test in records):
        verdict = 'all-pass-records'
    elif not records:
        verdict = 'not-observed'
    else:
        verdict = 'incomplete-records'
    print('Focused class records', klass, verdict)
for klass, method in methods:
    records = seen[klass, method]
    outcome = {
        (): 'not-observed',
        ('started',): 'no-terminal-record',
        ('started', 'pass-record'): 'pass-record',
        ('started', 'failure-record'): 'failure-record',
    }.get(tuple(records), 'inconsistent-records')
    print('Focused test record', klass + '#' + method, outcome)
