"""Private browser pairing regression tests; only loopback and synthetic screen frames."""
import base64
import hashlib
import http.cookiejar
import json
import os
import pathlib
import queue
import re
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
CODE = 'SYNTHETIC_TEST_CODE_ONLY_2026'


class BrowserPairingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.addCleanup(self.stop_server)
        self.process = None
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            self.port = sock.getsockname()[1]
        self.base = f'http://127.0.0.1:{self.port}'
        self.state = pathlib.Path(self.temp.name, 'JavaRemote', 'browser-pairings', f'demo-127.0.0.1-{self.port}.txt')
        self.cookies = http.cookiejar.CookieJar()
        self.browser = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                                   urllib.request.HTTPCookieProcessor(self.cookies))
        self.clean_client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def start_server(self, code=CODE, *, public_guard=False, profile=None):
        self.stop_server()
        java = shutil.which('java')
        self.assertIsNotNone(java)
        env = {**os.environ, 'LOCALAPPDATA': self.temp.name}
        env.pop('LOCALREMOTE_TOKEN', None)
        app = os.environ.get('LOCALREMOTE_TEST_JAR')
        launch = (['-cp', str(pathlib.Path(app).resolve()), 'localremote.RemoteServer'] if app else
                  ['-jar', str(ROOT / 'build/legacy/java-remote.jar')])
        args = [java, '-Dfile.encoding=UTF-8', *launch, '--demo', '--port', str(self.port)]
        if profile is not None:
            args += ['--profile', str(profile)]
        elif code is not None:
            args += ['--token', code]
        if public_guard:
            missing_helper = pathlib.Path(self.temp.name, 'intentionally-missing-helper.exe')
            self.assertFalse(missing_helper.exists())  # Cannot start the actual networking helper.
            args += ['--online', '--allow-public', '--network-helper', str(missing_helper)]
        # Use a pipe rather than a temporary log file: the worker may inherit the
        # stderr handle, and Windows cannot remove an open log during cleanup.
        proc = self.process = subprocess.Popen(args, env=env, stdin=subprocess.DEVNULL,
                                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        ready = queue.Queue(maxsize=1)

        def read_startup():
            with proc.stdout:
                started = False
                for line in proc.stdout:
                    if started:
                        continue
                    match = re.search(rb'TOKEN: ([A-Za-z0-9._~-]+)', line)
                    if match or b'Auth : local phone and password' in line:
                        ready.put_nowait(match[1].decode('ascii') if match else None)
                        started = True

        threading.Thread(target=read_startup, daemon=True).start()
        try:
            self.code = ready.get(timeout=10)
        except queue.Empty:
            self.fail('Synthetic backend did not start')
        self.assertEqual(self.code is None, profile is not None)

    def stop_server(self):
        proc, self.process = self.process, None
        if proc is None:
            return
        if proc.poll() is None:
            if os.name == 'nt':
                # A synthetic worker can retire while taskkill enumerates /T. Windows may return
                # 255 although the owned parent was killed. Verify the Popen handle's actual exit,
                # never treat a return code alone as success and never kill by executable name.
                result = subprocess.run(['taskkill', '/PID', str(proc.pid), '/T', '/F'], check=False,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.process = proc  # Keep the precise owned process available to cleanup.
                    self.fail(f'Synthetic backend still running after taskkill exit {result.returncode}')
            else:
                proc.terminate()
        proc.wait(timeout=10)

    def request(self, path, verb='GET', *, code=None, sid=None, payload=None, marked=True, headers=None, client=None):
        fields = {'X-Remote-Browser': '1'} if marked else {}
        if code is not None:
            fields['Authorization'] = 'Bearer ' + code
        if sid is not None:
            fields['X-Session-Id'] = sid
        if payload is not None:
            fields['Content-Type'] = 'application/json'
        fields.update(headers or {})
        req = urllib.request.Request(self.base + path, data=None if payload is None else json.dumps(payload).encode(),
                                     headers=fields, method=verb)
        try:
            with (client or self.browser).open(req, timeout=4) as result:
                return result.status, json.load(result), result.headers
        except urllib.error.HTTPError as result:
            with result:
                return result.code, json.load(result), result.headers

    def connect(self, *, code=None, remember=False, marked=True, login=None):
        until = time.monotonic() + 8
        payload = dict(login or {})
        if remember:
            payload['remember'] = True
        while True:
            status, data, headers = self.request('/api/connect', 'POST', code=code, marked=marked, payload=payload)
            if status != 503 or time.monotonic() >= until:
                self.assertEqual(status, 200)
                return data, headers
            time.sleep(.05)

    def assert_first_frame(self, sid):
        until = time.monotonic() + 5
        while True:
            status, data, _ = self.request('/api/frame?after=-1', sid=sid)
            if status == 200:
                self.assertTrue(data['full'])
                self.assertGreater(data['displayGeneration'], 0)
                return data
            self.assertEqual(status, 202)
            self.assertIs(data.get('pending'), True)
            self.assertLess(time.monotonic(), until, 'cold start never supplied the full frame')
            time.sleep(.08)

    def pairing(self):
        status, data, _ = self.request('/api/pairing')
        self.assertEqual(status, 200)
        return data

    def test_opt_in_restore_and_revoke(self):
        self.start_server()
        self.assertEqual(self.pairing(), {'supported': True, 'remembered': False})
        for _ in range(8):  # A stale/absent cookie probe must not trip code lockout.
            status, _, headers = self.request('/api/connect', 'POST', payload={'remember': True})
            self.assertEqual(status, 401)
            self.assertIsNone(headers.get('Set-Cookie'))
        manual, headers = self.connect(code=self.code, marked=False)
        self.assertIsNone(headers.get('Set-Cookie'))
        self.assertFalse(self.state.exists())
        self.assertEqual(self.request('/api/disconnect', 'POST', code=self.code, sid=manual['session'], payload={})[0], 200)
        manual, headers = self.connect(code=self.code, remember=True)
        self.assertTrue(manual['remembered'])
        cookie = headers['Set-Cookie']
        for attribute in ('HttpOnly', 'SameSite=Strict', 'Path=/api', 'Max-Age=31536000'):
            self.assertIn(attribute, cookie)
        self.assertNotIn('Domain=', cookie)
        cookie_header = cookie.split(';', 1)[0]
        key = cookie_header.split('=', 1)[1]
        stored = self.state.read_text('ascii')
        self.assertNotIn(CODE, stored)
        self.assertNotIn(key, stored)
        self.assertRegex(stored.strip(), r'^[a-f0-9]{64}$')  # No host-side expiry.
        self.assertTrue(self.pairing()['remembered'])
        self.assertEqual(self.request('/api/disconnect', 'POST', code=self.code, sid=manual['session'], payload={})[0], 200)
        self.stop_server()
        self.state.write_text(f'{stored.strip()} {int(time.time()) + 30 * 86400}\n', encoding='ascii')
        self.start_server()  # Upgrade a valid pairing from the old timestamped format.
        self.assertEqual(self.state.read_text('ascii'), stored)
        self.assertTrue(self.pairing()['remembered'])
        restored, renewed = self.connect()
        self.assertEqual(renewed['Set-Cookie'], cookie, 'renew the browser credential on successful restore')
        sid = restored['session']
        self.assertTrue(restored['remembered'])
        first = self.assert_first_frame(sid)
        self.assertEqual(self.request('/api/input', 'POST', sid=sid,
                                      payload={'type': 'move', 'x': 1, 'y': 1, 'displayGeneration': first['displayGeneration']})[0], 200)
        self.assertEqual(self.request('/api/frame?after=-1', sid='wrong')[0], 410)
        self.assertEqual(self.request('/api/frame?after=-1', sid=sid, marked=False)[0], 401)
        self.assertEqual(self.request('/api/frame?after=-1', sid=sid, code='wrong-code')[0], 401)
        self.assertEqual(self.request('/api/connect', 'POST', payload={})[0], 409)
        self.assertEqual(self.request('/api/pairing', 'DELETE', headers={'Origin': 'http://evil.invalid'})[0], 403)
        self.assertEqual(self.request('/api/pairing', 'DELETE', headers={'Sec-Fetch-Site': 'same-site'})[0], 403)
        self.assertEqual(self.request('/api/pairing', 'DELETE', marked=False)[0], 403)
        status, _, headers = self.request('/api/pairing', 'DELETE', headers={'Origin': self.base})
        self.assertEqual(status, 200)
        self.assertIn('Max-Age=0', headers['Set-Cookie'])
        self.assertFalse(self.pairing()['remembered'])
        self.assertEqual(self.request('/api/status', code=self.code, sid=sid)[0], 410)
        self.start_server()
        status, _, _ = self.request('/api/connect', 'POST', headers={'Cookie': cookie_header}, payload={}, client=self.clean_client)
        self.assertEqual(status, 401, 'a copied cookie is revoked even after a host restart')

    def test_rotation_expired_legacy_grant_and_public_guard(self):
        self.start_server()
        self.connect(code=self.code, remember=True)
        self.start_server(CODE + '_CHANGED')
        self.assertFalse(self.pairing()['remembered'])
        self.assertEqual(self.request('/api/connect', 'POST', payload={})[0], 401)
        self.start_server(public_guard=True)
        self.assertEqual(self.pairing(), {'supported': False, 'remembered': False})
        self.assertEqual(self.request('/api/webrtc-check', 'POST', payload={'op': 'open'})[0], 404)
        self.assertEqual(self.request('/api/connect', 'POST', payload={})[0], 401)
        _, headers = self.connect(code=self.code, remember=True)
        self.assertIsNone(headers.get('Set-Cookie'))
        self.stop_server()
        fingerprint = self.state.read_text('ascii').split()[0]
        self.state.write_text(fingerprint + ' 1\n', encoding='ascii')
        self.start_server()
        self.assertFalse(self.pairing()['remembered'])
        self.assertEqual(self.request('/api/connect', 'POST', payload={})[0], 401)

    def test_random_startup_codes_can_restore_a_device(self):
        self.start_server(None)
        first = self.code
        self.connect(code=first, remember=True)
        self.start_server(None)
        self.assertNotEqual(self.code, first)
        self.assertTrue(self.pairing()['remembered'])
        self.connect()

    def assert_short_code_playback(self):
        def sdp(direction):
            return ('v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n'
                    'm=video 9 UDP/TLS/RTP/SAVPF 102\r\nc=IN IP4 0.0.0.0\r\n'
                    f'a={direction}\r\na=candidate:1 1 udp 1 10.11.1.1 54000 typ host\r\n')
        def probe(payload, **kwargs):
            return self.request('/api/webrtc-check', 'POST', payload=payload, client=self.clean_client, **kwargs)[:2]
        opening = {'op': 'open', 'sdp': sdp('recvonly')}
        self.assertEqual(probe(opening, headers={'Origin': 'http://evil.invalid'})[0], 403)
        self.assertEqual(probe(opening, marked=False)[0], 403)
        self.assertEqual(self.request('/api/webrtc-check')[0], 405)
        self.assertEqual(probe(dict(opening, sdp=sdp('sendonly')))[0], 400)
        self.assertEqual(probe(dict(opening, sdp=opening['sdp'].replace('10.11.1.1', '203.0.113.10')))[0], 400)
        status, ipad = probe(opening, headers={'Origin': self.base, 'Sec-Fetch-Site': 'same-origin'})
        self.assertEqual(status, 201)
        self.assertRegex(ipad['code'], r'^[0-9]{6}$')
        self.assertEqual(probe({'op': 'poll', 'key': ipad['code']})[0], 410)
        self.assertEqual(probe({'op': 'poll', 'key': ipad['key']}), (200, {'pending': True}))
        self.assertEqual(self.request('/api/frame?after=-1', sid=ipad['key'])[0], 410,
                         'probe keys must not grant a desktop lease')
        attempt = {'op': 'join', 'code': ipad['code']}
        status, win = probe(attempt)
        self.assertEqual(status, 200)
        self.assertEqual(win['sdp'], opening['sdp'])
        self.assertNotEqual(win['key'], ipad['key'])
        self.assertEqual(probe(attempt)[0], 404)
        reply = {'op': 'answer', 'key': win['key'], 'sdp': sdp('sendonly')}
        self.assertEqual(probe(dict(reply, key=ipad['key']))[0], 410)
        self.assertEqual(probe(dict(reply, sdp=reply['sdp'] + 'm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n'))[0], 400)
        self.assertEqual(probe(reply), (200, {'ok': True}))
        self.assertEqual(probe({'op': 'poll', 'key': ipad['key']}), (200, {'sdp': reply['sdp']}))
        report = {'ice': 'connected', 'peer': 'connected', 'dtls': 'connected',
                  'codec': 'H264', 'frames': 14, 'packets': 28, 'card': 30}
        publish = {'op': 'poll', 'key': win['key'], 'stats': report}
        self.assertEqual(probe(dict(publish, key=ipad['key']))[0], 410)
        self.assertEqual(probe(dict(publish, stats=dict(report, address='100.64.0.1')))[0], 400)
        self.assertEqual(probe(dict(publish, stats=dict(report, packets=-2)))[0], 400)
        self.assertEqual(probe(publish), (200, {'ok': True}))
        self.assertEqual(probe({'op': 'poll', 'key': ipad['key']}), (200, {'sdp': reply['sdp'], 'sender': report}))
        self.assertEqual(probe({'op': 'poll', 'key': win['key']}), (200, {'ok': True}))
        self.assertEqual(probe({'op': 'close', 'key': ipad['key']})[0], 200)
        self.assertEqual(probe({'op': 'poll', 'key': win['key']})[0], 410)

    def test_phone_password_login_on_private_demo(self):
        phone = '00000000000'  # Synthetic account, never a user's number.
        password = 'Synthetic! 中文 password'
        profile = pathlib.Path(self.temp.name, 'test-account.properties')

        def write_profile(secret, binding):
            salt = b'Test fixture 16!'
            verifier = hashlib.pbkdf2_hmac('sha256', secret.encode('utf-8'), salt, 600_000)
            profile.write_text(f'format=1\nphone={phone}\nbinding={binding}\n'
                               f'salt={base64.b64encode(salt).decode()}\n'
                               f'verifier={base64.b64encode(verifier).decode()}\n', encoding='ascii')

        write_profile(password, 'A' * 32)
        self.start_server(profile=profile)
        with self.clean_client.open(self.base + '/', timeout=4) as response:
            html = response.read()
        self.assertIn(b'data-login="account"', html)
        self.assertNotIn(phone.encode(), html)
        self.assertNotIn(password.encode(), html)
        with self.clean_client.open(self.base + '/webrtc-check.html', timeout=4) as response:
            probe_html = response.read()
            self.assertIn(b'webrtc-check.js', probe_html)
            self.assertNotIn(b'<textarea', probe_html)
            self.assertEqual(response.headers['Permissions-Policy'], 'camera=(), microphone=(), display-capture=()')
            self.assertIn("default-src 'none'", response.headers['Content-Security-Policy'])
            self.assertIn("connect-src 'self'", response.headers['Content-Security-Policy'])
        with self.clean_client.open(self.base + '/webrtc-check.js', timeout=4) as response:
            js = response.read()
            self.assertIn(b"direction:'recvonly'", js)
            self.assertIn(b'iceServers: []', js)
            self.assertNotIn(b'getUserMedia', js)
            self.assertNotIn(b'getDisplayMedia', js)
        self.assert_short_code_playback()
        self.assertEqual(self.request('/api/connect', 'POST', payload={})[0], 401)
        self.assertEqual(self.request('/api/connect', 'POST', code=CODE, payload={})[0], 401)
        self.assertEqual(self.request('/api/connect', 'POST', payload={'phone': phone})[0], 401)
        self.assertEqual(self.request('/api/connect', 'POST', payload={'phone': '11111111111', 'password': password})[0], 401)
        self.assertEqual(self.request('/api/connect', 'POST', payload={'phone': phone, 'password': 'wrong-pass'})[0], 401)
        credentials = {'phone': phone, 'password': password}
        self.assertEqual(self.request('/api/connect', 'POST', marked=False, payload=credentials)[0], 401)
        account, headers = self.connect(login=credentials)
        self.assertIsNone(headers.get('Set-Cookie'))
        self.assertFalse(account['privacy']['allowed'], 'legacy account/demo has no physical privacy capability')
        self.assert_first_frame(account['session'])
        self.assertEqual(self.request('/api/privacy', 'POST', sid=account['session'], payload={'enabled': True},
                                      headers={'Origin': 'http://evil.invalid'})[0], 403)
        self.assertEqual(self.request('/api/privacy', 'POST', sid=account['session'], payload={'enabled': True})[0], 404)
        self.assertEqual(self.request('/api/frame?after=-1', sid='wrong')[0], 410)
        self.assertEqual(self.request('/api/disconnect', 'POST', sid=account['session'], payload={})[0], 200)
        self.connect(login=credentials, remember=True)
        self.start_server(profile=profile)
        self.assertTrue(self.pairing()['remembered'])
        self.connect()
        self.stop_server()
        write_profile('Replacement synthetic password', 'B' * 32)
        self.start_server(profile=profile)
        self.assertFalse(self.pairing()['remembered'])
        self.assertEqual(self.request('/api/connect', 'POST', payload=credentials)[0], 401)


if __name__ == '__main__':
    unittest.main(verbosity=2)
