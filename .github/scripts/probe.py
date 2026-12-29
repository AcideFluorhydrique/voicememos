"""Installs the release APK over and over and saves a first recording, counting the crashes."""
import importlib.util, os, sys, time
spec = importlib.util.spec_from_file_location('e2e', '.github/scripts/emulator_e2e.py')
e = importlib.util.module_from_spec(spec)
sys.argv = ['x', 'apks', 'probe']
spec.loader.exec_module(e)
e.STEPS = [e.step_start, e.step_record_pause_resume_save]
e.NEEDS = {}
os.makedirs('probe', exist_ok=True)
apk = [os.path.join('apks', f) for f in os.listdir('apks') if f.endswith('.apk')][0]
e.sh('svc power stayon true'); e.sh('wm dismiss-keyguard')
e.sh('settings put global hide_error_dialogs 1')
tally = {}
def cycles(mode, n):
	for i in range(n):
		e.OUT_ROOT = f'probe/{mode}-{i}'
		_, results = e.run_apk(apk)
		bad = [r for r in results if r[1] != 'passed']
		kind = 'ok' if not bad else 'CRASH' if any('crashed' in r[2] for r in bad) else 'other'
		tally.setdefault(mode, []).append(kind)
		print(f'PROBE {mode} {i}: {kind}', flush=True)
cycles('jit', 5)
e.adb('root'); time.sleep(3)
e.sh('setprop dalvik.vm.usejit false; stop; sleep 2; start'); time.sleep(5)
for _ in range(60):
	if e.sh('getprop init.svc.bootanim').strip() == 'stopped' and 'package' in e.sh('pm path android'): break
	time.sleep(2)
time.sleep(20)
e.sh('wm dismiss-keyguard'); e.sh('svc power stayon true')
cycles('nojit', 4)
print('PROBE TALLY', tally, flush=True)
