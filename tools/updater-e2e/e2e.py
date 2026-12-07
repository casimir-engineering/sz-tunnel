# End-to-end updater check: drives the real app UI against a local releases server.
import sys, glob, os; sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); from drive import *
R = sys.argv[1]  # folder of b<version>/ test releases; v<version>/ ones are served
def publish(*vs):
    for d in glob.glob(R + '/v*'): os.rename(d, R + '/b' + os.path.basename(d)[1:])
    for v in vs: os.rename(f'{R}/b{v}', f'{R}/v{v}')
fails = []
def expect(name, cond):
    print(('PASS ' if cond else 'FAIL ') + name)
    if not cond: fails.append(name)
def newest_shown(t): return t is not None and any('You have the newest version' in x for x in t)
def offer_shown(t, v): return t is not None and any(x.endswith(' ' + v) for x in t) and 'Update' in t
def home(): sh('input','keyevent','KEYCODE_HOME'); time.sleep(1)
def notif_title():
    d = sh('dumpsys','notification','--noredact')
    m = re.findall(r'android\.title=String \(([^)]*is available)\)', d); return m
adb('root'); time.sleep(3); adb('reverse','tcp:8765','tcp:8765')
B = lambda v: f'{R}/b{v}/sz-tunnel-{v}.apk'

print('== 1. update, then check again in the new version')
publish('9.0.2'); fresh(B('9.0.1'))
t = window(); expect('9.0.1 offers 9.0.2 with highlights', offer_shown(t, '9.0.2') and any('Test release 9.0.2' in x for x in t))
expect('install 9.0.2 through the window', update_via_ui('9.0.2'))
time.sleep(2); t = window(); t = wait_text('newest version|is available|nstall', 20)
expect('after updating, window says newest (not Installing)', newest_shown(t)); home()

print('== 2. a newer release appears: found and installed without restarting the app')
publish('9.0.3')
t = window(); t = wait_text(r'9\.0\.3', 20)
expect('9.0.2 offers 9.0.3', offer_shown(t, '9.0.3'))
expect('install 9.0.3 through the window', update_via_ui('9.0.3'))
time.sleep(2); window(); t = wait_text('newest version|is available|nstall', 20)
expect('after second update, window says newest', newest_shown(t)); home()

print('== 3. cancel at Android\'s confirmation, then install')
publish('9.0.3'); fresh(B('9.0.1'))
window(); tap(r'text="Update"', 5); wait_text(r'Do you want to update this app\?', 60); tap(r'text="Cancel"', 3); time.sleep(2)
t = wait_text(r'^Install$', 15)
expect('after cancel, window offers Install', t is not None)
tap(r'text="Install"', 3); wait_text(r'Do you want to update this app\?', 60); tap(r'text="Update"', 3)
for _ in range(60):
    if version().startswith('9.0.3'): break
    time.sleep(1)
expect('install after cancel', version().startswith('9.0.3'))
time.sleep(2); window(); t = wait_text('newest version|is available|nstall', 20)
expect('window says newest', newest_shown(t)); home()

print('== 4. daily notification before and after an update')
publish('9.0.2'); fresh(B('9.0.1'))
sh('am','start','-n',f'{P}/org.amnezia.awg.activity.MainActivity'); time.sleep(4)
for _ in range(3): sh('input','keyevent','KEYCODE_BACK'); time.sleep(0.4)
sh('cmd','jobscheduler','run','-f',P,'7301'); time.sleep(5)
expect('daily check notifies 9.0.2', any('9.0.2' in x for x in notif_title()))
window(); update_via_ui('9.0.2'); time.sleep(3)
expect('notification gone after updating', not notif_title())
expect('daily check still scheduled in the new version', 'Could not find' not in sh('cmd','jobscheduler','run','-f',P,'7301'))
publish('9.0.3'); time.sleep(4); sh('cmd','jobscheduler','run','-f',P,'7301'); time.sleep(6)
expect('daily check in new version notifies 9.0.3', any('9.0.3' in x for x in notif_title()))
home()
print('\nRESULT:', 'ALL PASS' if not fails else 'FAILED: ' + '; '.join(fails))
sys.exit(1 if fails else 0)
