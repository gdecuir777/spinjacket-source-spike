"""Pretend broker, two pretend Sonos rooms and one pretend BluOS player, for the Android TV emulator test.
The emulator reaches this computer's loopback as 10.0.2.2. Extra rooms use 10.99.0.1 and 10.99.0.2 on the loopback."""
import http.server, json, os, socket, struct, threading, zlib, html, time
HERE = os.path.dirname(os.path.abspath(__file__))
LOOKS = json.load(open(HERE + '/looks.json'))
S = {'paired': False, 'unpaired': False, 'down': False, 'look': 'pro', 'cmd': '', 'hide': '', 'sonos_on': True, 'log': [], 'last': {}, 'frees': 0, 'pairs': 0, 'states': 0, 'engine': '', 'engine_gets': 0, 'flaky': 0,
     'rooms': {'10.99.0.1': ['Living Room', 'STOPPED', '', ''], '10.99.0.2': ['Kitchen', 'STOPPED', '', ''], 'blu': ['Patio', 'stop', '', '']}}

def png(r, g, b, n=600):
    row = lambda y: b'\0' + b''.join(bytes((max(0, r - y // 8), max(0, g - x // 8), b)) if (x // 75 + y // 75) % 2 else bytes((b, r, g)) for x in range(n))
    chunk = lambda t, d: struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', n, n, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(b''.join(row(y) for y in range(n)))) + chunk(b'IEND', b'')
PAGE = open(HERE + '/../../app/src/main/assets/local_display.html', encoding='utf-8').read(); CUR = PAGE.split("__TV_BUILD='")[1].split("'")[0]
PICS = {k: png(*c) for k, c in {'a': (230, 120, 60), 'b': (60, 200, 140), 'slide': (90, 110, 230), 'spk': (240, 210, 60)}.items()}
PICS['huge'] = png(230, 120, 60, 4000)
def flat(v, n=600):
    chunk = lambda t, d: struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', n, n, 8, 0, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(b''.join(b'\0' + bytes([v]) * n for _ in range(n)))) + chunk(b'IEND', b'')
PICS['grey'] = flat(190)

class Base(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, body, ct='application/json', code=200):
        if isinstance(body, (dict, list)): body = json.dumps(body, separators=(',', ':'))
        if isinstance(body, str): body = body.encode()
        self.send_response(code); self.send_header('Content-Type', ct); self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
    def body(self): return self.rfile.read(int(self.headers.get('Content-Length') or 0)).decode()

class Broker(Base):
    def do_GET(self):
        p = self.path
        if p.startswith('/ctl'): return self.send({k: v for k, v in S.items()})
        if S['down']: return self.send('', code=503)
        if p.startswith('/display/pair-status'): return self.send({'paired': True, 'token': 'tok1'} if S['paired'] else {'paired': False})
        if p.startswith('/qr'): return self.send('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><rect width="10" height="10" fill="#fff"/><path d="M1 1h3v3h-3zM6 1h3v3h-3zM1 6h3v3h-3zM6 6h1v1h-1zM8 8h1v1h-1z"/></svg>', 'image/svg+xml')
        if p == '/display/engine':      # a newer display page; 'broken' is one whose code stops before it asks for anything
            S['engine_gets'] += 1; h = PAGE.replace("__TV_BUILD='" + CUR, "__TV_BUILD='" + S['engine'])
            return self.send(h.replace("  function pollState(){", "  null.x; function pollState(){", 1) if S['engine'] == 'broken' else h, 'text/html')
        if p == '/pic/flaky' and 'Mozilla' not in (self.headers.get('User-Agent') or ''):   # the picture shows, but reading it for its color fails twice
            S['flaky'] += 1
            return self.send('', code=503) if S['flaky'] < 3 else self.send(PICS['a'], 'image/png')
        if p == '/pic/flaky': return self.send(PICS['a'], 'image/png')
        if p.startswith('/pic/'): return self.send(PICS[p[5:]], 'image/png')
        if p.startswith('/display/asset'): return self.send(PICS['slide'], 'image/png') if 'slide' in p else self.send('', code=404)
        self.send('', code=404)
    def do_POST(self):
        b = json.loads(self.body() or '{}'); p = self.path
        if p == '/ctl':
            rooms = b.pop('rooms', {}); S.update(b); S['rooms'].update(rooms); return self.send({'ok': True})
        if S['down']: return self.send('', code=503)
        if p == '/display/pair': S['pairs'] += 1; return self.send({'device_id': 'disp-test', 'code': 'KUR3', 'expires_in': 900})
        if p == '/resolve':
            S['log'].append(['resolve', b.get('title'), b.get('filter')])
            if b.get('title') == S['hide']: return self.send({'cover': None, 'hidden': True})
            if b.get('title') == 'Radio Jingle': return self.send({'cover': None})
            if b.get('title', '').startswith('Color '): return self.send({'cover': 'http://10.0.2.2:8800/pic/' + b['title'][6:]})
            return self.send({'cover': 'http://10.0.2.2:8800/pic/' + ('a' if 'One' in b.get('title', '') else 'b')})
        if p == '/display/local-state':
            S['states'] += 1; S['last'] = b
            if b.get('free'): S['frees'] += 1
            elif S['unpaired']: return self.send({'error': 'unpaired'}, code=401)
            look = json.loads(json.dumps(LOOKS['free' if b.get('free') else S['look']])); n = b['now_playing']
            for k in ('title', 'artist', 'album', 'art_url'): look['now_playing'][k] = n.get(k, '')
            c, S['cmd'] = S['cmd'], ''
            return self.send({'ok': True, 'payload': look, 'zone_cmd': c, 'settings_code': '', 'engine': S['engine'] or CUR})
        self.send('', code=404)

def sonos(ip):
    class H(Base):
        def do_GET(self): self.send('<root><device><roomName>%s</roomName></device></root>' % html.escape(S['rooms'][ip][0]), 'text/xml') if 'device_description' in self.path else self.send(PICS['spk'], 'image/png')
        def do_POST(self):
            q = self.body(); r = S['rooms'][ip]
            if 'GetTransportInfo' in q: return self.send('<x><CurrentTransportState>%s</CurrentTransportState></x>' % r[1], 'text/xml')
            didl = '<DIDL-Lite><item><dc:title>%s</dc:title><dc:creator>%s</dc:creator><upnp:album>An Album</upnp:album><upnp:albumArtURI>/getaa?x=1</upnp:albumArtURI></item></DIDL-Lite>' % (html.escape(r[2]), html.escape(r[3]))
            self.send('<x><TrackDuration>0:03:20</TrackDuration><TrackMetaData>%s</TrackMetaData><RelTime>0:00:42</RelTime></x>' % (html.escape(didl) if r[2] else ''), 'text/xml')
    return H
class Blu(Base):
    def do_GET(self): r = S['rooms']['blu']; self.send('<status><state>%s</state><title1>%s</title1><artist>%s</artist><album>Blu Album</album><secs>30</secs><totlen>200</totlen></status>' % (r[1], html.escape(r[2]), html.escape(r[3])), 'text/xml')

def ssdp():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('0.0.0.0', 1900))
    outs = []
    for ip in ('10.99.0.1', '10.99.0.2'): o = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); o.bind((ip, 0)); outs.append(o)
    while True:
        d, a = s.recvfrom(2048)
        if b'M-SEARCH' not in d: continue
        S['log'].append(['search', time.strftime('%H:%M:%S')])
        if S['sonos_on']:
            for o in outs: o.sendto(b'HTTP/1.1 200 OK\r\nSERVER: Linux UPnP/1.0 Sonos/70.3\r\nST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n', a)

def serve(ip, port, h): threading.Thread(target=http.server.ThreadingHTTPServer((ip, port), h).serve_forever, daemon=True).start()
serve('127.0.0.1', 8800, Broker)
for ip in ('10.99.0.1', '10.99.0.2'): serve(ip, 1400, sonos(ip))
serve('127.0.0.1', 11000, Blu)
threading.Thread(target=ssdp, daemon=True).start()
print('up', flush=True)
threading.Event().wait()
