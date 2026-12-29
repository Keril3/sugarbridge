"""Temporary: the smoke test again and again, telling what every swipe shows."""
import sys, os, time, io, contextlib, traceback
src = open('ci/.github/emu.py').read().split('def run(')[0]
sys.argv = ['emu', 'smoke', 'google']; exec(src)
os.environ['ADB'] = ADB
smoke_src = open('tools/smoke_test.py').read().replace('__file__', repr(os.path.abspath('tools/smoke_test.py')))
tally = []
for n in range(1, 4):
    if n == 1 or not alive(): start()
    g = {'__name__': 'smoke'}; exec(compile(smoke_src, 'smoke', 'exec'), g)
    trace = []
    def scroll_to(text, contains=False, swipes=8, lowest=1950, g=g, trace=trace):
        trace.append(f'--- looking for {text!r}')
        for i in range(40):
            t = time.time(); ns = g['nodes']()
            words = [f'{t_ or d}@{c[1]}' for t_, d, c in ns if (t_ or d)]
            trace.append(f'  {time.strftime("%T")} swipe {i} ({time.time()-t:.1f} s): ' + ' | '.join(w[:28] for w in words))
            for t_, d, c in ns:
                if ((text in t_ or text in d) if contains else (t_ == text or d == text)):
                    if 200 < c[1] < lowest: return c
                    break
            g['down']()
        g['fail'](f'not found by scrolling: {text!r}')
    g['scroll_to'] = scroll_to
    # software rendering drops most of a quick swipe: the same way, slower
    def down(times=1, g=g):
        for _ in range(times):
            g['shell']('input', 'swipe', '540', '1700', '540', '800', '1200'); time.sleep(1.2)
    g['down'] = down
    sys.argv = ['smoke', 'app/build/outputs/apk/smoke/app-smoke.apk']
    adb('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'); adb('shell', 'wm', 'dismiss-keyguard')
    code = 'crash'
    try: g['main']()
    except SystemExit as e: code = e.code
    except Exception as e: code = repr(e)[:150]
    up = alive()
    tally.append('passed' if code == 0 else f'FAILED at step {g["steps_done"]} ({"emulator alive" if up else "EMULATOR DEAD"}) {code}')
    print('ROUND', n, tally[-1], flush=True)
    if code != 0 and up:
        print('\n'.join('TRACE ' + x for x in trace[-10:]))
        print('\n'.join('LOG ' + l for l in adb('shell', 'logcat', '-d', '-t', '4000').splitlines() if any(k in l for k in ('SugarSync', 'AndroidRuntime: ', 'ActivityTaskManager: START', 'Displayed com.sugar', 'InputDispatcher'))) [-3500:])
print('TALLY', tally); sys.exit(0 if tally.count('passed') == 3 else 1)
