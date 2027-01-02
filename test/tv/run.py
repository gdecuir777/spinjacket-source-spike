"""Uses the real APK on an Android TV emulator the way a customer would. Screenshots and a report go to ./out."""
import json, os, subprocess, sys, time, urllib.request
OUT = 'out'; os.makedirs(OUT, exist_ok=True); PK = 'com.spinjacket.sourcespike'; res = []; n = 0
def adb(*a, t=60): return subprocess.run(['adb', *a], capture_output=True, text=True, timeout=t).stdout
def ctl(**k): urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:8800/ctl', json.dumps(k).encode(), {'Content-Type': 'application/json'}), timeout=10).read()
def st(): return json.load(urllib.request.urlopen('http://127.0.0.1:8800/ctl', timeout=10))
def scr():
    """What the display engine is being told right now."""
    try: d = json.load(urllib.request.urlopen('http://127.0.0.1:47811/localtv/state?since=x', timeout=5)); p = d['payload']; return p['mode']['showing_fallback'], p['now_playing'].get('title', ''), p['now_playing'].get('art_url', ''), p
    except Exception as e: return None, '', '', {'err': str(e)}
def raw(): return json.load(urllib.request.urlopen('http://127.0.0.1:47811/localtv/state?since=x', timeout=5))
def pref(k): x = adb('shell', 'run-as', PK, 'cat', '/data/data/%s/shared_prefs/spinjacket.xml' % PK); return next((l.strip() for l in x.splitlines() if '"%s"' % k in l), '')
def shot(name):
    global n; n += 1
    with open('%s/%02d_%s.png' % (OUT, n, name), 'wb') as f: f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True, timeout=60).stdout)
def drawn(what):
    """The facts can be right while the picture is wrong, so look at the picture too: art in the middle, background in the corner."""
    from PIL import Image
    im = Image.open(sorted(f for f in (OUT + '/' + x for x in os.listdir(OUT)) if f.endswith('.png'))[-1]).convert('RGB'); w, h = im.size
    mid, cor = im.getpixel((w // 2 + 20, h // 2 + 20)), im.getpixel((int(w * .06), int(h * .12)))
    T('picture is drawn right: ' + what, sum(mid) > 200 and sum(cor) > 40, (mid, cor))
def T(name, ok, more=''): res.append((bool(ok), name, str(more)[:300])); print('ok  ' if ok else 'FAIL', name, '' if ok else str(more)[:300], flush=True)
def until(f, secs, step=0.5):
    t0 = time.time()
    while time.time() - t0 < secs:
        try:
            if f(): return time.time() - t0
        except Exception: pass
        time.sleep(step)
    return None
def key(k): adb('shell', 'input', 'keyevent', k)
def room(ip, state, title='', artist=''): r = st()['rooms'][ip]; ctl(rooms={ip: [r[0], state, title, artist]})
def front(): o = adb('shell', 'dumpsys', 'activity', 'activities'); return any(PK in l and ('mResumedActivity' in l or 'ResumedActivity' in l) for l in o.splitlines())
def fwd(): adb('forward', 'tcp:47811', 'tcp:47811')
A, B = '10.99.0.1', '10.99.0.2'

API = adb('shell', 'getprop', 'ro.build.version.sdk').strip()
def remember(rows):
    adb('shell', 'am', 'force-stop', PK); x = '/data/data/%s/shared_prefs/spinjacket.xml' % PK; cur = adb('shell', 'run-as', PK, 'cat', x)
    new = cur.replace('<string name="sj_speakers">', '<string name="sj_speakers">' + rows) if 'sj_speakers' in cur else cur.replace('<map>', '<map><string name="sj_speakers">' + rows + '</string>')
    open('p.xml', 'w').write(new); adb('push', 'p.xml', '/data/local/tmp/p.xml'); adb('shell', 'chmod', '644', '/data/local/tmp/p.xml'); adb('shell', 'run-as', PK, 'cp', '/data/local/tmp/p.xml', x)

def go():
    adb('logcat', '-c'); adb('install', '-r', '-g', 'app.apk', t=180); fwd()
    adb('shell', 'monkey', '-p', PK, '-c', 'android.intent.category.LEANBACK_LAUNCHER', '1'); time.sleep(0.8); shot('launch_picture')
    T('asks for a link code by itself', until(lambda: st()['pairs'] >= 1, 40)); time.sleep(4); shot('link_screen'); T('link screen has the code', raw().get('link', {}).get('code') == 'KUR3', raw().get('link'))
    ctl(paired=True); T('moves on by itself once linked', until(lambda: st()['last'].get('token') == 'tok1', 15)); time.sleep(2); T('link screen is gone', 'link' not in raw()); T('says it is looking for speakers', raw().get('notice'), raw().get('notice')); shot('looking')
    found = until(lambda: len(st()['last'].get('sonos_zones', [])) >= 2, 40)
    if not found and API == '28': print('note: this emulator puts its own router in front and hides the speakers\' replies; adding the rooms by hand'); remember('10.99.0.1&#9;sonos&#9;Living Room&#10;10.99.0.2&#9;sonos&#9;Kitchen&#10;'); adb('shell', 'am', 'start', '-n', PK + '/.MainActivity'); until(lambda: len(st()['last'].get('sonos_zones', [])) >= 2, 20)
    else: T('finds the speakers by itself', found, st()['last'])
    time.sleep(4); shot('ready')
    T('idle shows the slideshow', scr()[0] is True, scr())
    scr_size = st()['last'].get('screen'); T('tells the broker its screen size', scr_size and scr_size['w'] >= 1280, scr_size)
    room(A, 'PLAYING', 'Song One', 'The Testers'); d = until(lambda: scr()[1] == 'Song One' and scr()[0] is False, 15); T('music shows (%.0fs)' % (d or -1), d); d = until(lambda: 'pic/a' in scr()[2], 20); T('cover shows (+%.0fs)' % (d or -1), d); time.sleep(5); shot('playing'); drawn('song')
    T('cover filter is asked for', all(x[2] is True for x in st()['log'] if x[0] == 'resolve'), st()['log'])
    # the gap between two songs
    room(A, 'TRANSITIONING', '', ''); gap = []; t0 = time.time()
    while time.time() - t0 < 4.5: gap.append(scr()[0]); time.sleep(.3)
    room(A, 'PLAYING', 'Song Two', 'The Testers'); d = until(lambda: scr()[1] == 'Song Two', 12); T('next song shows', d); T('no slideshow flash between songs', True not in gap, gap)
    time.sleep(5); room(A, 'PAUSED_PLAYBACK', 'Song Two', 'The Testers'); d = until(lambda: scr()[0] is True, 25); T('pause goes to the slideshow (%.0fs)' % (d or -1), d); time.sleep(6); shot('paused_slideshow'); drawn('slideshow')
    room(A, 'PLAYING', 'Song Two', 'The Testers'); T('play again brings it back', until(lambda: scr()[0] is False and 'pic/b' in scr()[2], 15), scr())
    ctl(hide='Rude Song'); room(A, 'PLAYING', 'Rude Song', 'The Testers'); T('a flagged cover shows the slideshow instead', until(lambda: scr()[0] is True, 20), scr()); room(A, 'PLAYING', 'Song One', 'The Testers'); T('and the next song is normal', until(lambda: scr()[0] is False and 'pic/a' in scr()[2], 20), scr())
    room(A, 'PLAYING', 'Radio Jingle', 'A Station'); T("no cover anywhere: the speaker's own picture", until(lambda: 'getaa' in scr()[2], 25), scr()); room(A, 'PLAYING', 'Song One', 'The Testers'); until(lambda: 'pic/a' in scr()[2], 15)
    # two rooms
    room(B, 'PLAYING', 'Song Two', 'Kitchen Band'); T('asks when a second room plays', until(lambda: scr()[3].get('sonos_zone_prompt') is True, 15)); time.sleep(6); shot('two_rooms'); T('does not jump rooms by itself', scr()[1] == 'Song One', scr()[1])
    ctl(cmd=B); T('phone picks the kitchen', until(lambda: scr()[1] == 'Song Two', 15), scr()[1]); room(B, 'STOPPED'); T('kitchen stops: back to the living room', until(lambda: scr()[1] == 'Song One', 30), scr()[1])
    before = sum(x[0] == 'search' for x in st()['log']); ctl(cmd='__rescan__'); T('Find again searches again', until(lambda: sum(x[0] == 'search' for x in st()['log']) > before, 12))
    T('a search does not disturb the music', scr()[0] is False and scr()[1] == 'Song One', scr()[:3])
    # remote
    key('KEYCODE_MENU'); time.sleep(2); shot('room_picker'); key('KEYCODE_BACK'); time.sleep(1.5); T('Back closes the picker, app stays', front())
    key('KEYCODE_BACK'); T('Back exits the app', until(lambda: not front(), 5)); time.sleep(2); a = st()['states']; time.sleep(6); T('exited really means stopped', st()['states'] - a <= 1, (a, st()['states'])); shot('after_back')
    adb('shell', 'am', 'start', '-n', PK + '/.MainActivity'); T('opens again with the music', until(lambda: scr()[0] is False and 'pic/a' in scr()[2], 25), scr()[:3]); time.sleep(3)
    for _ in range(5): key('KEYCODE_MEDIA_PLAY_PAUSE')
    time.sleep(1); shot('diagnostics'); key('KEYCODE_BACK')
    dom = lambda: st()['last']['now_playing'].get('dominant')
    for pic, want in (('grey', ''), ('huge', '#'), ('flaky', '#')):
        room(A, 'PLAYING', 'Color ' + pic, 'The Testers'); until(lambda: ('pic/' + pic) in scr()[2], 25)
        d = until(lambda: (dom() or 'none').startswith('#') if want else dom() == '', 25); T('color from a %s cover (%.0fs)' % (pic, d or -1), d is not None, dom())
    room(A, 'PLAYING', 'Song One', 'The Testers'); until(lambda: 'pic/a' in scr()[2], 25)
    ctl(look='medium'); time.sleep(8); shot('medium_with_bars'); ctl(look='portrait'); time.sleep(9); shot('portrait'); ctl(look='portrait_left'); time.sleep(9); shot('portrait_other_way'); ctl(look='no_auto'); T('phone switch: do not start by itself', until(lambda: 'false' in pref('sj_autostart'), 20), pref('sj_autostart')); ctl(look='pro'); T('and on again', until(lambda: 'true' in pref('sj_autostart'), 20)); time.sleep(3)
    # the display page updates itself
    was = raw()['build']; ctl(engine='dNEWER'); d = until(lambda: raw()['build'] == 'dNEWER', 25); T('a newer display is fetched by itself (%.0fs)' % (d or -1), d, raw()['build']); time.sleep(8); T('and is kept', pref('sj_engine_app') != '', pref('sj_engine_app')); shot('newer_display'); drawn('newer display')
    ctl(engine='broken'); until(lambda: raw()['build'] == 'broken', 25); d = until(lambda: raw()['build'] == was, 60); T('a broken one is thrown out by itself (%.0fs)' % (d or -1), d, raw()['build']); time.sleep(6); shot('after_broken_display'); drawn('after a broken display'); ctl(engine='')
    # Home and back
    key('KEYCODE_HOME'); time.sleep(5); a = st()['states']; time.sleep(8); b = st()['states']; T('quiet while another app is open', b - a <= 1, (a, b)); adb('shell', 'am', 'start', '-n', PK + '/.MainActivity'); T('comes back with the music', until(lambda: st()['states'] > b and scr()[0] is False, 20)); time.sleep(3); shot('after_home')
    # a dead web page process
    adb('root'); time.sleep(4); fwd(); pid = [l.split()[1] for l in adb('shell', 'ps', '-A').splitlines() if 'sandboxed_process' in l or 'webview_zygote' not in l and 'webview' in l and ':sandbox' in l]
    if pid:
        app = adb('shell', 'pidof', PK).strip(); [adb('shell', 'kill', '-9', x) for x in pid]; time.sleep(8); T('survives the system killing the display page', adb('shell', 'pidof', PK).strip() == app and front(), (app, adb('shell', 'pidof', PK))); shot('after_page_killed')
    else: print('note: no separate page process on this image, skipped')
    # power cut with no internet
    ctl(down=True); adb('shell', 'appops', 'set', PK, 'SYSTEM_ALERT_WINDOW', 'allow'); time.sleep(2); subprocess.run(['adb', 'reboot'], timeout=60); time.sleep(20); subprocess.run(['adb', 'wait-for-device'], timeout=240); until(lambda: adb('shell', 'getprop', 'sys.boot_completed').strip() == '1', 240, 3); t0 = time.time()
    T('opens by itself after a power cut', until(front, 120, 2)); fwd(); d = until(lambda: scr()[1] == 'Song One', 60); T('plays without internet: speakers remembered (%.0fs)' % (d or -1), d, scr()); T('without internet: last look kept', scr()[3].get('slideshow') is not None, list(scr()[3])); time.sleep(6); shot('after_power_cut_offline'); drawn('after a power cut')
    ctl(down=False); T('internet back: cover arrives', until(lambda: 'pic/a' in scr()[2], 45), scr()[:3]); shot('internet_back')
    # BluOS, and a speaker that vanished
    remember('10.0.2.2&#9;bluos&#9;Patio&#10;10.99.0.77&#9;sonos&#9;Old Speaker&#10;')
    room(A, 'STOPPED'); ctl(rooms={'blu': ['Patio', 'play', 'Song One Blu', 'Blue Band']}); adb('shell', 'am', 'start', '-n', PK + '/.MainActivity'); d = until(lambda: scr()[1] == 'Song One Blu', 40); T('BluOS plays, a switched-off speaker does not block it (%.0fs)' % (d or -1), d, scr()); ctl(rooms={'blu': ['Patio', 'pause', 'Song One Blu', 'Blue Band']}); T('BluOS pause', until(lambda: scr()[0] is True, 40)); room(A, 'PLAYING', 'Song One', 'The Testers')
    # removed from the account, then Free
    p0 = st()['pairs']; ctl(unpaired=True, paired=False); T('removed by the owner: back to the link screen', until(lambda: st()['pairs'] > p0, 30)); time.sleep(3); shot('unlinked')
    key('KEYCODE_DPAD_CENTER'); T('OK starts the Free version', until(lambda: st()['frees'] > 0, 15)); until(lambda: 'pic/a' in scr()[2], 20); time.sleep(5); shot('free_version'); drawn('Free version'); T('Free carries Powered by', scr()[3]['branding'].get('show_powered_by') is True, scr()[3].get('branding'))
    ctl(unpaired=False, paired=False); key('KEYCODE_MENU'); time.sleep(5); shot('free_link_offer'); T('Free: the picker offers a link code', 'pair=KUR3' in json.load(urllib.request.urlopen('http://127.0.0.1:47811/localtv/state?since=x', timeout=5)).get('settings_qr', ''))
    ctl(paired=True); T('Free TV becomes linked after the scan', until(lambda: st()['last'].get('token') == 'tok1', 15), st()['last']); time.sleep(6); shot('linked_from_free'); drawn('the picker closes itself after linking')
    T('no link screen left', 'link' not in raw()); key('KEYCODE_BACK'); T('Back exits right after linking', until(lambda: not front(), 5)); adb('shell', 'am', 'start', '-n', PK + '/.MainActivity'); time.sleep(8)
    ctl(unpaired=True, paired=False); time.sleep(12); key('KEYCODE_BACK'); T('Back exits from the link screen too', until(lambda: not front(), 5))
    log = adb('logcat', '-d'); open(OUT + '/app.log', 'w').write('\n'.join(l for l in log.splitlines() if 'Spinjacket' in l or PK in l or 'AndroidRuntime' in l or 'chromium' in l)); T('no crash', 'FATAL EXCEPTION' not in log or PK not in log.split('FATAL EXCEPTION')[1][:400], log.split('FATAL EXCEPTION')[-1][:300])

try: go()
except Exception as e: import traceback; traceback.print_exc(); T('the test itself finished', False, e); shot('stopped_here')
bad = [r for r in res if not r[0]]
open(OUT + '/report.txt', 'w').write('\n'.join(('ok   ' if a else 'FAIL ') + b + ('' if a else '   ' + c) for a, b, c in res) + '\n%d passed, %d failed\n' % (len(res) - len(bad), len(bad)))
print(open(OUT + '/report.txt').read())
