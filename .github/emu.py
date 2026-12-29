"""Temporary: runs every device test on an emulator, starting a new emulator when one dies."""
import glob, os, re, subprocess, sys, time
part, setup = sys.argv[1], sys.argv[2]
SDK = os.environ['ANDROID_HOME']; ADB = SDK + '/platform-tools/adb'; PKG = 'com.sugarbridge.app'
os.environ['ANDROID_AVD_HOME'] = os.path.expanduser('~/.android/avd')
def adb(*a, t=60):
    try: return subprocess.run([ADB, *a], capture_output=True, text=True, errors='replace', timeout=t).stdout
    except subprocess.TimeoutExpired: return ''
def alive(): return 'ok' in adb('shell', 'echo', 'ok', t=30)
starts = 0
def start():
    global starts; starts += 1
    subprocess.run(['pkill', '-9', '-f', 'qemu-system']); time.sleep(5)
    log = open(f'emulator{starts}.log', 'w')
    subprocess.Popen([SDK + '/emulator/emulator', '-avd', 'test', '-no-window', '-no-audio', '-no-boot-anim', '-no-snapshot', '-wipe-data', '-gpu', 'auto', '-feature', '-Vulkan', '-memory', '4096', '-cores', '4'], stdout=log, stderr=log)
    adb('wait-for-device', t=300)
    for _ in range(100):
        if '1' in adb('shell', 'getprop', 'sys.boot_completed'): break
        time.sleep(3)
    time.sleep(15); adb('root'); time.sleep(5); adb('wait-for-device')
    adb('shell', 'echo keep > /sys/power/wake_lock'); adb('unroot'); time.sleep(5); adb('wait-for-device')
    for _ in range(40):
        try:
            if float(adb('shell', 'cat', '/proc/loadavg').split()[0]) < 2: break
        except (IndexError, ValueError): pass
        time.sleep(10)
    if part != 'smoke':
        for f in glob.glob('app/build/outputs/apk/debug/*.apk') + glob.glob('app/build/outputs/apk/androidTest/debug/*.apk'): adb('install', '-r', '-t', f, t=300)
    subprocess.Popen(f'{ADB} logcat -v time > logcat{starts}.txt', shell=True)
    print(time.strftime('%T'), 'emulator', starts, 'ready', flush=True)
def run(what, t):
    """name -> (code, trace)"""
    out = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', what, PKG + '.test/androidx.test.runner.AndroidJUnitRunner', t=t) if True else ''
    res = {}
    for block in re.split(r'INSTRUMENTATION_STATUS_CODE: ', out)[0:]: pass
    cur = ''
    for m in re.finditer(r'(.*?)INSTRUMENTATION_STATUS_CODE: (-?\d+)', out, re.S):
        body, code = m.group(1), int(m.group(2))
        if code == 1: continue
        c = re.search(r'STATUS: class=(\S+)', body); n = re.search(r'STATUS: test=(\S+)', body); s = re.search(r'STATUS: stack=(.*?)(?=INSTRUMENTATION_STATUS: |$)', body, re.S)
        if c and n: res[c.group(1).split('.')[-1] + '#' + n.group(1)] = (code, (s.group(1) if s else '').strip())
    return res
tests = {}
for f in glob.glob('app/src/androidTest/java/**/*.kt', recursive=True):
    src = open(f).read(); cls = re.search(r'^class (\w+)', src, re.M); pk = re.search(r'^package (\S+)', src, re.M).group(1)
    ms = re.findall(r'@Test\b[^\n]*\n(?:\s*@[^\n]*\n)*\s*fun (\w+)', src)
    if ms and cls: tests[pk + '.' + cls.group(1)] = ms
groups = {'data': ['HistoryRestoreTest', 'HealthConnectTest', 'LocalSourcesTest'], 'web': ['LibreViewDownloadTest', 'PrivacyTest', 'LanguageSwitchTest'], 'ui': ['ScreenshotTest', 'StatusBarCardTest', 'XpMeterTest', 'DeveloperLogTest', 'StatusIconTest'], 'misc': ['IntentSafetyTest', 'UpdateOfferTest', 'UpdaterTest']}
named = sum(groups.values(), [])
mine = {c: m for c, m in tests.items() if (c.split('.')[-1] in groups[part] if part in groups else c.split('.')[-1] not in named)}
start(); results = {}; deaths = []
for c, ms in sorted(mine.items()):
    short = c.split('.')[-1]; t0 = time.time()
    got = run(c, 1500) if part == 'app' else {}
    for m in ms:
        if f'{short}#{m}' in got: continue
        for attempt in (1, 2):
            if not alive(): start()
            r = run(f'{c}#{m}', 300)
            if f'{short}#{m}' in r: got.update(r); print(time.strftime('%T'), short, m, r[f'{short}#{m}'][0], flush=True); break
            deaths.append(f'{short}#{m} attempt {attempt}: no result, emulator {"alive" if alive() else "DEAD"}')
            print(deaths[-1], flush=True)
        else: got[f'{short}#{m}'] = (-99, 'no result in two attempts')
    results.update(got)
    print(time.strftime('%T'), short, len(ms), 'tests,', 'failed:', [k for k, v in got.items() if v[0] in (-1, -2, -99)], f'{time.time()-t0:.0f} s', flush=True)
bad = {k: v for k, v in results.items() if v[0] in (-1, -2, -99)}; skip = [k for k, v in results.items() if v[0] in (-3, -4)]
for k, v in bad.items(): print('FAILED', k, '\n', v[1][:3500])
print('SKIPPED', skip); print('NO RESULT', deaths)
print(f'TOTAL {part}: {len(results)} of {sum(map(len, mine.values()))} tests ran, {len(bad)} failed, {len(skip)} skipped, {starts} emulators')
sys.exit(1 if bad else 0)
