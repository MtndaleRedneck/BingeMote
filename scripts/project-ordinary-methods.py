"""Read the exact release inventory; emit only fixed method names and states."""
from pathlib import Path
import re
import sys

root = Path(sys.argv[1]); search = Path('app/src/androidTest')
aggregate = dict(AutomaticOnlySetupTest=5, AutoSetupCheckTest=19, HelperMoveFixtureTest=1, ImmediateFlipTest=14,
    DisconnectedPlaybackTest=3, HapticTickTest=4, DisconnectedHomeUiTest=3, SettingsScrollNavTest=1, HeaderGeometryTest=4)
late = dict(NotificationTapMatrixTest=23, OwnershipNotificationTest=2, StreamControlsCardTest=15,
    StreamServiceLifecycleTest=1, HostedShadeWriterLifecycleTest=14)
fq = {}
for f in search.rglob('*.kt'):
    src = f.read_text()
    pkg = re.search(r'^package (\S+)',src,re.M)
    if not pkg: continue
    chunks = list(re.finditer(r'^(?:(?:open|abstract|internal|private) )*class (\w+)\b',src,re.M))
    for i, match in enumerate(chunks):
        name = match[1]
        if name not in aggregate and name not in late: continue
        package = 'com.bingemote.stream' if name in ('StreamControlsCardTest','StreamServiceLifecycleTest','HostedShadeWriterLifecycleTest') else 'com.bingemote'
        if pkg[1] != package: continue
        defined = re.findall(r'@(?:org\.junit\.)?Test(?:\([^)]*\))?\s+(?:public\s+)?fun\s+(\w+)\(',src[match.end():chunks[i+1].start() if i+1<len(chunks) else len(src)])
        assert len(set(defined)) == (aggregate|late)[name] and name not in fq
        fq[name] = (package + '.' + name, sorted(defined))
assert set(fq) == set(aggregate)|set(late) and sum(len(x[1]) for x in fq.values()) == 109

def parse(path, scopes):
    states = {}
    if not path.is_file(): return states
    bundle = {}
    for line in path.read_text(encoding='utf-8',errors='replace').splitlines():
        for k in ('class','test'):
            if line.startswith(f'INSTRUMENTATION_STATUS: {k}='):
                bundle.setdefault(k,[]).append(line.split('=',1)[1])
        if not line.startswith('INSTRUMENTATION_STATUS_CODE: '): continue
        cs, ms = bundle.get('class',[]),bundle.get('test',[])
        if len(cs)==len(ms)==1 and cs[0] in scopes and ms[0] in scopes[cs[0]]:
            code=line.split(': ',1)[1]
            states.setdefault((cs[0],ms[0]),[]).append(code if code in ('1','0','-2') else 'other')
        bundle.clear()
    return states

aggregate_scopes={fq[k][0]:fq[k][1] for k in aggregate}
states=parse(root/'tests.txt',aggregate_scopes)
retry=parse(root/'flake-retry.txt',aggregate_scopes)
for k in late:
    klass, methods=fq[k]
    states.update(parse(root/(klass+'.txt'),{klass:methods}))
for k in (*aggregate,*late):
    klass, methods=fq[k]
    for method in methods:
        key=klass,method
        verdict={('1','0'):'PASS',('1','-2'):'FAIL',('1',):'START_ONLY',():'NOT_OBSERVED'}.get(tuple(states.get(key,[])),'INCONSISTENT')
        again={('1','0'):'PASS',('1','-2'):'FAIL',('1',):'START_ONLY',():'NOT_RUN'}.get(tuple(retry.get(key,[])),'INCONSISTENT')
        print(f'Ordinary method={klass}#{method} initial={verdict} retry={again}')
