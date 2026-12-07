# End-to-end updater check: drives the real app UI against a local releases server (see run.sh).
# ONLY=5,6 runs just those scenarios.
import sys, glob, os; sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); from drive import *
R = sys.argv[1]  # folder of b<version>/ test releases; v<version>/ ones are served
B = lambda v: f'{R}/b{v}/sz-tunnel-{v}.apk'
CONFIRM = r'Do you want to update this app\?'
fails = []

def publish(*vs):
    for d in glob.glob(R + '/v*'): os.rename(d, R + '/b' + os.path.basename(d)[1:])
    for v in vs: os.rename(f'{R}/b{v}', f'{R}/v{v}')
def expect(name, cond):
    print(('PASS ' if cond else 'FAIL ') + name)
    if not cond: fails.append(name)
    return cond
def newest_shown(t): return t is not None and any('You have the newest version' in x for x in t)
def offer_shown(t, v): return t is not None and any(x.endswith(' ' + v) for x in t) and 'Update' in t
def home(): sh('input','keyevent','KEYCODE_HOME'); time.sleep(1)
def notif_titles(): return re.findall(r'android\.title=String \(([^)]*)\)', sh('dumpsys','notification','--noredact'))
def installed(v, secs=60):
    for _ in range(secs):
        try:
            if version().startswith(v): return True
        except Exception: pass
        time.sleep(1)
    return False
def says_newest():
    window(); return newest_shown(wait_text('newest version|is available|nstall', 20))

def s1():
    print('== 1. update, then check again in the new version')
    publish('9.0.2'); fresh(B('9.0.1'))
    t = window(); expect('9.0.1 offers 9.0.2 with highlights', offer_shown(t, '9.0.2') and any('Test release 9.0.2' in x for x in t))
    expect('install 9.0.2 through the window', update_via_ui('9.0.2'))
    time.sleep(2); expect('after updating, window says newest (not Installing)', says_newest()); home()

def s2():
    print('== 2. a newer release appears: found and installed without restarting the app')
    publish('9.0.3')
    window(); t = wait_text(r'9\.0\.3', 20)
    expect('9.0.2 offers 9.0.3', offer_shown(t, '9.0.3'))
    expect('install 9.0.3 through the window', update_via_ui('9.0.3'))
    time.sleep(2); expect('after second update, window says newest', says_newest()); home()

def s3():
    print("== 3. cancel at Android's confirmation, then install")
    publish('9.0.3'); fresh(B('9.0.1'))
    window(); tap(r'text="Update"', 5); wait_text(CONFIRM, 60); tap(r'text="Cancel"', 3); time.sleep(2)
    expect('after cancel, window offers Install', wait_text(r'^Install$', 15) is not None)
    tap(r'text="Install"', 3); wait_text(CONFIRM, 60); tap(r'text="Update"', 3)
    expect('install after cancel', installed('9.0.3'))
    time.sleep(2); expect('window says newest', says_newest()); home()

def s4():
    print('== 4. daily notification before and after an update')
    publish('9.0.2'); fresh(B('9.0.1'))
    sh('am','start','-n',f'{P}/org.amnezia.awg.activity.MainActivity'); time.sleep(4)
    for _ in range(3): sh('input','keyevent','KEYCODE_BACK'); time.sleep(0.4)
    sh('cmd','jobscheduler','run','-f',P,'7301'); time.sleep(5)
    expect('daily check notifies 9.0.2', any('9.0.2 is available' in x for x in notif_titles()))
    window(); update_via_ui('9.0.2'); time.sleep(3)
    expect('notification gone after updating', not any('is available' in x for x in notif_titles()))
    expect('daily check still scheduled in the new version', 'Could not find' not in sh('cmd','jobscheduler','run','-f',P,'7301'))
    publish('9.0.3'); time.sleep(4); sh('cmd','jobscheduler','run','-f',P,'7301'); time.sleep(6)
    expect('daily check in new version notifies 9.0.3', any('9.0.3 is available' in x for x in notif_titles()))
    home()

def s5():
    print('== 5. one tap on Update is enough, even when you leave the app while it downloads')
    publish('9.0.2'); fresh(B('9.0.1'))
    window(); tap(r'text="Update"', 5); home()   # leave during the download
    t = wait_text(CONFIRM + '|is ready to install', 40)
    if not any(re.search(CONFIRM, x) for x in (t or [])):
        # Android may not let a background app put up its confirmation: then a notification offers it.
        expect('a notification offers the install', any('ready to install' in x for x in notif_titles()))
        sh('cmd','statusbar','expand-notifications'); time.sleep(1.5); tap(r'text="[^"]*ready to install"', 3)
        t = wait_text(CONFIRM, 20)
    expect("Android's confirmation comes without tapping Update again", t is not None and any(re.search(CONFIRM, x) for x in t))
    tap(r'text="Update"', 3)
    expect('installed 9.0.2', installed('9.0.2')); home()

def s6():
    print('== 6. one tap on Update is enough, even if the window is rebuilt while it downloads')
    publish('9.0.2'); fresh(B('9.0.1'))
    window(); tap(r'text="Update"', 5)
    sh('cmd','uimode','night','yes'); time.sleep(2)   # a configuration change rebuilds the window
    t = wait_text(CONFIRM, 40)
    sh('cmd','uimode','night','no')
    expect("Android's confirmation comes without tapping Update again", t is not None)
    tap(r'text="Update"', 3)
    expect('installed 9.0.2', installed('9.0.2')); home()

adb('root'); time.sleep(3); adb('reverse','tcp:8765','tcp:8765')
ONLY = set(os.environ.get('ONLY', '').split(',')) - {''}
for n, f in enumerate([s1, s2, s3, s4, s5, s6], 1):
    if not ONLY or str(n) in ONLY: f()
print('\nRESULT:', 'ALL PASS' if not fails else 'FAILED: ' + '; '.join(fails))
sys.exit(1 if fails else 0)
