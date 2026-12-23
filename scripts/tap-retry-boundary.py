"""Five fixed observations; no raw adb payload, account, text, ID or process number."""
import re
import subprocess
import sys

edge = sys.argv[1]
assert edge in ('BEFORE_RETRY', 'AFTER_RETRY', 'BEFORE_TAP')

def read(*args):
    try:
        p = subprocess.run(['adb', 'shell', *args], capture_output=True, text=True, timeout=4)
        return p.stdout if p.returncode == 0 else None
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return None

def bit(value):
    return '?' if value is None else '1' if value else '0'

# Use positive syntax/schema before reporting absence. These are transient snapshots;
# a missing system surface is unknown and the extra reads do affect timing.
a = read('dumpsys', 'activity', 'activities')
focus = None if a is None else re.search(r'(?:topResumedActivity|mResumedActivity)[:=]\s*(ActivityRecord\{[^\r\n]*\}|null)', a)
app_active = None if not focus else bool(re.search(r'\bcom\.bingemote/(?:\.|com\.)', focus[1]))
s = read('dumpsys', 'activity', 'services', 'com.bingemote')
service_rows_known = s is not None and ('ACTIVITY MANAGER SERVICES' in s or '(nothing)' in s)
controller = None if not service_rows_known else bool(re.search(r'ServiceRecord\{[^\r\n]*\bcom\.bingemote/[^\r\n]*MediaControlsService\b', s))
n = read('cmd', 'notification', 'list')
keys = None if n is None or (n.strip() and not all(re.fullmatch(r'\d+\|[^|\r\n]+\|-?\d+\|[^|\r\n]*\|\d+(?:\|.*)?', k) for k in n.splitlines() if k.strip())) else n.splitlines()
row = lambda ident: None if keys is None else any(re.match(r'\d+\|com\.bingemote\|'+str(ident)+r'\|', key) for key in keys)
i = read('dumpsys', 'input_method')
ime = None if i is None else re.search(r'\bmInputShown=(true|false)\b', i)
vals = (app_active, controller, row(101), row(4101), None if not ime else ime[1] == 'true')
print(f'Tap retry boundary {edge} state=' + ''.join(map(bit, vals)))
