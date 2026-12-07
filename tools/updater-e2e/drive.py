# UI helpers for the updater end-to-end check (see run.sh).
import re, subprocess, sys, time, os
ADB=[os.path.expanduser('~/Library/Android/sdk/platform-tools/adb'),'-s','emulator-5580']
P='com.intuition.sztunnel.debug'
def sh(*a): return subprocess.run(ADB+['shell',*a],capture_output=True,text=True).stdout
def adb(*a): return subprocess.run(ADB+list(a),capture_output=True,text=True).stdout
def nodes():
    sh('uiautomator','dump','/sdcard/u.xml'); return re.findall(r'<node [^>]*>', sh('cat','/sdcard/u.xml'))
def texts(): return [re.search(r'text="([^"]*)"',n).group(1) for n in nodes() if 'text="' in n and 'text=""' not in n]
def find(pat):
    for n in nodes():
        if re.search(pat, n):
            b=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',n).group(1)))); return ((b[0]+b[2])//2,(b[1]+b[3])//2)
def tap(pat, tries=1):
    for _ in range(tries):
        p=find(pat)
        if p: sh('input','tap',str(p[0]),str(p[1])); time.sleep(1.2); return True
        time.sleep(1)
    print('   NOT FOUND', pat); return False
def wait_text(pat, secs=40):
    end=time.time()+secs
    while time.time()<end:
        t=texts()
        if any(re.search(pat,x) for x in t): return t
        time.sleep(1)
    print('   TIMEOUT waiting for', pat, '; screen:', texts()[:12]); return None
def version(): return re.search(r'versionName=(\S+)', sh('dumpsys','package',P)).group(1)
def fresh(apk):
    adb('uninstall',P); print(' install', adb('install','-t',apk).strip().splitlines()[-1])
    sh('pm','grant',P,'android.permission.POST_NOTIFICATIONS')
    sh('appops','set',P,'REQUEST_INSTALL_PACKAGES','allow')
    sh('mkdir','-p',f'/sdcard/Android/data/{P}/files')
    adb('push', os.environ['UPDATE_API_FILE'], f'/sdcard/Android/data/{P}/files/update-api.txt')
def window():
    # Leave whatever is open the way a person would (Back), without stopping the app.
    for _ in range(3): sh('input','keyevent','KEYCODE_BACK'); time.sleep(0.4)
    sh('am','start','-n',f'{P}/org.amnezia.awg.activity.SettingsActivity'); time.sleep(2)
    tap(r'text="(Check for updates|Version [^"]* is available)"', 3); time.sleep(3)
    t=texts(); return t
def update_via_ui(expect_version):
    """From the update window: Update -> Android's confirmation -> installed."""
    if not tap(r'text="Update"', 5): return False
    if not wait_text(r'Do you want to update this app\?', 60): return False
    tap(r'text="Update"', 3)
    end=time.time()+60
    while time.time()<end:
        try:
            if version().startswith(expect_version): return True
        except Exception: pass
        time.sleep(1)
    print('   version stayed', version()); return False
