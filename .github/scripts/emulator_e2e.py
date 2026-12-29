#!/usr/bin/env python3
"""Drive Voice Memos on a running emulator the way a person would and check it keeps working.

Usage: emulator_e2e.py <apk dir> <results dir>

Every APK in the folder goes through the same steps: start, record, pause and resume, discard,
keep recording in the background, use the notification buttons, play and seek, rename,
favourite, search, share, trim, delete by button, by swipe and one this install does not own,
recover and purge in Recently Deleted, every setting, every recording format, rotation, dark
mode, being killed in the background, the deep links and the permissions being refused.

Controls are found the way TalkBack finds them, by their label or by their test tag, which the
app exposes as a resource id. Nothing depends on a screen position. The screen is read with
uiautomator2, the uiautomator command waits for the screen to be still for a second and the
recorder's timer never is.

Each step leaves a screenshot. After each step the crash buffer is read, a crash fails that
step and the app is started again, so one problem does not hide the steps after it. The
results dir gets one folder per APK with the screenshots, the UI of every failed step, the
logcat and a summary, and the summary is also written to the GitHub job summary.

The exit status is non zero if any step failed on any APK.
"""

import math
import os
import re
import shlex
import struct
import subprocess
import sys
import tempfile
import time
import traceback
import wave
import xml.etree.ElementTree as ET

APK_DIR, OUT_ROOT = sys.argv[1], sys.argv[2]

SEED_TITLE = 'Left behind'

# ---------------------------------------------------------------------------------------------
# adb


def adb(*args, check=False, timeout=120):
	r = subprocess.run(['adb', *args], capture_output=True, text=True, timeout=timeout)
	if check and r.returncode:
		raise RuntimeError(f'adb {" ".join(args)}: {r.stdout}{r.stderr}')
	return r.stdout


def sh(command, timeout=120):
	return adb('shell', command, timeout=timeout)


def keyevent(*codes):
	sh('input keyevent ' + ' '.join(str(c) for c in codes))
	time.sleep(.8)


def back():
	keyevent('KEYCODE_BACK')


def home():
	keyevent('KEYCODE_HOME')


API = int(sh('getprop ro.build.version.sdk').strip())
# the app records into Recordings from android 12, into Music before that
FOLDER = '/sdcard/Recordings/RecorderApp' if API >= 31 else '/sdcard/Music/RecorderApp'
RELATIVE = ('Recordings' if API >= 31 else 'Music') + '/RecorderApp/'

BUILD_TOOLS = sorted(
	(os.path.join(os.environ['ANDROID_HOME'], 'build-tools', d)
	 for d in os.listdir(os.path.join(os.environ['ANDROID_HOME'], 'build-tools'))),
	key=lambda p: [int(x) if x.isdigit() else 0 for x in re.split(r'[.-]', os.path.basename(p))],
)[-1]


APP_LABEL = ['']


def label_of(apk):
	out = subprocess.run([os.path.join(BUILD_TOOLS, 'aapt2'), 'dump', 'badging', apk],
	                     capture_output=True, text=True).stdout
	m = re.search(r"application-label:'([^']*)'", out)
	return m.group(1) if m else 'Voice Memos'


def package_of(apk):
	return subprocess.run([os.path.join(BUILD_TOOLS, 'aapt2'), 'dump', 'packagename', apk],
	                      capture_output=True, text=True).stdout.strip()


# ---------------------------------------------------------------------------------------------
# the screen


class Node:
	def __init__(self, el, window=0):
		self.window = window
		self.text = el.get('text', '')
		self.desc = el.get('content-desc', '')
		self.rid = el.get('resource-id', '')
		self.cls = el.get('class', '')
		self.package = el.get('package', '')
		self.checked = el.get('checked') == 'true'
		self.selected = el.get('selected') == 'true'
		self.enabled = el.get('enabled') != 'false'
		m = re.match(r'\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]', el.get('bounds', ''))
		self.x1, self.y1, self.x2, self.y2 = map(int, m.groups()) if m else (0, 0, 0, 0)

	@property
	def center(self):
		return (self.x1 + self.x2) // 2, (self.y1 + self.y2) // 2

	@property
	def label(self):
		return self.text or self.desc

	def __repr__(self):
		return f'<{self.cls.split(".")[-1]} text={self.text!r} desc={self.desc!r} id={self.rid!r}>'


LAST_XML = ['']


def parse(xml):
	"""The nodes of a dump, each knowing which window it is in, the top level nodes are windows."""
	LAST_XML[0] = xml
	root = ET.fromstring(xml.encode('utf-8') if isinstance(xml, str) else xml)
	nodes = []
	for window, top in enumerate(root.findall('node')):
		nodes += [Node(el, window) for el in top.iter('node')]
	return nodes


def _connect_u2():
	try:
		import uiautomator2
		device = uiautomator2.connect()
		device.dump_hierarchy()
		return device
	except Exception as e:
		print(f'uiautomator2 is not usable, falling back to the uiautomator command: {e}', flush=True)
		return None


U2 = _connect_u2()


def dump():
	"""Every node on screen, the app's windows and the system's alike."""
	if U2 is not None:
		for _ in range(4):
			try:
				return parse(U2.dump_hierarchy(compressed=False))
			except Exception as e:
				print(f'  dump failed: {e}', flush=True)
				time.sleep(1)
		return []
	for _ in range(4):
		sh('rm -f /sdcard/ui.xml')
		sh('uiautomator dump /sdcard/ui.xml', timeout=60)
		xml = sh('cat /sdcard/ui.xml')
		if '<hierarchy' in xml:
			try:
				return parse(xml[xml.index('<?xml'):] if '<?xml' in xml else xml)
			except ET.ParseError:
				pass
		# the dump gives up while the screen is still animating, give it a moment
		time.sleep(1)
	return []


def rid_matches(node, rid):
	# a test tag comes through as is, a view id as package:id/name
	return node.rid == rid or node.rid.endswith(':id/' + rid)


def matches(node, text=None, desc=None, rid=None, label=None, contains=None, package=None,
            cls=None):
	if cls is not None and node.cls != cls:
		return False
	# a clickable node whose text got clipped away still carries its label as description
	if text is not None and node.text.casefold() != text.casefold() \
			and not (not node.text and node.desc.casefold() == text.casefold()):
		return False
	if desc is not None and node.desc.casefold() != desc.casefold():
		return False
	if rid is not None and not rid_matches(node, rid):
		return False
	if label is not None and label.casefold() not in (node.text.casefold(), node.desc.casefold()):
		return False
	if contains is not None and contains.lower() not in (node.text + ' ' + node.desc).lower():
		return False
	if package is not None and node.package != package:
		return False
	return True


def find(nodes=None, **query):
	nodes = dump() if nodes is None else nodes
	for node in nodes:
		if matches(node, **query):
			return node
	return None


def find_all(nodes=None, **query):
	nodes = dump() if nodes is None else nodes
	return [node for node in nodes if matches(node, **query)]


ANR_TEXT = re.compile(r"(.+?) (?:isn.t responding|keeps stopping|has stopped)", re.I)


def foreign_dialog(nodes):
	"""The app named in a not responding or keeps stopping dialog of the system, or None."""
	for node in nodes:
		m = ANR_TEXT.search(node.text)
		if m:
			return m.group(1).strip()
	return None


def dismiss_foreign_dialogs(nodes):
	"""Close a not responding dialog about another app, the emulator's System UI and launcher
	hang now and then, the dialog then covers the app. Ours is left for check_crash."""
	name = foreign_dialog(nodes)
	if name is None or name.startswith(APP_LABEL[0]):
		return False
	for label in ('Wait', 'Close app', 'OK', 'Close'):
		button = find(nodes, text=label)
		if button is not None:
			print(f'  dismissed a dialog about {name!r} with {label!r}', flush=True)
			tap_node(button, pause=1)
			return True
	back()
	return True


def wait_for(timeout=15, gone=False, **query):
	"""The node once it is on screen, or True once it has left when gone is set."""
	deadline = time.time() + timeout
	while True:
		nodes = dump()
		if dismiss_foreign_dialogs(nodes):
			continue
		node = find(nodes, **query)
		if gone and node is None:
			return True
		if not gone and node is not None:
			return node
		if time.time() > deadline:
			what = ', '.join(f'{k}={v!r}' for k, v in query.items())
			raise AssertionError(f'{"still showing" if gone else "never showed"}: {what}')
		time.sleep(.7)


def tap_node(node, pause=1.2):
	x, y = node.center
	sh(f'input tap {x} {y}')
	time.sleep(pause)


def bounds(node):
	return node.x1, node.y1, node.x2, node.y2


def tap(timeout=15, pause=1.2, **query):
	"""Tap a node once it stopped moving.

	Sheets slide up and dialogs move with the keyboard, a tap on where a control was a
	moment ago lands on the scrim and dismisses the sheet or the dialog instead.
	"""
	node = wait_for(timeout=timeout, **query)
	for _ in range(8):
		time.sleep(.35)
		again = find(**query)
		if again is not None and bounds(again) == bounds(node):
			break
		node = again or node
	tap_node(node, pause)
	return node


def tap_in_dialog(title, text, timeout=15):
	"""Tap text in the dialog headed title, not a control of the same name behind it."""
	deadline = time.time() + timeout
	while True:
		nodes = dump()
		heading = find(nodes, text=title)
		candidates = find_all(nodes, text=text) or find_all(nodes, desc=text)
		if heading is not None:
			# the dialog is a window of its own, a control with the same label behind it is not
			own = [n for n in candidates if n.window == heading.window]
			below = [n for n in (own or candidates) if n.y1 > heading.y1] or own
		else:
			below = []
		if below:
			target = min(below, key=lambda n: n.y1 - heading.y1)
			time.sleep(.6)
			# the keyboard moves the dialog up, a tap on where the button was misses the
			# dialog and dismisses it, only tap a button that stayed in place
			again = [n for n in find_all(text=text) + find_all(desc=text)
			         if (n.x1, n.y1, n.x2, n.y2) == (target.x1, target.y1, target.x2, target.y2)]
			if again:
				print(f'  dialog {title!r}: tapping {text!r} at {bounds(target)}', flush=True)
				tap_node(target)
				return
		if time.time() > deadline:
			raise AssertionError(f'no {text!r} under {title!r}')
		time.sleep(.7)


def tap_lowest(text, timeout=15):
	"""Tap the lowest node showing text, the one in a sheet rising from the bottom."""
	wait_for(text=text, timeout=timeout)
	node = max(find_all(text=text), key=lambda n: n.y1)
	# the sheet slides up, wait for it to stop before tapping
	for _ in range(8):
		time.sleep(.35)
		found = find_all(text=text)
		again = max(found, key=lambda n: n.y1) if found else node
		if bounds(again) == bounds(node):
			break
		node = again
	tap_node(node)


def swipe(x1, y1, x2, y2, ms=350):
	sh(f'input swipe {int(x1)} {int(y1)} {int(x2)} {int(y2)} {ms}')
	time.sleep(1.2)


def screen_size():
	m = re.search(r'(\d+)x(\d+)', sh('wm size'))
	return tuple(map(int, m.groups())) if m else (1080, 2400)


def type_text(text):
	# input text takes %s for a space and nothing that the shell would read
	sh('input text ' + shlex.quote(text.replace(' ', '%s')))
	time.sleep(.8)


def clear_field():
	keyevent('KEYCODE_MOVE_END')
	sh('input keyevent ' + ' '.join(['KEYCODE_DEL'] * 60))
	time.sleep(.5)


def hide_keyboard():
	if 'mInputShown=true' in sh('dumpsys input_method'):
		back()


def allow_system_dialog(timeout=8):
	"""Accept whatever the system asks, a permission or media store's write approval."""
	deadline = time.time() + timeout
	while time.time() < deadline:
		nodes = dump()
		for node in nodes:
			if node.package == PKG:
				continue
			if (rid_matches(node, 'permission_allow_button')
					or rid_matches(node, 'permission_allow_foreground_only_button')
					or re.fullmatch(r'(?i)allow|while using the app', node.text)):
				tap_node(node)
				return True
		time.sleep(1)
	return False


def deny_system_dialog(timeout=8, for_good=False):
	deadline = time.time() + timeout
	while time.time() < deadline:
		nodes = dump()
		# android 10 shows it next to the plain refusal, which it takes any number of times
		never_again = find(nodes, rid='permission_deny_and_dont_ask_again_button')
		if for_good and never_again is not None:
			tap_node(never_again)
			return True
		for node in nodes:
			if node.package == PKG:
				continue
			if (rid_matches(node, 'permission_deny_button')
					or rid_matches(node, 'permission_deny_and_dont_ask_again_button')
					or re.fullmatch(r"(?i)deny|don.t allow", node.text)):
				tap_node(node)
				return True
		time.sleep(1)
	return False


# ---------------------------------------------------------------------------------------------
# the app


def launch():
	sh(f'monkey -p {PKG} -c android.intent.category.LAUNCHER 1')
	time.sleep(2)


def is_running():
	return bool(sh(f'pidof {PKG}').strip())


def at_home(nodes=None):
	nodes = dump() if nodes is None else nodes
	return (find(nodes, rid='record_button') is not None
	        or find(nodes, text='Allow Access') is not None)


def settled_at_home(nodes):
	return (at_home(nodes) and find(nodes, text='New Recording') is None
	        and find(nodes, text='Cancel') is None
	        and find(nodes, package='com.android.systemui', rid='notification_text') is None)


def go_home(timeout=40):
	"""Back to the memos list from wherever a failed step left the app, by force if need be."""
	sh('cmd statusbar collapse')
	hide_keyboard()
	deadline = time.time() + timeout / 2
	while time.time() < deadline:
		nodes = dump()
		if find(nodes, package=PKG) is None or not is_running():
			launch()
			continue
		if settled_at_home(nodes):
			# a recording a failed step left running would change every count after it
			if find(nodes, rid='recording_indicator') is not None:
				tap(rid='record_button')
				time.sleep(2)
				continue
			return
		back()
	print('  forcing the app to stop to get back to the memos list', flush=True)
	sh(f'am force-stop {PKG}')
	time.sleep(1)
	launch()
	deadline = time.time() + timeout / 2
	while time.time() < deadline:
		if settled_at_home(dump()):
			return
		time.sleep(1)
	raise AssertionError('could not get back to the memos list')


def recordings():
	"""What media store holds in the app folder, as {display name: duration in ms}."""
	where = f"relative_path LIKE '{RELATIVE}%'"
	out = sh('content query --uri content://media/external/audio/media '
	         f'--projection _id:_display_name:duration --where {shlex.quote(where)}')
	found = {}
	for line in out.splitlines():
		m = re.search(r'_id=(\d+), _display_name=(.*), duration=(\S*)$', line.strip())
		if m:
			found[m.group(2)] = (int(m.group(1)), int(m.group(3)) if m.group(3).isdigit() else 0)
	return found


def wait_new_recording(before, timeout=20):
	"""The display name of the recording that showed up since before, with a duration."""
	deadline = time.time() + timeout
	while time.time() < deadline:
		now = recordings()
		new = {k: v for k, v in now.items() if k not in before}
		for name, (_, duration) in new.items():
			if duration > 0:
				return name
		time.sleep(1)
	raise AssertionError(f'no new recording with a duration, before {sorted(before)}, '
	                     f'after {sorted(recordings())}')


def memo_titles(nodes=None):
	"""Titles of the rows on screen, the first text line of every memo row."""
	nodes = dump() if nodes is None else nodes
	rows = find_all(nodes, rid='memo_row')
	texts = [n for n in nodes if n.text and n.cls.endswith('TextView')]
	titles = []
	for row in rows:
		inside = [t for t in texts if row.x1 <= t.center[0] <= row.x2 and row.y1 <= t.center[1] <= row.y2]
		inside.sort(key=lambda t: t.y1)
		if row.text:
			titles.append(row.text.split(',')[0].strip())
		elif inside:
			titles.append(inside[0].text)
	return titles


def memo_row(title):
	nodes = dump()
	for row in find_all(nodes, rid='memo_row'):
		# a row reads as its title, date and length joined with commas
		if row.text.split(', ')[0] == title:
			return row
		for t in nodes:
			if t.text == title and row.y1 <= t.center[1] <= row.y2:
				return row
	return None


def scroll_list(down):
	w, h = screen_size()
	if down:
		swipe(w / 2, h * .7, w / 2, h * .35, ms=500)
	else:
		swipe(w / 2, h * .35, w / 2, h * .8, ms=300)


def find_memo_anywhere(title):
	"""The row of title, scrolling the list from the top to the bottom to find it."""
	row = memo_row(title)
	if row is not None:
		return row
	for _ in range(4):
		scroll_list(down=False)
	seen = None
	for _ in range(10):
		row = memo_row(title)
		if row is not None:
			return row
		titles = memo_titles()
		if titles == seen:
			break
		seen = titles
		scroll_list(down=True)
	for _ in range(4):
		scroll_list(down=False)
	return None


def wait_memo(title, timeout=15, gone=False):
	deadline = time.time() + timeout
	while time.time() < deadline:
		row = memo_row(title)
		if gone and row is None and find_memo_anywhere(title) is None:
			return True
		if not gone and row is not None:
			return row
		if not gone and find(rid='memos_list') is not None:
			row = find_memo_anywhere(title)
			if row is not None:
				return row
		time.sleep(1)
	raise AssertionError(f'memo {title!r} {"still listed" if gone else "not listed"}, '
	                     f'list has {memo_titles()}')


def player_of(row, nodes=None):
	"""The play button of the open card, if the card belongs to row.

	The card hangs under its own row, so the row right above the play button owns it.
	"""
	nodes = dump() if nodes is None else nodes
	rows = find_all(nodes, rid='memo_row')
	for play in find_all(nodes, rid='player_play'):
		above = [r for r in rows if r.y2 <= play.y1]
		if above and max(above, key=lambda r: r.y2).y1 == row.y1:
			return play
	return None


def expand(title):
	"""Open the inline player of this memo, closing another one that is open."""
	for _ in range(3):
		row = wait_memo(title)
		if player_of(row) is not None:
			return
		tap_node(row)
		time.sleep(1)
		row = wait_memo(title)
		if player_of(row) is not None:
			return
	raise AssertionError(f'the player of {title!r} never opened')


def title_of(display_name):
	return os.path.splitext(display_name)[0]


def start_recording():
	tap(rid='record_button')
	allow_system_dialog(timeout=2)
	wait_for(text='New Recording')
	wait_for(desc='Pause', timeout=20)


def open_more(title):
	expand(title)
	tap(rid='card_more')
	wait_for(text='Rename')


# ---------------------------------------------------------------------------------------------
# steps


def step_start():
	for attempt in range(3):
		launch()
		try:
			wait_for(rid='record_button', timeout=20)
			break
		except AssertionError:
			if attempt == 2:
				raise
	wait_memo(SEED_TITLE, timeout=20)


def step_record_pause_resume_save():
	before = recordings()
	start_recording()
	time.sleep(4)
	tap(desc='Pause')
	wait_for(text='Paused')
	shot('recorder-paused')
	time.sleep(2)
	tap(desc='Resume')
	wait_for(desc='Pause')
	time.sleep(3)
	tap(text='Done')
	wait_for(text='New Recording', gone=True)
	name = wait_new_recording(before)
	STATE['recorded'] = title_of(name)
	wait_memo(STATE['recorded'])


def varints(data, at):
	value, shift = 0, 0
	while True:
		byte = data[at]
		value |= (byte & 0x7f) << shift
		at += 1
		shift += 7
		if not byte & 0x80:
			return value, at


def widget_data():
	"""The recorder widget's mode and seconds as the app stored them, None on a release build"""
	# run-as tells a release build apart on stderr only, adb shell keeps that apart
	out = sh(f'run-as {PKG} od -An -tx1 -v files/datastore/recorder_data.proto 2>&1')
	if 'not debuggable' in out or 'unknown package' in out:
		return None
	if 'No such file' in out:
		return 0, 0
	data = bytes(int(h, 16) for h in out.split())
	mode, seconds, at = 0, 0, 0
	# proto3 leaves out what is zero, field 1 the mode, field 2 a duration holding the seconds
	while at < len(data):
		key, at = varints(data, at)
		field, kind = key >> 3, key & 7
		if kind == 0:
			value, at = varints(data, at)
			if field == 1:
				mode = value
		elif kind == 2:
			length, at = varints(data, at)
			inner = data[at:at + length]
			at += length
			if field == 2 and inner[:1] == b'\x08':
				seconds = varints(inner, 1)[0]
		else:
			break
	return mode, seconds


def wait_widget_data(expected, timeout=10):
	"""Waits for the stored widget data to match, a mode and a test on the seconds"""
	mode, check = expected
	deadline = time.time() + timeout
	while True:
		data = widget_data()
		if data is None:
			print('  release build, the widget data cannot be read', flush=True)
			return
		if data[0] == mode and check(data[1]):
			return
		if time.time() > deadline:
			raise AssertionError(f'the widget holds mode {data[0]} at {data[1]}s')
		time.sleep(1)


def step_record_discard():
	before = recordings()
	start_recording()
	time.sleep(2)
	# discarded while paused the widget kept the paused time, it has to go back to zero
	tap(desc='Pause')
	wait_for(text='Paused')
	wait_widget_data((2, lambda seconds: seconds >= 1))
	tap(text='Cancel')
	wait_for(text='Discard Recording?')
	shot('discard-alert')
	tap_in_dialog('Discard Recording?', 'Discard')
	wait_for(text='New Recording', gone=True)
	wait_widget_data((0, lambda seconds: seconds == 0))
	time.sleep(3)
	after = recordings()
	extra = set(after) - set(before)
	assert not extra, f'the discarded recording was kept: {extra}'


def step_record_in_background():
	before = recordings()
	start_recording()
	back()
	wait_for(rid='recording_indicator')
	shot('recording-indicator')
	home()
	time.sleep(4)
	launch()
	wait_for(rid='recording_indicator', timeout=20)
	# the record button reads as stop while a recording runs and saves it straight away
	tap(rid='record_button', desc='Stop')
	wait_for(rid='recording_indicator', gone=True)
	wait_new_recording(before)


def step_notification_buttons():
	before = recordings()
	start_recording()
	back()
	# android 12 and up hold a foreground service notification back for up to ten seconds
	time.sleep(11)
	sh('cmd statusbar expand-notifications')
	time.sleep(2)
	deadline = time.time() + 30
	while find(rid='notification_text', contains='running') is None:
		# android 13 and up group the app's notifications and collapse the group
		for button in find_all(desc='Expand', package='com.android.systemui'):
			tap_node(button, pause=1)
		if time.time() > deadline:
			raise AssertionError('the recorder notification never showed up')
		time.sleep(2)
	shot('notification-running')
	assert find(rid='cancel_button') is None, 'the notification can discard a recording'
	# the buttons are images, they carry the app's ids and descriptions
	tap(rid='pause_button', timeout=10)
	wait_for(rid='notification_text', contains='paused', timeout=15)
	shot('notification-paused')
	tap(rid='resume_button', timeout=10)
	wait_for(rid='notification_text', contains='running', timeout=15)
	tap(rid='stop_button', timeout=10)
	sh('cmd statusbar collapse')
	time.sleep(2)
	launch()
	wait_new_recording(before)
	wait_for(rid='recording_indicator', gone=True)


def step_play_seek_speed():
	# like iOS opening a memo does not play it, it is often opened to share or trim it
	expand(STATE['recorded'])
	timeline = []
	for _ in range(4):
		nodes = dump()
		play = find(nodes, rid='player_play')
		clocks = [n.text for n in nodes if re.fullmatch(r'-?\d+:\d\d', n.text)
		          and play is not None and abs(n.center[1] - play.center[1]) < 260]
		timeline.append(f'{play.desc if play else "?"} {"/".join(clocks)}')
		time.sleep(1)
	print('  player after opening: ' + ', '.join(timeline), flush=True)
	assert not any(t.lower().startswith('pause') for t in timeline), \
		f'opening the memo started playing it: {timeline}'
	# play, pause and play again by hand
	tap(rid='player_play')
	wait_for(rid='player_play', desc='Pause')
	shot('playing')
	tap(rid='player_play')
	wait_for(rid='player_play', desc='Play')
	tap(rid='player_play')
	wait_for(rid='player_play', desc='Pause')
	tap(rid='player_skip_forward')
	tap(rid='player_skip_back')
	def speed_label():
		nodes = dump()
		button = find(nodes, rid='player_speed')
		labels = [n.text for n in nodes if '×' in n.text and button is not None
		          and abs(n.center[0] - button.center[0]) < 80 and abs(n.center[1] - button.center[1]) < 80]
		return labels[0] if labels else '?'

	speeds = [speed_label()]
	for _ in range(4):
		tap(rid='player_speed')
		speeds.append(speed_label())
	assert len(set(speeds)) == 4, f'the speed button went through {speeds}'
	bar = wait_for(rid='player_waveform')
	sh(f'input tap {bar.x1 + (bar.x2 - bar.x1) // 2} {bar.center[1]}')
	time.sleep(1)
	# drag the waveform as a scrub, to the middle, the end would finish the playback and a
	# tap meant to pause would start it over
	swipe(bar.x1 + (bar.x2 - bar.x1) * .1, bar.center[1], bar.x1 + (bar.x2 - bar.x1) * .5,
	      bar.center[1], ms=600)
	if find(rid='player_play', desc='Pause') is not None:
		tap(rid='player_play')
	wait_for(rid='player_play', desc='Play', timeout=30)
	# opened while another memo plays, the next one used to take over its play state
	tap(rid='player_play')
	wait_for(rid='player_play', desc='Pause')
	expand(SEED_TITLE)
	time.sleep(2)
	assert find(rid='player_play', desc='Pause') is None, \
		'the memo opened while another one played started playing'
	wait_for(rid='player_play', desc='Play')


def step_rename():
	new_title = 'E2E renamed'
	open_more(STATE['recorded'])
	tap(text='Rename')
	field = wait_for(cls='android.widget.EditText')
	tap_node(field)
	clear_field()
	type_text(new_title)
	shot('rename-dialog')
	hide_keyboard()
	tap_in_dialog('Name', 'Save')
	wait_memo(new_title)
	STATE['recorded'] = new_title


def step_rename_by_swipe():
	"""Renamed without opening it, nothing plays."""
	new_title = 'E2E swiped'
	go_home()
	row = wait_memo(STATE['recorded'])
	w, _ = screen_size()
	swipe(w * .85, row.center[1], w * .1, row.center[1], ms=400)
	shot('swipe-rename')
	tap(rid='swipe_rename')
	field = wait_for(cls='android.widget.EditText')
	assert find(rid='player_trim') is None, 'the recording was opened'
	tap_node(field)
	clear_field()
	type_text(new_title)
	hide_keyboard()
	tap_in_dialog('Name', 'Save')
	wait_memo(new_title)
	STATE['recorded'] = new_title


def step_waveform_is_kept():
	"""A new recording is decoded before anybody opens it, opening it then does not decode."""
	def logged(text):
		return sh('logcat -d -s PLAIN_VISUALIZER:D').count(text)

	before = recordings()
	ahead = logged('WAVEFORM PREPARED AHEAD')
	start_recording()
	time.sleep(5)
	tap(text='Done')
	name = wait_new_recording(before)
	deadline = time.time() + 60
	while logged('WAVEFORM PREPARED AHEAD') <= ahead:
		assert time.time() < deadline, 'the waveform was not decoded ahead'
		time.sleep(1)
	# the one before may have been decoded first
	time.sleep(5)
	kept = logged('WAVEFORM WAS DECODED BEFORE')
	expand(title_of(name))
	time.sleep(3)
	shot('waveform-kept')
	assert logged('WAVEFORM WAS DECODED BEFORE') > kept, 'opening it decoded it once more'
	go_home()


def step_favourite():
	open_more(STATE['recorded'])
	tap_lowest('Favourite')
	time.sleep(1)
	open_more(STATE['recorded'])
	wait_for(text='Remove Favourite')
	shot('favourite')
	tap_lowest('Remove Favourite')
	open_more(STATE['recorded'])
	wait_for(text='Favourite')
	tap_lowest('Cancel')


def step_search():
	tap(rid='memos_search')
	type_text('renamed')
	hide_keyboard()
	time.sleep(1)
	titles = memo_titles()
	shot('search')
	assert titles == [STATE['recorded']], f'searching for renamed listed {titles}'
	tap(rid='memos_search')
	clear_field()
	hide_keyboard()
	wait_memo(SEED_TITLE)


def step_share():
	expand(STATE['recorded'])
	tap(rid='card_share')
	time.sleep(3)
	others = {n.package for n in dump()} - {PKG, 'com.android.systemui'}
	assert others, 'no share sheet showed up'
	shot('share-sheet')
	back()
	time.sleep(1)
	go_home()


def step_trim_and_save():
	before = recordings()
	expand(STATE['recorded'])
	tap(rid='player_trim')
	wait_for(text='Edit Recording')
	tap(desc='Play')
	time.sleep(2)
	tap(desc='Pause')
	bar = wait_for(rid='trim_waveform')
	width = bar.x2 - bar.x1
	# the handles sit on the two ends, pull both inwards
	swipe(bar.x1 + width * .02, bar.center[1], bar.x1 + width * .3, bar.center[1], ms=600)
	swipe(bar.x2 - width * .02, bar.center[1], bar.x2 - width * .3, bar.center[1], ms=600)
	shot('trim-selection')
	tap(text='Trim')
	time.sleep(1)
	save = wait_for(text='Save')
	assert save.enabled, 'save stayed disabled after a trim'
	tap_node(save)
	deadline = time.time() + 60
	while time.time() < deadline and find(rid='trim_waveform') is not None:
		time.sleep(1)
	wait_new_recording(before, timeout=30)
	go_home()
	# the export is copied into media store and then has to go, run-as needs a debug build
	deadline = time.time() + 15
	left = None
	while time.time() < deadline:
		out = sh(f'run-as {PKG} ls cache/transformers').strip()
		if 'not debuggable' in out or 'unknown package' in out:
			return
		left = [f for f in out.split() if 'No such file' not in out]
		if not left:
			return
		time.sleep(1)
	raise AssertionError(f'the trim export was left in the cache: {left}')


def step_trim_delete_section_and_cancel():
	expand(STATE['recorded'])
	tap(rid='player_trim')
	wait_for(text='Edit Recording')
	bar = wait_for(rid='trim_waveform')
	width = bar.x2 - bar.x1
	swipe(bar.x1 + width * .02, bar.center[1], bar.x1 + width * .4, bar.center[1], ms=600)
	tap(text='Delete')
	shot('trim-delete-section')
	tap(text='Cancel')
	# the player card's trim button carries the same label, the editor's waveform does not
	wait_for(rid='trim_waveform', gone=True)
	wait_for(rid='record_button')


def delete_alert():
	tap_in_dialog('Delete Recording?', 'Delete')


def step_delete_from_player():
	# the trimmed copy is the newest one that is not the renamed recording
	names = [title_of(n) for n in recordings()]
	victim = next(t for t in names if t not in (STATE['recorded'], SEED_TITLE))
	expand(victim)
	tap(rid='card_delete')
	delete_alert()
	allow_system_dialog(timeout=3)
	wait_memo(victim, gone=True)
	STATE['deleted'] = victim


def step_delete_by_swipe():
	names = [title_of(n) for n in recordings()]
	victim = next(t for t in names if t not in (STATE['recorded'], SEED_TITLE))
	row = wait_memo(victim)
	w, _ = screen_size()
	swipe(w * .85, row.center[1], w * .1, row.center[1], ms=400)
	shot('swipe-actions')
	tap(rid='swipe_delete')
	delete_alert()
	allow_system_dialog(timeout=3)
	wait_memo(victim, gone=True)


def left_behind(kind):
	"""A fresh recording no install owns, each try gets its own so a retry starts clean."""
	title = f'Left {kind} {time.strftime("%H%M%S")}'
	push_recording(title)
	wait_memo(title, timeout=20)
	return title


def step_rename_one_left_behind():
	"""A recording this install did not make, the system asks the user before the change.

	Android 11 and up show a write request, android 10 the dialog of the security exception
	the change ran into.
	"""
	original = left_behind('rename')
	renamed = original + ' kept'
	open_more(original)
	tap_lowest('Rename')
	field = wait_for(cls='android.widget.EditText')
	tap_node(field)
	clear_field()
	type_text(renamed)
	hide_keyboard()
	tap_in_dialog('Name', 'Save')
	shot('system-write-approval')
	assert allow_system_dialog(timeout=10), 'the system never asked to approve the rename'
	wait_memo(renamed, timeout=20)


def step_delete_one_left_behind():
	"""Delete a recording this install did not make, after the system's approval."""
	title = left_behind('delete')
	row = wait_memo(title)
	w, _ = screen_size()
	swipe(w * .85, row.center[1], w * .1, row.center[1], ms=400)
	tap(rid='swipe_delete')
	delete_alert()
	shot('system-trash-approval')
	assert allow_system_dialog(timeout=10), 'the system never asked to approve the delete'
	wait_memo(title, gone=True, timeout=20)


def step_recently_deleted():
	tap(desc='Recently Deleted')
	wait_for(text='Delete All')
	shot('recently-deleted')
	rows = find_all(contains='Expires')
	assert rows, 'the deleted recordings are not listed'

	# recover the first one
	tap_node(rows[0])
	tap_lowest('Recover')
	allow_system_dialog(timeout=3)
	time.sleep(2)

	# purge the next one, if an earlier step left more than one
	if find(contains='Expires') is not None:
		tap(contains='Expires')
		tap_lowest('Delete Permanently')
		allow_system_dialog(timeout=3)
		time.sleep(2)

	# and the rest in one go
	if find(text='Delete All') is not None:
		tap(text='Delete All')
		tap_in_dialog('Delete All Recordings?', 'Delete All')
		allow_system_dialog(timeout=3)
	wait_for(text='No Deleted Recordings', timeout=20)
	tap(text='Back')
	wait_for(rid='record_button')


def open_settings():
	tap(desc='Settings')
	wait_for(text='Appearance')


def settings_back():
	tap(text='Back')
	wait_for(rid='record_button')


def scroll_to(text, tries=6):
	w, h = screen_size()
	for _ in range(tries):
		node = find(text=text)
		if node is not None and node.y2 < h * .92:
			return node
		swipe(w / 2, h * .7, w / 2, h * .35)
	return wait_for(text=text)


def step_settings_appearance():
	open_settings()
	for mode in ('Dark', 'Light', 'Automatic'):
		tap(text=mode)
		time.sleep(1.5)
		node = wait_for(text=mode)
		assert node.selected or find(desc=mode) is None, f'{mode} is not shown as selected'
		shot(f'theme-{mode.lower()}')
	settings_back()


def step_settings_switches():
	open_settings()
	for tag in ('switch_stereo', 'switch_skip_silence', 'switch_pause_on_call'):
		scroll_to('Format')
		node = wait_for(rid=tag)
		before = node.checked
		tap_node(node)
		allow_system_dialog(timeout=2)
		after = wait_for(rid=tag).checked
		assert after != before, f'{tag} did not change'
		tap(rid=tag)
		allow_system_dialog(timeout=2)
		assert wait_for(rid=tag).checked == before, f'{tag} did not change back'
	shot('settings-switches')
	settings_back()


def step_settings_location():
	"""The switch asks for the permission, and the location ends up in the saved file."""
	permission = 'android.permission.ACCESS_COARSE_LOCATION'
	mocked = API >= 33

	def switch(wanted):
		open_settings()
		scroll_to('Format')
		if wait_for(rid='switch_add_location').checked != wanted:
			tap(rid='switch_add_location')
		if wanted:
			allow_system_dialog(timeout=5)
			assert 'granted=true' in sh(f'dumpsys package {PKG} | grep {permission}:'), \
				'the switch did not ask for the location'
		time.sleep(1)
		assert wait_for(rid='switch_add_location').checked == wanted, 'the switch did not change'
		shot('location-' + ('on' if wanted else 'off'))
		settings_back()

	def here():
		if mocked:
			sh('cmd location providers set-test-provider-location fused --location 48.85,2.35')

	if mocked:
		sh('cmd location set-location-enabled true')
		sh('appops set com.android.shell android:mock_location allow')
		sh('cmd location providers add-test-provider fused')
		sh('cmd location providers set-test-provider-enabled fused true')
	try:
		switch(True)
		before = recordings()
		here()
		start_recording()
		for _ in range(3):
			here()
			time.sleep(1)
		tap(text='Done')
		name = wait_new_recording(before)
		path = f'/storage/emulated/0/{RELATIVE.rstrip("/")}/{name}'
		data = subprocess.run(['adb', 'exec-out', 'cat ' + shlex.quote(path)],
		                      capture_output=True, timeout=60).stdout
		at = data.find(b'\xa9xyz')
		print(f'  location in {name}: {data[at + 8:at + 26] if at >= 0 else None}', flush=True)
		# only here the emulator surely has a location to give
		if mocked:
			assert at >= 0 and b'+48.' in data[at:at + 40], 'the file has no location'
	finally:
		go_home()
		switch(False)
		if mocked:
			sh('cmd location providers remove-test-provider fused')


def step_settings_microphone():
	"""Each microphone can be chosen, and one that is not connected still records."""
	def choose(label):
		open_settings()
		scroll_to('Microphone')
		tap(text='Microphone')
		wait_for(text='Cancel')
		tap_lowest(label)
		wait_for(text='Cancel', gone=True)
		wait_for(text=label)
		shot('microphone-' + re.sub(r'\W+', '-', label.lower()))
		settings_back()

	try:
		for label in ('Phone', 'Wired or USB', 'Bluetooth'):
			choose(label)
			before = recordings()
			start_recording()
			time.sleep(3)
			tap(text='Done')
			name = wait_new_recording(before)
			print(f'  {label}: {name}', flush=True)
	finally:
		go_home()
		# automatic is the first of the choices, the appearance has one of that name too
		open_settings()
		scroll_to('Microphone')
		tap(text='Microphone')
		wait_for(text='Cancel')
		tap_lowest('Automatic')
		settings_back()


def step_settings_file_name():
	open_settings()
	tap(text=scroll_to('Recording Name').text)
	field = wait_for(cls='android.widget.EditText')
	tap_node(field)
	clear_field()
	type_text('E2E')
	hide_keyboard()
	tap_in_dialog('Name', 'Save')
	wait_for(text='E2E')
	shot('settings-file-name')
	settings_back()
	before = recordings()
	start_recording()
	time.sleep(3)
	tap(text='Done')
	name = wait_new_recording(before)
	assert name.startswith('E2E'), f'the recording is called {name}'


def step_settings_name_format():
	"""Recordings dated the ISO way, numbered within the day, with the date after or before."""
	def choose(example):
		open_settings()
		scroll_to('Name Format')
		tap(text='Name Format')
		wait_for(text='Cancel')
		shot('name-format-sheet')
		tap_lowest(example)
		wait_for(text='Cancel', gone=True)
		wait_for(text=example)
		settings_back()

	def stamp_first(wanted):
		open_settings()
		scroll_to('Date or Number First')
		if wait_for(rid='switch_stamp_first').checked != wanted:
			tap(rid='switch_stamp_first')
			assert wait_for(rid='switch_stamp_first').checked == wanted, 'the switch did not change'
		settings_back()

	def record():
		before = recordings()
		start_recording()
		time.sleep(3)
		tap(text='Done')
		title = title_of(wait_new_recording(before))
		wait_memo(title)
		print(f'  {title}', flush=True)
		return title

	iso, compact = sh('date +%Y-%m-%d').strip(), sh('date +%Y%m%d').strip()
	try:
		choose(f'{iso}_01')
		first = re.fullmatch(rf'(.+)-{iso}_(\d\d)', record())
		assert first, 'no ISO date in the name'
		second = record()
		assert second == f'{first[1]}-{iso}_{int(first[2]) + 1:02}', f'{second} after {first[0]}'
		stamp_first(True)
		third = record()
		assert third == f'{iso}_{int(first[2]) + 2:02}-{first[1]}', f'{third} after {second}'
		stamp_first(False)
		choose(f'{compact}_01')
		assert re.fullmatch(rf'.+-{compact}_\d\d', record()), 'no compact date in the name'
	finally:
		go_home()
		stamp_first(False)
		# the default shows the time of day, which may turn while the sheet is open
		open_settings()
		scroll_to('Name Format')
		tap(text='Name Format')
		wait_for(text='Cancel')
		time.sleep(2)
		month = sh('date +%b').strip()
		tap_node(max(find_all(contains=f' {month} '), key=lambda n: n.y1))
		settings_back()


def audio_in(relative):
	"""What media store holds under relative, as {display name: (is music, duration in ms)}"""
	where = f"relative_path LIKE '{relative}%'"
	out = sh('content query --uri content://media/external/audio/media '
	         f'--projection _display_name:is_music:duration --where {shlex.quote(where)}')
	found = {}
	for line in out.splitlines():
		m = re.search(r'_display_name=(.*), is_music=(\S*), duration=(\S*)$', line.strip())
		if m:
			found[m.group(1)] = (m.group(2) == '1', int(m.group(3)) if m.group(3).isdigit() else 0)
	return found


def step_settings_folder():
	open_settings()
	scroll_to('Recording Name')
	if API >= 31:
		# from android 12 every recording goes to the recordings folder, there is no choice
		assert find(text='Save In') is None, 'the folder can be chosen on android 12 and up'
		settings_back()
		return
	tap(text=scroll_to('Save In').text)
	# the sheet lists both folders, the row behind it shows the current one too
	tap_lowest('Podcasts')
	time.sleep(1)
	wait_for(text='Podcasts')
	shot('settings-folder')
	settings_back()
	podcasts = 'Podcasts/RecorderApp/'
	before = audio_in(podcasts)
	music_before = recordings()
	try:
		start_recording()
		time.sleep(3)
		tap(text='Done')
		wait_for(text='New Recording', gone=True)
		deadline = time.time() + 20
		new = {}
		while time.time() < deadline and not new:
			new = {k: v for k, v in audio_in(podcasts).items() if k not in before and v[1] > 0}
			time.sleep(1)
		assert new, f'no recording showed up in {podcasts}, music has {sorted(recordings())}'
		name, (is_music, _) = next(iter(new.items()))
		assert not is_music, f'{name} in podcasts still counts as music'
		extra = set(recordings()) - set(music_before)
		assert not extra, f'the recording went to music as well: {extra}'
		# the app still lists it
		wait_memo(title_of(name))
	finally:
		# back to music, the steps after this one count what is there
		go_home()
		open_settings()
		tap(text=scroll_to('Save In').text)
		tap_lowest('Music')
		time.sleep(1)
		settings_back()
		where = f"relative_path LIKE '{podcasts}%'"
		sh('content delete --uri content://media/external/audio/media '
		   f'--where {shlex.quote(where)}')


def set_format(label, quality=None, stereo=None):
	open_settings()
	if quality is not None:
		tap(text=quality)
	if stereo is not None:
		node = wait_for(rid='switch_stereo')
		if node.checked != stereo:
			tap_node(node)
	tap(text=scroll_to('Format').text)
	# the sheet lists every format, the row behind it shows the current one too
	tap_lowest(label)
	time.sleep(1)
	wait_for(text=label)
	settings_back()


FORMATS = [
	('AAC', None, None),
	('Opus', None, None),
	('AMR narrow band', None, None),
	('AMR wide band', None, None),
	('AAC', 'Lossless', True),
	('AAC', 'Compressed', False),
	('AAC', 'Standard', False),
]


def step_every_format():
	problems = []
	for label, quality, stereo in FORMATS:
		what = label + (f', {quality}' if quality else '') + (', stereo' if stereo else '')
		try:
			if label == 'Opus' and API < 30:
				# android 10 has no media recorder encoder for it, it must not be offered
				open_settings()
				tap(text=scroll_to('Format').text)
				wait_for(text='AAC')
				shot('format-sheet-without-opus')
				offered = find(text='Opus') is not None
				tap_lowest('Cancel')
				settings_back()
				assert not offered, 'Opus is offered on android 10'
				print(f'  {what}: not offered on android 10 as expected', flush=True)
				continue
			set_format(label, quality, stereo)
			before = recordings()
			start_recording()
			time.sleep(3)
			tap(text='Done')
			name = wait_new_recording(before)
			print(f'  {what}: {name}', flush=True)
			shot('format-' + re.sub(r'\W+', '-', what.lower()).strip('-'))
		except Exception as e:
			problems.append(f'{what}: {e}')
			check_crash(f'format {what}')
			go_home()
	set_format('AAC', 'Standard', False)
	assert not problems, '; '.join(problems)


def rotate(quarter):
	sh('settings put system accelerometer_rotation 0')
	sh(f'settings put system user_rotation {quarter}')
	time.sleep(4)
	# the activity is recreated, wait for the app to be drawn again
	deadline = time.time() + 15
	while time.time() < deadline and find(package=PKG) is None:
		time.sleep(1)


def step_rotation():
	try:
		before = recordings()
		rotate(1)
		wait_for(rid='record_button')
		shot('landscape-memos')
		open_settings()
		shot('landscape-settings')
		settings_back()
		rotate(0)
		# the recording has to live through the activity being recreated, twice
		start_recording()
		rotate(1)
		shot('landscape-recorder')
		rotate(0)
		wait_for(text='New Recording')
		tap(text='Done')
		wait_for(text='New Recording', gone=True)
		wait_new_recording(before)
	finally:
		rotate(0)
	wait_for(rid='record_button')


def step_system_dark_mode():
	try:
		sh('cmd uimode night yes')
		time.sleep(3)
		wait_for(rid='record_button')
		shot('system-dark')
	finally:
		sh('cmd uimode night no')
		time.sleep(2)
	wait_for(rid='record_button')


def text_contrast(image, node):
	"""How far the darkest and the lightest pixels of a node apart are, 0 to 1."""
	box = image.crop((node.x1, node.y1, node.x2, node.y2)).convert('L')
	low, high = box.getextrema()
	return (high - low) / 255


def step_light_appearance_under_force_dark():
	"""Issue 2 again: MIUI darkens light apps on its own, the light appearance came out as
	white text on a light background. Android's force dark does the same, the app must opt out.
	"""
	from io import BytesIO
	from PIL import Image
	try:
		# force dark is read when a window is made, the app has to start again
		sh('setprop debug.hwui.force_dark true')
		sh(f'am force-stop {PKG}')
		launch()
		wait_for(rid='record_button', timeout=30)
		open_settings()
		tap(text='Light')
		time.sleep(2)
		image = Image.open(BytesIO(subprocess.run(['adb', 'exec-out', 'screencap', '-p'],
		                                          capture_output=True).stdout))
		shot('light-under-force-dark')
		weak = []
		for label in ('Appearance', 'Automatic', 'Dark', 'Format'):
			node = wait_for(text=label)
			contrast = text_contrast(image, node)
			if contrast < .25:
				weak.append(f'{label} {contrast:.2f}')
		assert not weak, f'text hard to read in the light appearance under force dark: {weak}'
		tap(text='Automatic')
		settings_back()
	finally:
		sh('setprop debug.hwui.force_dark false')
		sh(f'am force-stop {PKG}')
		launch()
	wait_for(rid='record_button', timeout=30)


# the shortcut contract, the action and extras are fixed to the release package name
APP_ID = 'io.github.acidefluorhydrique.voicememos'
SHORTCUT_HANDLER = 'com.eva.feature_widget.shortcut.ShortcutHandlerActivity'
SHORTCUT_PICKER = 'com.eva.feature_widget.shortcut.ShortcutConfigActivity'


def run_shortcut(action, token=None):
	"""Fire a shortcut the way an automation app replays it."""
	command = (f'am start -n {PKG}/{SHORTCUT_HANDLER} -a {APP_ID}.action.RUN_SHORTCUT '
	           f'--es {APP_ID}.extra_shortcut_action {action}')
	if token:
		command += f' --es {APP_ID}.extra_shortcut_token {token}'
	sh(command)


def focused_package():
	m = re.search(r'mCurrentFocus=Window\{\S+ \S+ ([\w.]+)/', sh('dumpsys window windows'))
	return m.group(1) if m else ''


def step_shortcut_without_token_is_ignored():
	"""Any app can reach the exported handler, only shortcuts made in the picker may record."""
	home()
	time.sleep(1)
	before = recordings()
	run_shortcut('toggle_record_stop')
	time.sleep(6)
	assert not any(n not in before for n in recordings()), 'a shortcut without a token recorded'
	launch()
	wait_for(rid='record_button', timeout=20)
	assert find(rid='recording_indicator') is None, 'a shortcut without a token started recording'


def step_shortcut_records_from_background():
	"""The picker makes a shortcut, which records and stops with the app in the background."""
	sh(f'am start -a android.intent.action.CREATE_SHORTCUT -n {PKG}/{SHORTCUT_PICKER}')
	wait_for(text='Choose an action', timeout=20)
	shot('shortcut-picker')
	tap(text='Toggle record / stop')
	time.sleep(1)
	prefs = sh(f'run-as {PKG} cat shared_prefs/shortcut_token.xml')
	m = re.search(r'<string name="token">([^<]+)</string>', prefs)
	if not m:
		# the release build is not debuggable, its token cannot be read from outside
		print('  release build, the token cannot be read, checked the picker only', flush=True)
		return
	token = m.group(1)

	home()
	time.sleep(2)
	before = recordings()
	run_shortcut('toggle_record_stop', token)
	time.sleep(2)
	assert focused_package() != PKG, 'running the shortcut brought the app to the screen'
	time.sleep(5)
	run_shortcut('toggle_record_stop', token)
	name = wait_new_recording(before, timeout=30)
	print(f'  recorded from the background: {name}', flush=True)
	launch()
	wait_for(rid='record_button', timeout=20)


def step_pause_on_incoming_call():
	"""With the setting on, a ringing phone pauses the recording."""
	open_settings()
	switch = wait_for(rid='switch_pause_on_call')
	if not switch.checked:
		tap_node(switch)
	settings_back()
	try:
		start_recording()
		time.sleep(2)
		adb('emu', 'gsm', 'call', '5551234')
		time.sleep(4)
		shot('incoming-call')
		wait_for(text='Paused', timeout=20)
	finally:
		adb('emu', 'gsm', 'cancel', '5551234')
		time.sleep(2)
		go_home()
		if find(rid='recording_indicator') is not None:
			tap(rid='record_button')
		open_settings()
		if wait_for(rid='switch_pause_on_call').checked:
			tap(rid='switch_pause_on_call')
		settings_back()


ENGLISH_ON_SCREEN = ('All Recordings', 'Search', 'Appearance', 'Format', 'Stereo Recording',
                     'Skip Silence', 'Recording Name', 'Back')


def step_chinese_interface():
	"""The interface in both Chinese scripts, with no English left in it."""
	if API < 33:
		print('  per app languages need android 13, skipped', flush=True)
		return
	try:
		for locale, title, settings, appearance in (('zh-TW', '所有錄音', '設定', '外觀'),
		                                            ('zh-CN', '所有录音', '设置', '外观')):
			sh(f'cmd locale set-app-locales {PKG} --locales {locale}')
			time.sleep(3)
			launch()
			wait_for(text=title, timeout=20)
			shot(f'home-{locale}')
			tap(desc=settings)
			wait_for(text=appearance)
			shot(f'settings-{locale}')
			english = {t.casefold() for t in ENGLISH_ON_SCREEN}
			left = [n.text for n in dump() if n.package == PKG and n.text.casefold() in english]
			assert not left, f'English left in the {locale} settings: {left}'
			back()
			wait_for(text=title)
	finally:
		sh(f'cmd locale set-app-locales {PKG} --locales en-US')
		time.sleep(3)
		launch()
	wait_for(text='All Recordings', timeout=20)


def step_large_font():
	"""At 130 % text size the controls stay on the screen and reachable."""
	w, h = screen_size()
	try:
		sh('settings put system font_scale 1.3')
		time.sleep(3)
		launch()
		record = wait_for(rid='record_button', timeout=20)
		assert record.y2 <= h and record.x2 <= w, f'the record button is off the screen: {record}'
		wait_for(desc='Settings')
		wait_for(desc='Recently Deleted')
		shot('large-font-memos')
		open_settings()
		scroll_to('Recording Name')
		shot('large-font-settings')
		settings_back()
	finally:
		sh('settings put system font_scale 1.0')
		time.sleep(3)
	wait_for(rid='record_button', timeout=20)


def step_killed_in_background():
	home()
	time.sleep(2)
	sh(f'am kill {PKG}')
	time.sleep(2)
	launch()
	wait_for(rid='record_button', timeout=30)
	wait_memo(STATE['recorded'])


def step_killed_while_recording():
	"""A recording the app dies in, in every format, is there again after the next start."""
	problems = []
	for label in ('AAC', 'AMR narrow band', 'AMR wide band', 'Opus'):
		if label == 'Opus' and API < 30:
			continue
		try:
			set_format(label)
			before = recordings()
			start_recording()
			time.sleep(6)
			home()
			# a crash of the process, no lifecycle callback runs. A release build cannot be
			# killed through run-as, the emulator images give a root shell instead
			pid = sh(f'pidof {PKG}').strip()
			sh(f'su 0 kill -9 {pid}')
			time.sleep(1)
			assert sh(f'pidof {PKG}').strip() != pid, 'the app was not killed'
			launch()
			name = wait_new_recording(before, timeout=40)
			duration = recordings()[name][1]
			print(f'  {label}: {name}, {duration} ms', flush=True)
			assert duration > 3000, f'only {duration} ms of about 6 s came back'
			time.sleep(3)
			assert len(recordings()) == len(before) + 1, 'recovered more than once'
			wait_memo(title_of(name))
		except Exception as e:
			problems.append(f'{label}: {e}')
			go_home()
	set_format('AAC')
	assert not problems, '; '.join(problems)


def step_swiped_away_while_recording():
	"""Swiped from the recent apps, the recording goes on or is saved, it is never lost (issue #30)."""
	before = recordings()
	start_recording()
	time.sleep(5)
	home()
	time.sleep(1)
	# what a swipe in the recent apps does, the emulator's launcher is too slow to swipe in
	# android 10 and 11 call it a stack and list the tasks below it, later a root task
	listing = sh('am stack list')
	stack = None
	for line in listing.splitlines():
		m = re.match(r'\s*(?:Stack|RootTask) id=(\d+)', line)
		if m:
			stack = m.group(1)
		elif f'{PKG}/' in line and 'taskId=' in line:
			break
	else:
		raise AssertionError(f'the task of the app is not listed:\n{listing}')
	sh(f'am stack remove {stack}')
	time.sleep(3)
	assert f'{PKG}/' not in sh('am stack list'), 'the task is still there'
	print(f'  the process {"goes on" if is_running() else "is gone"} after the swipe', flush=True)
	launch()
	wait_for(rid='record_button', timeout=30)
	time.sleep(2)
	if find(rid='recording_indicator') is not None:
		print('  still recording after the swipe', flush=True)
		tap(rid='record_button', desc='Stop')
	name = wait_new_recording(before, timeout=40)
	duration = recordings()[name][1]
	print(f'  {name}, {duration} ms', flush=True)
	assert duration > 2500, f'only {duration} ms of about 6 s came back'
	wait_memo(title_of(name))


def reboot():
	"""Restart android the way the power menu does and wait until it can be used again."""
	global U2
	STATE['reboots'] = STATE.get('reboots', 0) + 1
	# the log does not outlive a restart
	with open(os.path.join(OUT, f'logcat-before-reboot-{STATE["reboots"]}.txt'), 'w') as f:
		f.write(adb('logcat', '-d', timeout=120))
	old = sh('cat /proc/sys/kernel/random/boot_id').strip()
	sh('svc power reboot')
	deadline = time.time() + 240
	while time.time() < deadline:
		time.sleep(3)
		try:
			boot = sh('cat /proc/sys/kernel/random/boot_id', timeout=20).strip()
			if boot and boot != old and sh('getprop sys.boot_completed', timeout=20).strip() == '1':
				break
		except subprocess.TimeoutExpired:
			pass
	else:
		raise AssertionError('android did not come back after the restart')
	time.sleep(10)
	sh('wm dismiss-keyguard')
	ANRS_SEEN[0] = 0
	if U2 is not None:
		U2 = _connect_u2()


def cut_off_recording():
	"""End the app and the media server at once, nothing is left to finish the file."""
	if API > 29:
		reboot()
		return
	# the android 10 emulator does not come back from a restart
	home()
	pids = sh('pidof mediaserver').split() + sh(f'pidof {PKG}').split()
	assert len(pids) >= 2, f'the media server or the app is not running: {pids}'
	sh(f'su 0 kill -9 {" ".join(pids)}')
	time.sleep(8)


def step_long_recording_left_behind():
	"""An hour long recording the app died in is saved after the next start, in fair time."""
	before = recordings()
	start_recording()
	time.sleep(8)
	home()
	sh(f'su 0 kill -9 {sh(f"pidof {PKG}").strip()}')
	time.sleep(2)
	temp = sh(f'su 0 find /data/data/{PKG}/no_backup/temp_recordings -type f').split()
	assert len(temp) == 1, f'expected one unfinished recording, found {temp}'
	# the same few seconds over and over, doubled each time, appended so the file stays the app's
	for _ in range(9):
		sh(f'su 0 cp {temp[0]} /data/local/tmp/part')
		sh(f"su 0 sh -c 'cat /data/local/tmp/part >> {temp[0]}'")
	sh('su 0 rm /data/local/tmp/part')
	size = int(sh(f'su 0 stat -c %s {temp[0]}'))
	started = time.time()
	launch()
	name = wait_new_recording(before, timeout=150)
	took = time.time() - started
	duration = recordings()[name][1]
	print(f'  {name}, {duration / 60000:.0f} min, {size} bytes saved in {took:.0f}s', flush=True)
	# the emulator drops part of what it records, on android 11 more than half
	assert duration > 20 * 60 * 1000, f'only {duration} ms came back'
	wait_memo(title_of(name), timeout=30)


def step_restarted_while_recording():
	"""A phone restarted during a recording, in every format, has it after the next start (issue #30).

	The media server goes down along with the app here, nothing is left to finish the file."""
	problems = []
	for label in ('AAC', 'AMR narrow band', 'AMR wide band', 'Opus'):
		if label == 'Opus' and API < 30:
			continue
		try:
			set_format(label)
			before = recordings()
			start_recording()
			time.sleep(10)
			cut_off_recording()
			launch()
			name = wait_new_recording(before, timeout=60)
			duration = recordings()[name][1]
			print(f'  {label}: {name}, {duration} ms', flush=True)
			assert duration > 4000, f'only {duration} ms of about 10 s came back'
			wait_memo(title_of(name), timeout=30)
		except Exception as e:
			problems.append(f'{label}: {e}')
			print(f'  {label}: {e}', flush=True)
			print(app_log(), flush=True)
			go_home()
	set_format('AAC')
	assert not problems, '; '.join(problems)


def step_deep_links():
	sh(f'am start -W -a android.intent.action.VIEW -d app://voicememos/recordings {PKG}')
	wait_for(rid='record_button')
	audio_id = max(i for i, _ in recordings().values())
	sh(f'am start -W -a android.intent.action.VIEW -d app://voicememos/player/{audio_id} {PKG}')
	wait_for(rid='player_play', timeout=20)
	shot('deep-link-player')
	sh(f'am start -W -a android.intent.action.VIEW -d app://voicememos/player/999999 {PKG}')
	wait_for(rid='record_button')
	sh(f'am start -W -a android.intent.action.VIEW -d app://voicememos {PKG}')
	wait_for(rid='record_button')


def step_notification_permission():
	if API < 33:
		print('  android 12 and below have no notification permission', flush=True)
		return
	perm = 'android.permission.POST_NOTIFICATIONS'
	# the install grants everything, an app that never asked showed no recording notification
	sh(f'pm revoke {PKG} {perm}')
	sh(f'pm clear-permission-flags {PKG} {perm} user-set user-fixed')
	time.sleep(1)
	launch()
	before = recordings()
	tap(rid='record_button', timeout=30)
	shot('notification-permission')
	assert allow_system_dialog(timeout=15), 'the notification permission was never asked for'
	# the recording went on while the question was up
	wait_for(text='New Recording', timeout=20)
	wait_for(desc='Pause', timeout=20)
	granted = sh(f'dumpsys package {PKG}')
	assert re.search(perm.replace('.', r'\.') + r': granted=true', granted), \
		'the notification permission is still not granted'
	time.sleep(2)
	tap(text='Done')
	wait_for(text='New Recording', gone=True)
	wait_new_recording(before)


def step_microphone_refused():
	try:
		refuse_microphone()
	finally:
		# refused for good by a failed try, no step after this one could record
		allow_microphone()


def allow_microphone():
	"""The grant alone leaves the app op refused that android 10 keeps for the uid next to the
	permission, a recording then does not start."""
	sh(f'pm grant {PKG} android.permission.RECORD_AUDIO')
	sh(f'appops set --uid {PKG} RECORD_AUDIO allow')


def refuse_microphone():
	sh(f'pm revoke {PKG} android.permission.RECORD_AUDIO')
	# refused twice it counts as don't ask again from android 11, a retry could not ask at all
	sh(f'pm clear-permission-flags {PKG} android.permission.RECORD_AUDIO user-set user-fixed')
	time.sleep(1)
	launch()
	tap(rid='record_button', timeout=30)
	shot('microphone-permission')
	assert deny_system_dialog(), 'the microphone permission was never asked for'
	time.sleep(2)
	wait_for(rid='record_button')
	assert find(text='New Recording') is None, 'the recorder opened without a microphone'
	# allowed the second time round
	tap(rid='record_button')
	if allow_system_dialog():
		tap(rid='record_button')
	wait_for(text='New Recording', timeout=20)
	# the permission screen just closed, a tap at once can go nowhere while the window gets
	# its focus back, so give it a moment and tap again if the question did not come
	time.sleep(2)
	for _ in range(3):
		tap(text='Cancel')
		try:
			wait_for(text='Discard Recording?', timeout=6)
			break
		except AssertionError:
			shot('cancel-without-question')
	tap_in_dialog('Discard Recording?', 'Discard')


def step_microphone_refused_for_good():
	"""Android does not ask again, the record button says so and leads to the settings."""
	permission = 'android.permission.RECORD_AUDIO'
	before = recordings()
	try:
		sh(f'pm revoke {PKG} {permission}')
		# android 10 and 11 have no command for the flags, so it is refused by hand everywhere
		sh(f'pm clear-permission-flags {PKG} {permission} user-set user-fixed')
		time.sleep(1)
		launch()
		refusals = 0
		while True:
			tap(rid='record_button', timeout=30)
			if not deny_system_dialog(timeout=5, for_good=True):
				break
			refusals += 1
			assert refusals < 4, 'android never stops asking for the microphone'
			time.sleep(1.5)
			assert find(text='Microphone Access') is None, 'the message came although android asked'
		assert refusals, 'android did not ask at all'
		print(f'  refused for good after {refusals} refusals', flush=True)
		wait_for(text='Microphone Access')
		shot('microphone-blocked')
		tap_in_dialog('Microphone Access', 'Cancel')
		wait_for(text='Microphone Access', gone=True)
		tap(rid='record_button')
		tap_in_dialog('Microphone Access', 'Open Settings')
		wait_for(package='com.android.settings', text='Permissions')
		shot('microphone-blocked-settings')
		if API == 29:
			# allowed by hand, the settings also give back the app op a command leaves refused
			tap(text='Permissions', package='com.android.settings')
			tap(text='Microphone')
			tap(rid='allow_radio_button')
			shot('microphone-allowed-settings')
		else:
			sh(f'pm clear-permission-flags {PKG} {permission} user-set user-fixed')
			sh(f'pm grant {PKG} {permission}')
	except Exception:
		allow_microphone()
		raise
	# allowed there, the first tap back in the app records
	launch()
	wait_for(rid='record_button', timeout=20)
	start_recording()
	time.sleep(3)
	tap(text='Done')
	wait_new_recording(before)


def step_media_access_refused():
	media = (['android.permission.READ_MEDIA_AUDIO'] if API >= 33 else
	         # one group below android 13, revoking only read leaves the group granted
	         ['android.permission.READ_EXTERNAL_STORAGE', 'android.permission.WRITE_EXTERNAL_STORAGE'])
	for permission in media:
		sh(f'pm revoke {PKG} {permission}')
	time.sleep(1)
	launch()
	wait_for(text='Allow Access', timeout=30)
	shot('media-permission-box')
	tap(text='Allow Access')
	assert allow_system_dialog(), 'the audio permission was never asked for'
	wait_memo(STATE['recorded'], timeout=20)


STEPS = [
	step_start,
	step_record_pause_resume_save,
	step_record_discard,
	step_record_in_background,
	step_notification_permission,
	step_notification_buttons,
	step_play_seek_speed,
	step_rename,
	step_rename_by_swipe,
	step_waveform_is_kept,
	step_favourite,
	step_search,
	step_share,
	step_trim_and_save,
	step_trim_delete_section_and_cancel,
	step_delete_from_player,
	step_delete_by_swipe,
	step_rename_one_left_behind,
	step_delete_one_left_behind,
	step_recently_deleted,
	step_settings_appearance,
	step_settings_switches,
	step_settings_location,
	step_settings_microphone,
	step_settings_file_name,
	step_settings_name_format,
	step_settings_folder,
	step_every_format,
	step_rotation,
	step_system_dark_mode,
	step_light_appearance_under_force_dark,
	step_shortcut_without_token_is_ignored,
	step_shortcut_records_from_background,
	step_pause_on_incoming_call,
	step_chinese_interface,
	step_large_font,
	step_killed_in_background,
	step_killed_while_recording,
	step_swiped_away_while_recording,
	step_long_recording_left_behind,
	step_deep_links,
	step_microphone_refused,
	step_microphone_refused_for_good,
	step_media_access_refused,
	# last, the emulator starts anew in it
	step_restarted_while_recording,
]

# the steps after these need what they made, a failure there skips the dependants
NEEDS = {
	'recorded': {'step_play_seek_speed', 'step_rename', 'step_rename_by_swipe', 'step_favourite', 'step_search',
	             'step_share', 'step_trim_and_save', 'step_trim_delete_section_and_cancel',
	             'step_delete_from_player', 'step_delete_by_swipe', 'step_killed_in_background',
	             'step_deep_links', 'step_media_access_refused'},
}

# ---------------------------------------------------------------------------------------------
# running


def shot(name):
	STATE['shots'] += 1
	path = os.path.join(OUT, f'{STATE["shots"]:03d}-{name}.png')
	with open(path, 'wb') as f:
		f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True).stdout)


def describe(nodes):
	"""The labelled nodes on screen, one line each, for the log of a failed step."""
	lines = ['  on screen:']
	for n in nodes:
		if n.text or n.desc or (n.rid and not n.rid.startswith('android:')):
			pkg = '' if n.package == PKG else f' [{n.package}]'
			lines.append(f'    w{n.window} {n.cls.split(".")[-1]} text={n.text!r} desc={n.desc!r} '
			             f'id={n.rid!r} at {n.center}{pkg}')
	return '\n'.join(lines[:80])


NOISY_TAGS = re.compile(r'\s(StrictMode|MessageQueue|Codec2Client|CCodec\w*|FMQ|ion|EGL_emulation|'
                        r'ReflectedParamUpdater|chatty|OpenGLRenderer|System\.err)\s*:')
APP_TAG = re.compile(r'\s[VDIWEF] ([A-Z][A-Z0-9_]+)\s*:')


def app_log(lines=80):
	"""What the app said while the step failed: its own log lines at every level, the
	upper case tags it uses, and anyone's warnings and errors in its process."""
	pid = sh(f'pidof {PKG}').strip().split()
	if not pid:
		return '  app log: the app is not running'
	out = []
	for line in adb('logcat', '-d', '-t', '3000', f'--pid={pid[0]}').splitlines():
		if NOISY_TAGS.search(line) or 'Accessing hidden' in line or '\tat ' in line:
			continue
		m = re.match(r'^\S+ \S+\s+\d+\s+\d+ ([VDIWEF]) ', line)
		if APP_TAG.search(line) or (m and m.group(1) in 'WEF'):
			out.append(line)
	return '  app log:\n' + '\n'.join('    ' + l for l in out[-lines:])


ANRS_SEEN = [0]


def check_crash(where):
	# the system shows no dialogs, a hang of the app is only in its log
	anrs = [l for l in adb('logcat', '-d', '-b', 'system,main', '-s', 'ActivityManager:E').splitlines()
	        if f'ANR in {PKG}' in l]
	if len(anrs) > ANRS_SEEN[0]:
		ANRS_SEEN[0] = len(anrs)
		raise AssertionError(f'the app stopped responding after {where}: {anrs[-1].strip()}')
	crash = adb('logcat', '-d', '-b', 'crash')
	# a native crash has no Process line, its dump names the process between arrows
	native = f'>>> {PKG} <<<'
	if f'Process: {PKG}' in crash or native in crash:
		with open(os.path.join(OUT, f'crash-{STATE["shots"]:03d}.txt'), 'w') as f:
			f.write(f'after {where}\n\n{crash}')
		adb('logcat', '-b', 'crash', '-c')
		lines = crash.splitlines()
		start = next((i for i, l in enumerate(lines) if f'Process: {PKG}' in l or native in l), 0)
		raise AssertionError('crashed:\n' + '\n'.join(lines[max(0, start - 1):start + 12]))
	nodes = dump()
	name = foreign_dialog(nodes)
	if name is not None and name.startswith(APP_LABEL[0]):
		close = find(nodes, text='Close app') or find(nodes, text='OK')
		tap_node(close) if close is not None else back()
		raise AssertionError(f'the system said {name} is not responding or keeps stopping')
	dismiss_foreign_dialogs(nodes)


def seed_recording():
	"""A second of tone in the app folder, made by the shell, so not owned by the app."""
	# what the previous APK left, media store keeps the rows of an uninstalled app's files
	# and android 10 then refuses those names to the next install
	where = f"relative_path LIKE '{RELATIVE}%'"
	sh('content delete --uri content://media/external/audio/media '
	   f'--where {shlex.quote(where)}')
	sh(f'rm -rf {FOLDER}')
	sh(f'mkdir -p {FOLDER}')
	push_recording(SEED_TITLE)


def push_recording(title):
	"""A second of tone named title in the app folder, made by the shell, so no install owns it."""
	with tempfile.TemporaryDirectory() as tmp:
		path = os.path.join(tmp, 'seed.wav')
		with wave.open(path, 'wb') as w:
			w.setnchannels(1)
			w.setsampwidth(2)
			w.setframerate(16000)
			w.writeframes(b''.join(struct.pack('<h', int(8000 * math.sin(2 * math.pi * 440 * i / 16000)))
			                       for i in range(16000)))
		adb('push', path, f'{FOLDER}/{title}.wav', check=True)
	# android 10 still takes the scanner broadcast, later versions scan the volume on request
	sh(f'am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE '
	   f'-d {shlex.quote("file://" + FOLDER + "/" + title.replace(" ", "%20") + ".wav")}')
	sh('content call --method scan_volume --uri content://media --arg external_primary')
	deadline = time.time() + 20
	while time.time() < deadline:
		if any(title_of(n) == title for n in recordings()):
			return
		time.sleep(1)
	raise RuntimeError(f'media store never picked up {title!r}')


def run_apk(apk):
	global PKG, OUT
	label = os.path.splitext(os.path.basename(apk))[0]
	PKG = package_of(apk)
	APP_LABEL[0] = label_of(apk)
	OUT = os.path.join(OUT_ROOT, label)
	os.makedirs(OUT, exist_ok=True)
	STATE.clear()
	STATE.update(shots=0)
	print(f'::group::{label} ({PKG}) on API {API}', flush=True)

	adb('uninstall', PKG)
	seed_recording()
	adb('install', '-r', '-g', apk, check=True, timeout=300)
	adb('logcat', '-b', 'all', '-c')
	ANRS_SEEN[0] = 0

	results = []
	for step in STEPS:
		name = step.__name__
		missing = [k for k, users in NEEDS.items() if name in users and k not in STATE]
		if missing:
			results.append((name, 'skipped', f'needs {", ".join(missing)} from an earlier step', 0))
			print(f'- {name}: skipped', flush=True)
			continue
		started = time.time()
		first_failure = None
		# the device clock, to find the step in logcat
		print(f'▶ {name} at {sh("date +%H:%M:%S").strip()}', flush=True)
		# one more try for what the emulator gets wrong now and then, never for a crash
		for attempt in (1, 2):
			try:
				step()
				check_crash(name)
				shot(name.removeprefix('step_'))
				if first_failure is None:
					results.append((name, 'passed', '', time.time() - started))
					print(f'✓ {name} ({time.time() - started:.0f}s)', flush=True)
				else:
					results.append((name, 'flaky', f'passed on the second try, the first: {first_failure}',
					                time.time() - started))
					print(f'⚠ {name}: passed on the second try ({time.time() - started:.0f}s)', flush=True)
				break
			except Exception as e:
				message = str(e) or type(e).__name__
				if not isinstance(e, AssertionError):
					message = traceback.format_exc(limit=3)
				crashed = False
				try:
					check_crash(name)
				except AssertionError as crash:
					message = f'{message}\n{crash}'
					crashed = True
				shot(name.removeprefix('step_') + '-failed')
				nodes = dump()
				with open(os.path.join(OUT, f'{STATE["shots"]:03d}-{name}-failed-ui.xml'), 'w') as f:
					f.write(LAST_XML[0])
				print(describe(nodes), flush=True)
				print(app_log(), flush=True)
				try:
					go_home()
				except Exception as recover:
					print(f'  could not recover: {recover}', flush=True)
				if attempt == 1 and not crashed:
					first_failure = message
					print(f'  {name} failed, trying once more: {message}', flush=True)
					continue
				results.append((name, 'failed', message, time.time() - started))
				print(f'✗ {name}: {message}', flush=True)
				break

	with open(os.path.join(OUT, 'logcat.txt'), 'w') as f:
		f.write(adb('logcat', '-d', timeout=120))
	adb('uninstall', PKG)
	print('::endgroup::', flush=True)
	return label, results


def summarize(all_results):
	lines = [f'### Emulator test on API {API}', '']
	for label, results in all_results:
		passed = sum(1 for r in results if r[1] == 'passed')
		lines += [f'**{label}**: {passed} of {len(results)} steps passed', '',
		          '| step | result | time | detail |', '| --- | --- | --- | --- |']
		for name, result, detail, seconds in results:
			icon = {'passed': '✅', 'flaky': '⚠️', 'failed': '❌', 'skipped': '⏭️'}[result]
			detail = detail.replace('|', '\\|').replace('\n', '<br>')[:600]
			lines.append(f'| {name.removeprefix("step_")} | {icon} | {seconds:.0f}s | {detail} |')
		lines.append('')
	text = '\n'.join(lines)
	with open(os.path.join(OUT_ROOT, 'summary.md'), 'w') as f:
		f.write(text)
	if os.environ.get('GITHUB_STEP_SUMMARY'):
		with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as f:
			f.write(text + '\n')
	print(text, flush=True)


STEPS = [step_start, step_record_pause_resume_save]


STATE = {}
PKG = OUT = ''

if __name__ == '__main__':
	os.makedirs(OUT_ROOT, exist_ok=True)
	apks = sorted(os.path.join(APK_DIR, f) for f in os.listdir(APK_DIR) if f.endswith('.apk'))
	if not apks:
		sys.exit(f'no APK in {APK_DIR}')
	print(f'emulator API level {API}, recordings in {RELATIVE}', flush=True)
	# keep the screen on and unlocked for the whole run
	sh('svc power stayon true')
	sh('wm dismiss-keyguard')
	# no not responding or keeps stopping dialogs at all. Without a GPU the emulator's System UI
	# and launcher hang over and over, their dialogs popped up under the test's taps. The app's
	# own crashes and hangs are read from the log, see check_crash
	sh('settings put global hide_error_dialogs 1')
	# with gesture navigation a drag that starts near the edge is taken as back
	sh('cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton')
	# that restarts System UI, which the emulator then often reports as not responding, let it
	# settle and clear those dialogs before the first step
	time.sleep(8)
	APP_LABEL[0] = '\0'
	deadline = time.time() + 20
	while time.time() < deadline:
		if not dismiss_foreign_dialogs(dump()):
			break
	all_results = []
	for n in range(4):
		OUT_ROOT = f'{sys.argv[2]}/{n}'
		os.makedirs(OUT_ROOT)
		_, results = run_apk(apks[0])
		all_results.append((f'round {n}', results))
		bad = [r for r in results if r[1] != 'passed']
		print('PROBE', 'ok' if not bad else 'CRASH' if any('crashed' in r[2] for r in bad) else 'other',
		      ' '.join(f'{r[3]:.0f}s' for r in results), flush=True)
	summarize(all_results)
	failed = any(r[1] == 'failed' for _, results in all_results for r in results)
	sys.exit(1 if failed else 0)
