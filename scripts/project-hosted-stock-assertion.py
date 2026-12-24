"""Project only a fixed hosted proof checkpoint and authored source line."""
from pathlib import Path
import re
import sys

klass = 'com.bingemote.stream.HostedShadeWriterLifecycleTest'
method = 'oneKeySurvivesRecentsAndPausingThenRestoresFreshPlayingWithoutCommand'
basename = 'HostedShadeWriterLifecycleTest.kt'
source = Path('app/src/androidTest/java/com/bingemote/stream', basename).read_text().splitlines()
raw = Path(sys.argv[1]).read_text(encoding='utf-8', errors='replace').splitlines()
header = f'1) {method}({klass})'
assertion = re.compile(r'(?:java[.]lang[.]AssertionError|junit[.]framework[.]AssertionFailedError|(?:org[.]junit|junit[.]framework)[.]ComparisonFailure)(?::\s*(.*))?')
assert_frame = re.compile(r'\s*at (?:org[.]junit|junit[.]framework)[.]Assert[.][A-Za-z0-9_$]+\([^()]+\)\s*')
java_frame = re.compile(r'\s*at [A-Za-z0-9_.$<>]+\([^()]+\)\s*')
hosted_frame = re.compile(r'\s*at '+re.escape(klass)+r'(?:\$[A-Za-z0-9_$]+)?[.][A-Za-z0-9_$<>]+\('+re.escape(basename)+r':([1-9][0-9]{0,3})\)\s*')
# Each wait label is authored in this exact test or its fixture; never emit it raw.
waits = {
    'active Wi-Fi IPv4 required for a real BingeMote stream server': 'FIXTURE_WIFI_IPV4',
    'solo has one actual unified controls key': 'SOLO_CONTROLS_VISIBLE',
    'ordinary acknowledgement and cached redraw stay Serving': 'INITIAL_SERVING_RETAINED',
    'an independently issued hosted frame takes over the original unified key': 'HOSTED_WARM_HANDOFF',
    'stale solo delete is rejected after the warm transfer': 'STALE_SOLO_DELETE_REJECTED',
    'prototype instances fully torn down before resetting test configuration': 'FIXTURE_TEARDOWN',
    'task removal retains real playing controls and the serving generation': 'RECENTS_PLAYING_RETAINED',
    'hosted fresh Paused': 'FRESH_PAUSED_VISIBLE',
    'accepted serial turns the same key into truthful Serving': 'SERVING_AFTER_DISMISSAL',
    "a further Paused status poll can't displace Serving": 'PAUSED_POLL_PRESERVES_SERVING',
    'fresh passive PC Playing restores exactly one controls card': 'FRESH_PLAYING_RESTORES_CARD',
}
# Separate direct JUnit assertions, each pinned to its existing source text.
assertions = {
    'assertEquals("a verified phase change does not retire the same live hosted row",': 'PAUSE_PRESERVES_LEASE',
    'leaseEndsBeforePause, StreamService.testEvents.count { it == "controls-lease-ended" })': 'PAUSE_PRESERVES_LEASE',
    'assertEquals("phase replacement keeps one notification", 1, nm.activeNotifications.size)': 'PAUSE_KEEPS_ONE_ROW',
    'assertTrue("production hosted proof requires stock SystemUI dismissal", stockQualification)': 'STOCK_DISMISSAL_REQUIRED',
    'assertTrue("the production hosted build flag must be on", com.bingemote.BuildConfig.HOSTED_SHADE_PRODUCTION)': 'PRODUCTION_FLAG_REQUIRED',
    'assertTrue("production hosted writer code is enabled in this Android fixture", StreamService.hostedPrototypeEnabled())': 'HOSTED_WRITER_ENABLED',
    'assertTrue("open the actual notification shade", shadeDevice.openNotification())': 'OPEN_SHADE',
    'assertTrue("exact issued Paused render", serial > 0L)': 'EXACT_PAUSED_SERIAL',
    'assertTrue("the hosted Paused render has not already been credited", beforeCredit < serial)': 'NO_PRIOR_DISMISSAL_CREDIT',
    'assertTrue("the exact old Paused controls disappear from the actual shade", shadeDevice.wait(': 'PAUSED_ROW_DISAPPEARS',
    'assertEquals("the exact hosted Paused lease reached the receiver naturally",': 'NATIVE_DELETE_RECEIPT',
    'assertTrue("Android logged the exact hosted user removal",': 'EXACT_ANDROID_USER_REMOVAL',
    'Until.gone(ShadeFixture.rowSelector("Play", ctx.packageName)), 5000))': 'PAUSED_ROW_DISAPPEARS',
    'serial to generation, accepted.poll(3, java.util.concurrent.TimeUnit.SECONDS))': 'NATIVE_DELETE_RECEIPT',
    'StockShadeUserDismissal.sawExactUserRemoval(shadeDevice, selected.key, requestedAt, observedBy))': 'EXACT_ANDROID_USER_REMOVAL',
    'assertTrue("no second accepted hosted removal", accepted.isEmpty())': 'NO_DUPLICATE_DISMISSAL',
    'assertTrue(checkNotNull(controls(true)).extras.getLong(renderSerial) > serial)': 'RESTORE_NEWER_SERIAL',
    'assertEquals(generation, StreamService.currentNotificationGeneration())': 'RESTORE_SAME_GENERATION',
    'assertEquals("no launch or transport replay from notification recovery", beforeCommands, stub.commands.toList())': 'NO_REPLAYED_COMMAND',
}


def inspect():
    heads = [i for i, text in enumerate(raw) if text == header]
    if len(heads) != 1 or heads[0]+1 >= len(raw):
        return 'UNKNOWN', 'UNKNOWN'
    i = heads[0]
    failure = assertion.fullmatch(raw[i+1])
    if not failure:
        return 'UNKNOWN', 'UNKNOWN'
    in_trace = False
    for candidate in raw[i+2:i+130]:
        if re.match(r'\s*(?:[1-9][0-9]*\) |Caused by:|Suppressed:|FAILURES!!!|Tests run:|INSTRUMENTATION_)', candidate):
            break
        if not in_trace:
            in_trace = bool(assert_frame.fullmatch(candidate))
            continue
        if not java_frame.fullmatch(candidate):
            break
        frame = hosted_frame.fullmatch(candidate)
        if frame and int(frame[1]) <= len(source):
            stmt = source[int(frame[1])-1].strip()
            if stmt == 'assertTrue(label, match())':
                return waits.get(failure[1], 'UNMAPPED_ASSERTION'), frame[1]
            return assertions.get(stmt, 'UNMAPPED_ASSERTION'), frame[1]
    return 'UNKNOWN', 'UNKNOWN'


category, line = inspect()
print(f'Hosted stock assertion method={method} category={category} source={basename} line={line}')
