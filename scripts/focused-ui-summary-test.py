"""Device-free integration fixtures for the six actual focused runner arms."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os

SCRIPTS = Path(__file__).resolve().parent
SUITES = ["Focused", "NotificationTapMatrixTest", "OwnershipNotificationTest",
          "StreamControlsCardTest", "StreamServiceLifecycleTest", "HostedShadeWriterLifecycleTest"]
D = "com.bingemote.DisconnectedHomeUiTest#connectedThenDropReadsZeroThenReconnects"
A = "com.bingemote.AutomaticOnlySetupTest#pairEntryNeedsSelectedPcOrConfirmedAddress"
D_RETRY = "Retry:" + D
A_RETRY = "Retry:" + A
ADB = r'''#!/usr/bin/env python3
import os,sys
args=sys.argv[1:]
if args[:3] != ['shell','am','instrument']: raise SystemExit(0)
cl=args[args.index('class')+1]
focused=',' in cl
focused_classes=[('AutomaticOnlySetupTest',5),('AutoSetupCheckTest',19),('HelperMoveFixtureTest',1),
                 ('ImmediateFlipTest',14),('DisconnectedPlaybackTest',3),('HapticTickTest',4),
                 ('DisconnectedHomeUiTest',3),('SettingsScrollNavTest',1),('HeaderGeometryTest',4)]
focused_expected=['com.bingemote.'+name for name,_ in focused_classes]
if focused and cl.split(',')!=focused_expected: raise SystemExit(19)
retry='#' in cl
key='Focused' if focused else 'Retry:'+cl if retry else cl.split('.')[-1]
with open(os.environ['TRACE'],'a') as f: f.write(key+'\n')
s=os.environ['SCENARIO']
count=1 if retry else {'Focused':54,'NotificationTapMatrixTest':23,'OwnershipNotificationTest':2,'StreamControlsCardTest':15,'StreamServiceLifecycleTest':1,'HostedShadeWriterLifecycleTest':14}[key]
D='com.bingemote.DisconnectedHomeUiTest#connectedThenDropReadsZeroThenReconnects'
A='com.bingemote.AutomaticOnlySetupTest#pairEntryNeedsSelectedPcOrConfirmedAddress'
other='com.bingemote.SettingsScrollNavTest#fixtureNonFlake'
problem={
 'focused-transport':'transport','focused-crash':'crash','focused-no-terminal':'no-terminal',
 'focused-terminal-before-summary':'order','focused-duplicate-terminal':'duplicate',
 'focused-short-count':'short-count','focused-numtests-mismatch':'wrong-count',
 'focused-no-numtests':'no-count','focused-empty':'empty','focused-bad-count':'bad-count',
 'focused-wrong-class':'wrong-class','focused-count-swap':'count-swap',
 'focused-dangling-before':'dangling-before','focused-dangling-after':'dangling-after',
 'focused-fail-dangling-before':'dangling-before','focused-fail-dangling-after':'dangling-after',
 'focused-fail-plus-ok':'mixed','focused-failure-no-summary':'no-summary',
 'focused-fail-short-summary':'bad-count','focused-duplicate-summary':'duplicate-summary',
 'focused-duplicate-method':'duplicate-entry','focused-unparseable-method':'bad-entry',
 'focused-missing-entry':'missing-entry','focused-wrong-raw-failures':'wrong-failures',
 'focused-error':'error','focused-crash-plus-ok':'crash-ok','focused-failed-marker-plus-ok':'failed-marker',
}.get(s,'') if focused else ''
if key=='NotificationTapMatrixTest' and s.startswith('named-'): problem=s[6:]
if retry and s.startswith('retry-'): problem=s[6:]
errors=[]
if focused:
    if s in {'focused-red','named-both-red','focused-error'}: errors=[other]
    elif s=='focused-two-flakes': errors=[D,A]
    elif s=='focused-real-and-flake': errors=[D,other]
    elif s=='focused-duplicate-method': errors=[D,D]
    elif s.startswith('retry-') or s.startswith('focused-fail') or s in {'focused-duplicate-summary','focused-unparseable-method','focused-missing-entry','focused-wrong-raw-failures'}: errors=[A if s=='retry-green-A' else D]
if retry and problem in {'red','mixed','error'}: errors=[cl]
if key=='NotificationTapMatrixTest' and problem in {'red','both-red','error','short-red'}: errors=[cl+'#fixtureAssertion']
if problem=='transport': raise SystemExit(7)
if problem=='empty': raise SystemExit(0)
raw='-r' in args
focus_remaining=[*errors]
if focused:
    for cname, n in focused_classes:
        klass='com.bingemote.'+cname
        if problem=='count-swap' and cname=='AutomaticOnlySetupTest': n += 1
        if problem=='count-swap' and cname=='AutoSetupCheckTest': n -= 1
        n -= sum(x.startswith(klass+'#') for x in errors)
        focus_remaining += [klass+f'#test{i}' for i in range(n)]
if raw:
    for i in range(count-(1 if problem=='short-count' else 0)):
        name=focus_remaining[i] if focused else errors[i] if i<len(errors) else cl if retry else cl+f'#test{i}'
        klass,method=name.split('#')
        if retry and problem=='wrong-method': method='wrongMethod'
        if problem=='wrong-class' and i==0: klass='com.bingemote.OtherTest'
        for code in [1,-2 if (i<len(errors) or (problem=='wrong-failures' and i==1) or problem=='status2') else 0]:
            print(f'INSTRUMENTATION_STATUS: class={klass}')
            print(f'INSTRUMENTATION_STATUS: current={i+1}')
            if problem!='no-count': print(f'INSTRUMENTATION_STATUS: numtests={count-(1 if problem=="wrong-count" and i==0 else 0)}')
            print(f'INSTRUMENTATION_STATUS: test={method}')
            print(f'INSTRUMENTATION_STATUS_CODE: {code}')
    if problem in {'crash','crash-ok'}: print('INSTRUMENTATION_RESULT: shortMsg=Process crashed.')
    if problem=='crash': raise SystemExit(0)
    if problem=='failed-marker': print('INSTRUMENTATION_FAILED: fixture')
    if problem=='dangling-before': print('INSTRUMENTATION_STATUS: arbitrary=value')
    print('INSTRUMENTATION_RESULT: stream=')
    if problem=='dangling-after': print('INSTRUMENTATION_STATUS: arbitrary=value')
    if problem=='order': print('INSTRUMENTATION_CODE: -1')
print('')
print('Time: 1.234')
if errors:
    print(f'There was {len(errors)} failure:')
    for i,name in enumerate(errors,1):
        if problem=='missing-entry': break
        klass,method=name.split('#')
        print(f'{i}) {method if problem!="bad-entry" else "unrecognized[1]"}({klass})')
        print('java.lang.NullPointerException' if problem=='error' else 'java.lang.AssertionError: fixture')
        print('    at org.junit.Assert.fail(Assert.java:87)')
    print('FAILURES!!!')
    if problem!='no-summary': print(f'Tests run: {count-(1 if problem in {"short-red","bad-count"} else 0)},  Failures: {len(errors)}')
    if problem=='duplicate-summary': print(f'Tests run: {count},  Failures: {len(errors)}')
if not errors or problem=='mixed': print('OK ('+str(count-(1 if problem=='bad-count' else 0))+' test'+(')' if count==1 else 's)'))
if raw and problem not in {'no-terminal','order'}: print('INSTRUMENTATION_CODE: -1')
if raw and problem=='duplicate': print('INSTRUMENTATION_CODE: -1')
'''
CASES = {
    "green": (0, SUITES), "focused-red": (1, SUITES), "named-red": (1, SUITES),
    "named-both-red": (1, SUITES), "focused-real-and-flake": (1, SUITES),
    "retry-green-D": (0, [SUITES[0], D_RETRY, *SUITES[1:]]),
    "retry-green-A": (0, [SUITES[0], A_RETRY, *SUITES[1:]]),
    "focused-two-flakes": (0, [SUITES[0], D_RETRY, A_RETRY, *SUITES[1:]]),
    "retry-red": (1, [SUITES[0], D_RETRY, *SUITES[1:]]),
}
CASES.update({key: (1, SUITES[:1]) for key in (
    'focused-transport','focused-crash','focused-no-terminal','focused-terminal-before-summary',
    'focused-duplicate-terminal','focused-short-count','focused-numtests-mismatch','focused-no-numtests',
    'focused-empty','focused-bad-count','focused-fail-plus-ok','focused-failure-no-summary',
    'focused-fail-short-summary','focused-duplicate-summary','focused-duplicate-method',
    'focused-unparseable-method','focused-missing-entry','focused-wrong-raw-failures','focused-error',
    'focused-crash-plus-ok','focused-failed-marker-plus-ok','focused-wrong-class','focused-count-swap',
    'focused-dangling-before','focused-dangling-after','focused-fail-dangling-before','focused-fail-dangling-after',
)})
CASES.update({'retry-'+fault: (1,[SUITES[0], D_RETRY]) for fault in (
    'transport','crash','no-terminal','order','duplicate','mixed','status2','error','wrong-method',
)})
CASES.update({'named-'+fault: (1,SUITES[:2]) for fault in (
    'transport','crash','no-terminal','order','duplicate','wrong-count','error','short-red','wrong-class',
)})
with TemporaryDirectory() as directory:
    root = Path(directory)
    for name, text in [('adb', ADB), ('sleep', '#!/bin/bash\nexit 0\n')]:
        f=root/name; f.write_text(text); f.chmod(0o755)
    for name,(rc,expected) in CASES.items():
        trace=root/'calls'; trace.write_text('')
        work=root/name; work.mkdir()
        env={**os.environ, 'PATH':str(root)+':'+os.environ['PATH'], 'ADB':str(root/'adb'),
             'SCENARIO':name, 'TRACE':str(trace), 'GITHUB_STEP_SUMMARY':''}
        p=run(['bash',str(SCRIPTS/'focused-ui.sh')],cwd=work,env=env,text=True,capture_output=True)
        actual=trace.read_text().splitlines()
        assert (p.returncode,actual)==(rc,expected), (name,p.returncode,actual,p.stdout,p.stderr)
        if name in {'focused-transport','named-transport'}: assert 'rc=7' in p.stdout, name
        if name=='retry-transport': assert 'adb exited 7' in p.stdout, name
        print(f'{name}: result={p.returncode}, invocations={len(actual)}')
    allow=[line.strip() for line in (SCRIPTS/'flake-retry.sh').read_text().split('ALLOW=(\n',1)[1].split('\n)',1)[0].splitlines()]
    assert allow==['"'+m+' '+c+'"' for c,m in (s.split('#') for s in (D,A))], allow
    # Screenshot use remains non-raw, with its existing caller-supplied count and exact method.
    legacy=root/'auto.txt'; retry=root/'auto-retry.txt'; c,m=A.split('#')
    legacy.write_bytes(f'There was 1 failure:\r\n1) {m}({c})\r\nFAILURES!!!\r\nTests run: 25,  Failures: 1\r\n'.encode())
    for count,result in [(25,0),(26,1)]:
        trace.write_text('')
        p=run(['bash',str(SCRIPTS/'flake-retry.sh'),str(legacy),str(retry),str(count)],env=env,text=True,capture_output=True)
        assert p.returncode==result and trace.read_text().splitlines()==([A_RETRY] if result==0 else []), p
        if result==0: assert 'FLAKE RETRY used:' in retry.read_text()
print(f'{len(CASES)+2} actual runner/helper integration checks passed')
