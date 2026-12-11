'use strict';
// Run the actual integrated viewer with deterministic DOM, timers and WebRTC mocks.
// No browser, listener, RTP traffic, desktop capture or worker is involved.
const assert = require('node:assert/strict');
const { test } = require('node:test');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { createContext, runInContext } = require('node:vm');

const web = join(__dirname, '../src/main/resources/web');
const [html, css, app, script] = ['index.html', 'style.css', 'app.js', 'desktop-video.js'].map(name => readFileSync(join(web, name), 'utf8'));
const HOST = '100.75.81.4', TOKEN = 'LOCAL_ONLY_MOCK';
const KEY = 'A'.repeat(31) + '_';
const WIDTH = 2560, HEIGHT = 1440, SIZE = [1280, 720];
const API = '/api/desktop-video';
const BASELINE = (level) => `packetization-mode=1;level-asymmetry-allowed=1;profile-level-id=42e0${level}`;
const json = (body, status = 200) => Response.json(body, { status });
const defer = () => { let resolve; const promise = new Promise((done) => { resolve = done; }); return { promise, resolve }; };
const addr = (id, ip, port = 49300, proto = 'udp', kind = 'host', component = 1) =>
  `a=candidate:${id} ${component} ${proto} 2113937151 ${ip} ${port} typ ${kind}`;
const sdp = (direction, pts, attributes) => [
  'v=0', 'o=- 670 2 IN IP4 203.0.113.50', 's=-', 't=0 0', 'a=group:BUNDLE 0',
  `m=video 49300 UDP/TLS/RTP/SAVPF ${pts}`, 'c=IN IP4 203.0.113.8', 'a=mid:0', 'a=rtcp-mux',
  'a=ice-ufrag:abcd', 'a=ice-pwd:0123456789abcdefghijkl', `a=fingerprint:sha-256 ${Array(32).fill('12').join(':')}`,
  `a=setup:${direction === 'recvonly' ? 'actpass' : 'active'}`, `a=${direction}`, ...attributes, ''
].join('\r\n');
const offerSdp = sdp('recvonly', '102 106 107 96', [
  'a=rtpmap:102 H264/90000', `a=fmtp:102 ${BASELINE('1f')}`, 'a=rtcp-fb:102 nack pli',
  'a=rtpmap:106 H264/90000', `a=fmtp:106 ${BASELINE('28')}`, 'a=rtpmap:107 H264/90000',
  'a=fmtp:107 packetization-mode=1;profile-level-id=640c28', 'a=rtpmap:96 VP8/90000', 'a=rtcp-fb:96 nack',
  addr('1', 'ipad.local'), addr('2', '100.75.81.19'), 'a=end-of-candidates', 'a=rtcp:9 IN IP4 203.0.113.15'
]);
const answerSdp = (attributes = [addr('7', HOST)], level = '1f') => sdp('sendonly', '102', [
  'a=rtpmap:102 H264/90000', `a=fmtp:102 ${BASELINE(level)}`, ...attributes
]);
const screenHeader = Buffer.alloc(33);
Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]).copy(screenHeader);
screenHeader.writeUInt32BE(13, 8);
screenHeader.write('IHDR', 12);
screenHeader.writeUInt32BE(WIDTH, 16);
screenHeader.writeUInt32BE(HEIGHT, 20);
const png = screenHeader.toString('base64');
const monitors = ['one', 'two'].map((id, index) => ({ id, x: index * WIDTH, y: 0, width: WIDTH, height: HEIGHT,
  dpiX: 96, dpiY: 96, primary: index === 0 }));
const displayStatus = (displayGeneration = 1, displayId = 'one', displaySwitching = false) => ({
  displaySelection: true, displays: monitors, displayId, displayGeneration, displaySwitching
});

class Element {
  events = {};
  classes = new Set();
  classList = { toggle: (name, on) => this.classes[on ? 'add' : 'delete'](name) };
  style = {};
  checked = false;
  width = 1;
  height = 1;
  value = '';
  clientWidth = 800;
  clientHeight = 600;
  addEventListener(type, fn) { (this.events[type] ??= new Set()).add(fn); }
  removeEventListener(type, fn) { this.events[type]?.delete(fn); }
  fire(type, data) { return Promise.all([...(this.events[type] ?? [])].map(fn => fn({ preventDefault() {}, ...data }))); }
  appendChild() {}
  attributes = {};
  setAttribute(name, value) { this.attributes[name] = value; }
  focus() {}
  hasPointerCapture() { return false; }
  setPointerCapture() {}
  getContext() { return { drawImage() {} }; }
  getBoundingClientRect() { return { left: 0, top: 0, width: parseFloat(this.style.width), height: parseFloat(this.style.height) }; }
}

function setup({ supported = true, frameCallback = true, hostname = HOST, account = false, answer = answerSdp(), blocked = false, limits } = {}) {
  const el = Object.fromEntries([...html.matchAll(/\bid="([^"]+)"/g)].map(([, id]) => [id, new Element()]));
  const document = new Element(), window = new Element(), video = el.desktopVideo;
  document.documentElement = { dataset: { login: account ? 'account' : 'code' } };
  document.getElementById = (id) => el[id];
  document.createElement = () => new Element();
  document.hidden = false;
  el.viewMode.value = 'fit';
  let now = 0, sequence = 0, source = null;
  const timers = new Map(), callbacks = new Map();
  const setTimeout = (fn, delay) => { timers.set(++sequence, [now + delay, fn]); return sequence; };
  const clearTimeout = (id) => timers.delete(id);
  const flush = async () => { for (let i = 0; i < 80; i++) await Promise.resolve(); };
  const advance = async (ms) => {
    await flush();
    const end = now + ms;
    for (;;) {
      const next = [...timers].sort((a, b) => a[1][0] - b[1][0])[0];
      if (!next || next[1][0] > end) break;
      now = next[1][0]; timers.delete(next[0]); next[1][1](); await flush();
    }
    now = end; await flush();
  };
  const until = async (check, message, limit = 5000) => {
    for (const end = now + limit; now < end && !check(); ) await advance(25);
    assert.ok(check(), message);
  };
  const p = { el, document, window, video, flush, advance, until, calls: [], peers: [], draws: 0, blanks: 0, leases: 0,
    nativeActive: false, playCount: 0, status: displayStatus(), privacy: { allowed: true, livePermission: true, revision: 1, state: 'off' },
    serverGeneration: 1, serverEpoch: 1, answer, decoded: 0, peerState: 'connected', dtls: 'connected', offer: offerSdp,
    stats: {}, limits, freshSourceFrames: undefined };
  p.route = path => p.calls.filter(call => call.url.startsWith(path));
  p.media = op => p.route(API).filter(call => call.body.op === op);
  p.frame = (full) => ({ width: WIDTH, height: HEIGHT, full, version: 1, displayGeneration: p.serverGeneration,
    tiles: full ? [{ x: 0, y: 0, w: WIDTH, h: HEIGHT, png }] : [] });
  p.statusReply = () => json({ ...p.status, captureHealthy: true, captureBackend: 'windows-dxgi', privacy: p.privacy });
  p.pollReply = (overrides) => {
    const settings = p.media('start').at(-1)?.body ?? { quality: 'hd', fps: 30 };
    const ladders = { hd: [8000000], clear: [2000000], original: [30000000],
      auto: p.limits?.autoBitratesBps ?? [4000000, 2000000, 1000000], economy: p.limits?.economyBitratesBps ?? [1500000, 1000000, 750000] };
    const data = { state: 'connected', viewReady: false, recovering: false, captured: 45, encoded: 44, submitted: 43,
      displayGeneration: p.serverGeneration, width: SIZE[0], height: SIZE[1], quality: settings.quality, tier: settings.tier,
      fps: settings.fps, bitrate: settings.quality === 'custom' ? settings.bitrateMbps * 1000000 : ladders[settings.quality][settings.tier ?? 0],
      freshSourceFrames: p.freshSourceFrames, sdp: p.answer, ...overrides };
    data.inputEpoch ??= data.viewReady ? p.serverEpoch : 0;
    return json(data);
  };
  el.screen.getContext = () => ({ drawImage: () => p.draws++, clearRect: () => p.blanks++ });
  Object.defineProperty(video, 'srcObject', {
    get: () => source,
    set(next) { source = next; video.videoWidth = video.videoHeight = video.readyState = video.currentTime = 0; }
  });
  video.paused = true;
  video.pause = () => { video.paused = true; };
  video.play = () => {
    assert(video.muted && video.srcObject);
    if (++p.playCount === 1 && blocked) return Promise.reject({ name: 'NotAllowedError' });
    video.paused = false;
    return Promise.resolve();
  };
  if (frameCallback) video.requestVideoFrameCallback = (fn) => { callbacks.set(++sequence, fn); return sequence; };
  video.cancelVideoFrameCallback = (id) => callbacks.delete(id);
  p.markDecoded = (value = 12) => {
    [video.videoWidth, video.videoHeight] = SIZE;
    video.readyState = 3; video.currentTime += 1; p.decoded = value;
  };
  p.present = (presentedFrames) => {
    p.markDecoded();
    const entry = callbacks.entries().next().value;
    assert(entry, 'browser has a real video frame observer');
    callbacks.delete(entry[0]); entry[1](now, { presentedFrames });
  };
  class Peer {
    constructor(config) { assert.equal(config.iceServers.length, 0); p.peers.push(this); this.ice = []; }
    get connectionState() { return p.peerState; }
    get iceConnectionState() { return p.peerState; }
    addTransceiver(kind, { direction }) {
      assert.equal(kind, 'video'); assert.equal(direction, 'recvonly');
      return { setCodecPreferences: (codecs) => { this.preferences = [...codecs]; } };
    }
    async createOffer() { return { type: 'offer', sdp: p.offer }; }
    async setLocalDescription(offer) { this.localDescription = offer; }
    async setRemoteDescription(answer) { this.answer = answer; this.ontrack?.({ track: { kind: 'video' } }); }
    async addIceCandidate(init) { this.ice.push(init?.candidate ?? null); }
    async getStats() { return new Map([
      ['video', { type: 'inbound-rtp', kind: 'video', packetsReceived: 58, framesDecoded: p.decoded, codecId: 'codec', transportId: 'transport', ...p.stats }],
      ['transport', { type: 'transport', dtlsState: p.dtls }], ['codec', { mimeType: 'video/H264' }]
    ]); }
    close() { this.closed = true; }
  }
  const fetch = async (url, request) => {
    const body = request.body !== undefined ? JSON.parse(request.body) : undefined;
    const call = { url, body, request, at: now };
    p.calls.push(call);
    if (url === '/api/pairing') return json({ supported: account, remembered: account });
    if (url === '/api/connect') return json({ session: `lease-${++p.leases}`, width: WIDTH, height: HEIGHT, version: 0, fps: 8,
      desktopVideoSupported: supported, desktopVideoLimits: p.limits, ...p.status, privacy: p.privacy });
    if (url === '/api/status') return p.onStatus?.(call) ?? p.statusReply();
    if (url.startsWith('/api/frame?after=')) {
      const result = p.onFrame?.(call);
      if (result) return result;
      if (p.nativeActive) return json({ pending: true, desktopVideo: true }, 202);
      return json(p.frame(url.endsWith('=-1')));
    }
    if (url === API) {
      if (body.op === 'start') return p.onStart?.(call) ?? json({ key: KEY, state: 'starting', displayGeneration: p.serverGeneration }, 202);
      if (body.op === 'close') {
        if (p.onClose) return p.onClose(call);
        p.nativeActive = false; return json({});
      }
      if (body.op === 'adapt') return p.onAdapt?.(call) ?? json({ configRevision: 1, requestedTier: body.tier }, 202);
      assert.equal(body.op, 'poll');
      if (p.onPoll) return p.onPoll(call);
      p.nativeActive = body.presented > 0;
      return p.pollReply({ viewReady: p.nativeActive });
    }
    if (url === '/api/display') return p.onDisplay(call);
    if (url === '/api/privacy') return p.onPrivacy(call);
    if (url === '/api/input') return p.onInput?.(call) ?? json({});
    assert.ok(['/api/release', '/api/disconnect'].includes(url), url);
    return json({});
  };
  const vm = createContext({ document, window, location: { hostname, protocol: 'http:' }, fetch, setTimeout, clearTimeout,
    performance: { now: () => now }, AbortController, TextDecoder, Blob, atob, RTCPeerConnection: Peer,
    RTCRtpReceiver: { getCapabilities: () => ({ codecs: ['1f', '28'].map(level => ({ mimeType: 'video/H264', sdpFmtpLine: BASELINE(level) })) }) },
    MediaStream: class { constructor(tracks) { assert.equal(tracks.length, 1); assert.equal(tracks[0].kind, 'video'); } },
    Image: class { naturalWidth = WIDTH; naturalHeight = HEIGHT; set src(value) { if (value) setTimeout(() => this.onload(), 6); } },
    URL: { createObjectURL: () => 'blob:mock', revokeObjectURL() {} }
  });
  runInContext(script, vm);
  runInContext(app, vm);
  p.login = async () => {
    if (!account) { el.token.value = TOKEN; await el.connectForm.fire('submit'); }
    await until(() => el.screenOverlay.hidden && !el.controlEnabled.disabled, 'authenticated PNG baseline');
  };
  p.toggle = async (id, checked) => {
    el[id].checked = checked; await el[id].fire('change'); await flush();
  };
  p.enable = () => p.toggle('desktopVideoEnabled', true);
  p.hide = async (hidden) => { document.hidden = hidden; await document.fire('visibilitychange'); await flush(); };
  p.displayed = () => el.screenStack.classes.has('video-displaying');
  p.showHd = async () => {
    await p.enable();
    await until(() => video.srcObject !== null, 'negotiated player');
    p.present(90); await until(p.displayed, 'server-acknowledged presented playback');
  };
  return p;
}

test('PNG is default; HD needs the authenticated private capability, compositor callbacks, and a full current baseline', async () => {
  assert.match(html, /<script src="desktop-video\.js" defer><\/script>\s*<script src="app\.js" defer>/);
  assert.match(html, /<video[^>]*autoplay muted playsinline[^>]*aria-hidden="true"/);
  assert.match(css, /\.screen-stack\.video-displaying canvas \{ opacity: 0/);
  assert.match(css, /\.desktop-video \{[^}]*pointer-events: none/);
  const p = setup();
  assert(p.el.desktopVideoOption.hidden);
  const first = defer();
  p.onFrame = () => first.promise;
  p.el.token.value = TOKEN;
  await p.el.connectForm.fire('submit');
  await p.until(() => p.route('/api/frame').length, 'PNG baseline requested');
  await p.enable();
  assert(p.el.desktopVideoEnabled.disabled);
  assert.equal(p.route(API).length, 0);
  p.onFrame = null;
  first.resolve(json(p.frame(true)));
  await p.until(() => !p.el.desktopVideoEnabled.disabled, 'HD enabled on painted baseline');
  assert.match(p.el.streamModeText.textContent, /PNG/);
  assert.equal(p.route(API).length, 0);
  for (const options of [{ supported: false }, { hostname: 'public.example.com' }, { frameCallback: false }]) {
    const denied = setup(options);
    await denied.login(); await denied.enable();
    assert(denied.el.desktopVideoEnabled.disabled);
    assert.equal(denied.route(API).length, 0);
  }
});

test('same-session safe SDP, actual presented counts, geometry, media input and native-only frame pumping', async () => {
  const allowed = addr('7', HOST);
  const p = setup({ answer: answerSdp([
    allowed + ' raddr 203.0.113.60 rport 9 generation 0', allowed, addr('8', '100.75.81.5'), addr('9', 'abc.local'),
    addr('10', HOST, 49303, 'tcp'), addr('11', HOST, 49304, 'udp', 'srflx'), addr('12', HOST, 49305, 'udp', 'host', 2),
    'a=remote-candidates:1 203.0.113.66 4451', 'a=rtcp:9 IN IP4 203.0.113.66', 'a=end-of-candidates'
  ]) });
  await p.login();
  await p.toggle('controlEnabled', true);
  await p.enable();
  await p.until(() => p.video.srcObject !== null, 'video negotiated behind PNG');
  const [start] = p.media('start');
  assert.equal(start.request.method, 'POST');
  assert.equal(start.request.headers.Authorization, `Bearer ${TOKEN}`);
  assert.equal(start.request.headers['X-Session-Id'], 'lease-1');
  assert.deepEqual(Object.keys(start.body), ['op', 'displayGeneration', 'sdp', 'quality', 'fps']);
  assert.equal(start.body.quality, 'hd');
  assert.equal(start.body.fps, 30);
  assert.equal(start.body.displayGeneration, 1);
  assert.match(start.body.sdp, /m=video 9 UDP\/TLS\/RTP\/SAVPF 106 102/);
  assert.match(start.body.sdp, /profile-level-id=42e028[\r\n]/);
  assert.match(start.body.sdp, /profile-level-id=42e01f[\r\n]/);
  assert.doesNotMatch(start.body.sdp, /candidate|\.local|203\.0\.113|100\.75|VP8|640c28|a=rtcp:/);
  assert.doesNotMatch(p.peers[0].answer.sdp, /candidate|203\.0\.113|a=rtcp:/);
  assert.deepEqual(p.peers[0].ice, [allowed.slice(2), null]);
  assert.deepEqual(p.peers[0].preferences.map(c => c.sdpFmtpLine), [BASELINE('28'), BASELINE('1f')]);
  assert.equal(p.media('poll')[0].body.presented, 0);
  assert(!p.el.controlEnabled.checked && p.el.controlEnabled.disabled);
  p.markDecoded();
  const pngBefore = p.route('/api/frame').length;
  await p.advance(780);
  assert(p.route('/api/frame').length > pngBefore, 'PNG keeps advancing while native starts');
  assert(p.media('poll').every(call => call.body.presented === 0));
  assert(!p.displayed());
  p.present(2001);
  assert(!p.displayed(), 'first real frame still waits for acknowledged viewReady');
  await p.until(p.displayed, 'promoted once server received a real frame count');
  assert.equal(p.media('poll').at(-1).body.presented, 1, 'ignore prior player lifetime counter at the start of each attempt');
  assert.equal(p.el.frameInfo.textContent, '1280 × 720 · 高清');
  assert(!p.el.controlEnabled.checked && !p.el.controlEnabled.disabled);
  const pngAfter = p.route('/api/frame').length;
  p.present(2021);
  await p.advance(800);
  assert.equal(p.media('poll').at(-1).body.presented, 21);
  assert.equal(p.route('/api/frame').length, pngAfter);
  await p.toggle('statusOverlayEnabled', true);
  assert.equal(p.el.statBitrate.textContent, '接收 未知 Mbps · 目标 8 Mbps');
  assert.match(p.el.statSource.textContent, /输出 1280×720 · 源 2560×1440/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /实际编码 H\.264 · ICE connected \/ DTLS connected/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /解码 12 帧 \/ 呈现 21 帧 · \d+\.\d fps/);
  assert.doesNotMatch(p.el.desktopVideoDiagnostics.textContent, /203\.0\.113|100\.75|aaaa|[A-Za-z0-9_-]{32}/);
  await p.el.fullscreenButton.fire('click');
  await p.el.zoomInButton.fire('click');
  assert(p.el.viewer.classes.has('expanded'));
  assert(p.displayed());
  await p.toggle('controlEnabled', true);
  const rect = p.el.screen.getBoundingClientRect();
  await p.el.screen.fire('pointermove', { isPrimary: true, pointerType: 'mouse', clientX: rect.width / 2, clientY: rect.height / 2 });
  assert.deepEqual(p.route('/api/input').at(-1).body, { type: 'move', x: 1280, y: 720, displayGeneration: 1, mediaKey: KEY, mediaEpoch: 1 });
});

test('turning HD off fences queued input and returns to full PNG even when close is lost', async () => {
  const p = setup();
  await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
  const inflight = defer();
  p.onInput = () => inflight.promise;
  await p.el.screen.fire('keydown', { code: 'KeyA' });
  await p.el.screen.fire('keydown', { code: 'KeyB' });
  const lost = defer();
  p.onClose = () => lost.promise;
  const start = p.calls.length;
  await p.toggle('desktopVideoEnabled', false);
  assert(!p.displayed() && !p.video.srcObject && p.blanks === 1);
  assert(p.el.controlEnabled.disabled && !p.el.controlEnabled.checked);
  assert.match(p.el.desktopVideoNotice.textContent, /完整 PNG/);
  assert.equal(p.media('close')[0].body.key, KEY);
  assert.equal(p.media('close')[0].request.keepalive, true);
  inflight.resolve(json({}));
  p.onInput = null;
  await p.advance(1500);
  assert(p.el.controlEnabled.disabled, 'pending 202 is not a newly delivered PNG');
  assert.equal(p.calls.slice(start).find(call => call.url.startsWith('/api/frame'))?.url, '/api/frame?after=-1');
  assert.equal(p.route('/api/input').length, 1, 'queued input did not cross the transport fence');
  p.nativeActive = false;
  await p.until(() => !p.el.controlEnabled.disabled, 'full PNG recovers after the media lease can expire');
  assert(!p.el.controlEnabled.checked && !p.el.desktopVideoEnabled.checked && !p.el.desktopVideoEnabled.disabled);
  await p.toggle('controlEnabled', true);
  await p.el.screen.fire('keydown', { code: 'KeyC' });
  assert.deepEqual(p.route('/api/input').at(-1).body, { type: 'key', code: 'KeyC', down: true, displayGeneration: 1 });
  assert.equal(p.media('start').length, 1);
});

test('local display and privacy mutations blank HD before POST without invalidating its server-side view first', async () => {
  const p = setup();
  await p.login(); await p.showHd();
  const oldPoll = defer();
  p.onPoll = () => oldPoll.promise;
  await p.advance(780);
  const old = p.media('poll').at(-1);
  const mutation = defer();
  p.onDisplay = (call) => {
    assert(!p.displayed() && !p.video.srcObject && p.el.controlEnabled.disabled);
    assert.deepEqual(call.body, { id: 'two', displayGeneration: 1 });
    assert.equal(p.media('close').length, 0);
    return mutation.promise;
  };
  p.el.displaySelect.value = 'two';
  await p.el.displaySelect.fire('change');
  await p.until(() => p.route('/api/display').length, 'POST sent with last delivered generation');
  assert(old.request.signal.aborted);
  oldPoll.resolve(p.pollReply({ viewReady: true }));
  p.onPoll = null;
  p.status = displayStatus(2, 'two'); p.serverGeneration = 2; p.nativeActive = false;
  mutation.resolve(json(p.status, 202));
  await p.until(() => !p.el.controlEnabled.disabled, 'new generation fully rendered');
  assert(!p.displayed() && !p.el.desktopVideoEnabled.checked && !p.el.controlEnabled.checked);
  assert(p.calls.indexOf(p.route('/api/display')[0]) < p.calls.indexOf(p.media('close')[0]));
  assert(p.calls.slice(p.calls.indexOf(p.route('/api/display')[0])).some(call => call.url === '/api/frame?after=-1'));
  await p.showHd();
  assert.equal(p.media('start')[1].body.displayGeneration, 2);
  p.onPrivacy = (call) => {
    assert(!p.displayed() && !p.video.srcObject && p.el.controlEnabled.disabled);
    assert.equal(p.media('close').length, call.body.enabled ? 1 : 2);
    p.privacy = { ...p.privacy, state: call.body.enabled ? 'on' : 'off', revision: p.privacy.revision + 1 };
    p.nativeActive = false;
    return json({ privacy: p.privacy });
  };
  await p.toggle('privacyEnabled', true);
  await p.until(() => p.el.privacyState.textContent === '隐私屏已开启' && !p.el.controlEnabled.disabled, 'privacy ON and a full PNG');
  assert(p.el.desktopVideoEnabled.disabled && !p.el.desktopVideoEnabled.checked);
  assert(p.calls.indexOf(p.route('/api/privacy')[0]) < p.calls.indexOf(p.media('close')[1]));
  await p.toggle('privacyEnabled', false);
  await p.until(() => !p.el.desktopVideoEnabled.disabled, 'HD available only after privacy OFF and full PNG');
  assert.equal(p.media('start').length, 2, 'never auto-resume HD');
});

test('late start closes against its original cookie lease after hidden/disconnect and is never polled', async () => {
  const p = setup({ account: true });
  await p.login();
  const late = defer();
  p.onStart = () => late.promise;
  await p.enable();
  await p.until(() => p.media('start').length, 'start dispatched');
  const auth = p.media('start')[0].request;
  assert.equal(auth.headers['X-Remote-Browser'], '1');
  assert.equal(auth.headers['X-Session-Id'], 'lease-1');
  assert.equal(auth.credentials, 'same-origin');
  assert(!auth.headers.Authorization);
  await p.hide(true);
  assert(p.peers[0].closed && !p.el.desktopVideoEnabled.checked);
  await p.el.disconnectButton.fire('click');
  await p.hide(false);
  await p.el.reconnectButton.fire('click');
  await p.until(() => p.leases === 2 && !p.el.controlEnabled.disabled, 'new lease with a fresh PNG');
  late.resolve(json({ key: KEY, state: 'starting', displayGeneration: 1 }, 202));
  await p.flush();
  assert.equal(p.media('close').length, 1);
  assert.equal(p.media('close')[0].request.headers['X-Session-Id'], 'lease-1');
  assert.equal(p.media('poll').length, 0);
  assert(!p.video.srcObject && !p.displayed() && !p.el.desktopVideoEnabled.checked);
});

test('unsafe answers, mismatched generations, disconnected media and stalls fall back with safe diagnostics', async () => {
  for (const [name, configure, begin, pattern] of [
    ['different host', p => { p.answer = answerSdp([addr('4', '100.75.81.5')]); }, 'enable', /UDP 候选/],
    ['answer level exceeds offered PT', p => { p.answer = answerSdp([addr('4', HOST)], '28'); }, 'enable', /单路 H\.264/],
    ['poll generation mismatch', p => { p.onPoll = () => p.pollReply({ displayGeneration: 9 }); }, 'enable', /显示器已更新/],
    ['disconnect', p => { p.onPoll = () => p.pollReply({ state: 'disconnected', reason: KEY }); }, 'enable', /媒体连接中断/],
    ['stalled presentation', () => {}, 'showHd', /停止更新/]
  ]) {
    const p = setup();
    configure(p);
    await p.login();
    await p[begin]();
    await p.until(() => p.media('close').length && !p.el.controlEnabled.disabled, `${name}: return to PNG`, 12000);
    assert.match(p.el.desktopVideoState.textContent, pattern);
    assert.doesNotMatch(p.el.desktopVideoState.textContent, new RegExp(KEY));
    assert(!p.displayed() && !p.video.srcObject && !p.el.controlEnabled.checked);
    assert.equal(p.route('/api/frame').filter(call => call.url.endsWith('=-1')).length, 2, name);
  }
});

test('visible HD duration and mean presented FPS ignore startup and freeze on fallback', async () => {
  const p = setup();
  await p.login(); await p.enable();
  await p.until(() => p.video.srcObject !== null, 'negotiated player');
  p.present(800);
  await p.advance(200);
  p.present(870);
  assert.doesNotMatch(p.el.desktopVideoDiagnostics.textContent, /高清已显示/);
  await p.until(p.displayed, 'presentation confirmed');
  for (let i = 1; i <= 60; i++) {
    await p.advance(1000);
    p.present(870 + 24 * i);
  }
  // A delayed terminal reply (or hidden browser) must not grow the denominator.
  await p.advance(850);
  const result = /高清已显示 60\.0 秒 · 本轮平均呈现 24\.0 fps（不含准备时间）/;
  assert.match(p.el.desktopVideoDiagnostics.textContent, result);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /呈现 1511 帧 · .* fps（近 5 秒）/);
  p.onPoll = () => p.pollReply({ state: 'finished', reason: 'preview_limit' });
  await p.until(() => !p.displayed(), 'native preview reached its limit');
  assert.match(p.el.desktopVideoState.textContent, /本轮高清预览时限/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, result);
  const diagnostics = p.el.desktopVideoDiagnostics.textContent;
  await p.hide(true); await p.advance(5000); await p.hide(false);
  assert.equal(p.el.desktopVideoDiagnostics.textContent, diagnostics);
  assert.equal(p.media('start').length, 1);
});

test('desktop video HTTP 412 and allowlisted terminal reasons explain PNG fallback', async () => {
  const stale = setup();
  await stale.login();
  stale.onStart = () => json({ reason: 'desktop_source_changed', details: KEY }, 412);
  await stale.enable();
  await stale.until(() => !stale.el.controlEnabled.disabled, 'PNG baseline returns after 412');
  assert.match(stale.el.desktopVideoState.textContent, /当前显示器画面已更新/);
  assert.equal(stale.route('/api/frame').filter(call => call.url.endsWith('=-1')).length, 2);
  assert.equal(stale.media('poll').length, 0);
  assert.doesNotMatch(stale.el.desktopVideoState.textContent, new RegExp(KEY));
  for (const [reason, expected] of [
    ['video_stalled', /停止更新/], ['viewer_gone', /未收到浏览器的状态确认/], ['privacy_requested', /仅使用 PNG/]
  ]) {
    const p = setup();
    await p.login();
    p.onPoll = () => p.pollReply({ state: 'failed', reason, details: KEY });
    await p.enable();
    await p.until(() => p.media('close').length && !p.el.controlEnabled.disabled, 'terminal reason returned to PNG');
    assert.match(p.el.desktopVideoState.textContent, expected);
    assert.doesNotMatch(p.el.desktopVideoState.textContent, new RegExp(KEY));
    assert(!p.displayed());
  }
});

test('autoplay rejection holds PNG and a manual play gesture still needs presented and acknowledged frames', async () => {
  const p = setup({ blocked: true });
  await p.login(); await p.enable();
  await p.until(() => !p.el.desktopVideoPlay.hidden, 'manual Safari playback action appears');
  p.present(315); // A compositor callback for a paused poster is not playback.
  await p.advance(780);
  assert(!p.displayed());
  assert(p.media('poll').every(call => call.body.presented === 0));
  await p.el.desktopVideoPlay.fire('click');
  p.present(315);
  await p.until(p.displayed, 'confirmed playback after gesture');
  assert(p.el.desktopVideoPlay.hidden);
  assert.equal(p.playCount, 2);
});

const V2_LIMITS = { protocolVersion: 2, liveAdaptation: true, maxCustomMbps: 30, productMaxCustomMbps: 500,
  autoBitratesBps: [8000000, 6000000, 4000000, 2000000, 1500000], autoInitialTier: 2,
  economyBitratesBps: [2000000, 1500000, 1000000, 750000], economyInitialTier: 1 };
const choose = async (p, quality, fps = 30, custom = '8') => {
  p.el.desktopVideoQuality.value = quality;
  p.el.desktopVideoFps.value = String(fps);
  p.el.desktopVideoCustom.value = String(custom);
  await p.el.desktopVideoQuality.fire('change');
  await p.el.desktopVideoFps.fire('change');
  await p.el.desktopVideoCustom.fire('input');
};
const progress = async (p, seconds, base = 100, fps = 30) => {
  for (let i = 1; i <= seconds * 2; i++) { await p.advance(500); p.present(base + Math.round(i * fps / 2)); }
};

test('all quality and FPS selectors reach the backend exactly; v2 and legacy initial ladders are explicit', async () => {
  for (const limits of [undefined, V2_LIMITS]) for (const quality of ['economy', 'clear', 'hd', 'original', 'auto', 'custom']) {
    for (const fps of [30, 60, 90, 144]) {
      const p = setup({ limits });
      await p.login();
      assert(!p.el.desktopVideoSettings.hidden);
      await choose(p, quality, fps, '30');
      await p.enable();
      await p.until(() => p.media('start').length, 'selected request starts');
      const { op, displayGeneration, sdp, ...settings } = p.media('start')[0].body;
      const expected = { quality, fps };
      if (quality === 'custom') expected.bitrateMbps = 30;
      if (['auto', 'economy'].includes(quality)) expected.tier = limits ? limits[`${quality}InitialTier`] : 0;
      assert.deepEqual(settings, expected);
      assert.equal(op, 'start'); assert.equal(displayGeneration, 1); assert(sdp);
      assert.match(p.el.desktopVideoSettingsHint.textContent, /目标.*未验证达标/);
      assert(!p.displayed(), 'a target selection is not proof of an achieved format');
    }
  }
});

test('custom boundaries, exact slider Mbps, runtime cap and rejected drafts never alter a playing configuration', async () => {
  for (const bitrate of ['1', '30']) {
    const p = setup(); await p.login(); await choose(p, 'custom', 30, bitrate); await p.enable();
    await p.until(() => p.media('start').length, 'boundary starts');
    assert.equal(p.media('start')[0].body.bitrateMbps, Number(bitrate));
  }
  const p = setup({ limits: { maxCustomMbps: 3, productMaxCustomMbps: 500 } });
  await p.login(); await p.showHd();
  for (const invalid of ['', '0', '4', '31', '500', '-1', '1.5', '1e1', 'NaN']) {
    await choose(p, 'custom', 30, invalid);
    assert(p.el.desktopVideoApply.disabled);
    assert.equal(p.el.desktopVideoCustom.attributes['aria-invalid'], 'true');
    assert.equal(p.el.desktopVideoCustom.value, invalid, 'do not silently clamp a product-range request');
    await p.el.desktopVideoApply.fire('click');
    assert(p.displayed()); assert.equal(p.media('start').length, 1); assert.equal(p.media('close').length, 0);
  }
  assert.equal(p.el.desktopVideoCustom.max, '3');
  assert.match(p.el.desktopVideoCustomHint.textContent, /上限 3 Mbps.*500 Mbps 尚未开放/);
  p.el.desktopVideoCustomSlider.value = '2'; await p.el.desktopVideoCustomSlider.fire('input');
  assert.equal(p.el.desktopVideoCustom.value, '2');
  assert.equal(p.el.desktopVideoCustom.attributes['aria-invalid'], 'false');
  assert(!p.el.desktopVideoApply.disabled);
  for (const invalid of ['0', '500', '1.5', '1e1']) {
    const denied = setup(); await denied.login(); await choose(denied, 'custom', 30, invalid); await denied.enable();
    assert.equal(denied.media('start').length, 0);
    assert(!denied.el.desktopVideoEnabled.checked && !denied.el.controlEnabled.disabled);
  }
});

test('unsupported combinations are explicit, keep PNG safe and never silently change fixed FPS or bitrate', async () => {
  for (const override of [{ status: 422 }, { fps: 30 }, { bitrate: 2000000 }]) {
    const p = setup(); await p.login(); await choose(p, 'original', 144);
    if (override.status) p.onStart = () => json({ reason: 'unsupported_preset', details: KEY }, override.status);
    else p.onPoll = () => p.pollReply({ ...override });
    await p.enable();
    await p.until(() => p.media('close').length || (p.media('start').length && !p.el.desktopVideoEnabled.checked), 'unsupported combination terminates');
    await p.until(() => !p.el.controlEnabled.disabled, 'PNG safe baseline');
    assert.match(p.el.desktopVideoState.textContent, /不支持|未按所请求/);
    assert(!p.displayed() && !p.el.controlEnabled.checked);
    assert.equal(p.media('start').length, 1);
    assert.doesNotMatch(p.el.desktopVideoState.textContent, new RegExp(KEY));
  }
});

test('Apply is a fenced close -> fresh full same-screen PNG -> captured settings transaction; late old keys stay old', async () => {
  const p = setup(); await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
  const oldPoll = defer(); p.onPoll = () => oldPoll.promise;
  await p.advance(780);
  const oldResponse = p.pollReply({ viewReady: true, inputEpoch: 99 });
  await choose(p, 'clear', 60);
  assert.equal(p.media('start').length, 1); assert(p.displayed());
  assert.match(p.el.desktopVideoSettingsHint.textContent, /尚未应用/);
  const pngGate = defer(); p.onFrame = () => pngGate.promise;
  const closeGate = defer(); p.onClose = () => closeGate.promise;
  await p.el.desktopVideoApply.fire('click'); await p.flush();
  assert(!p.displayed() && !p.el.controlEnabled.checked);
  assert.equal(p.media('close')[0].body.key, KEY);
  p.onStart = () => json({ key: 'B'.repeat(32), state: 'starting', displayGeneration: 1 }, 202);
  p.onPoll = null;
  await p.advance(1500);
  assert.equal(p.media('start').length, 1, 'not until a newly painted full PNG');
  p.nativeActive = false;
  p.onFrame = null; pngGate.resolve(json(p.frame(true)));
  await p.until(() => p.media('start').length === 2 && p.video.srcObject, 'fresh PNG permits one restart');
  assert.equal(p.media('start')[1].body.quality, 'clear'); assert.equal(p.media('start')[1].body.fps, 60);
  oldPoll.resolve(oldResponse); closeGate.resolve(json({}));
  p.present(1000); await p.until(p.displayed, 'new media shown');
  assert.equal(p.media('start').length, 2);
  assert(p.media('poll').filter(call => call.body.key === 'B'.repeat(32)).length);
  assert(!p.el.controlEnabled.checked);
  await p.toggle('controlEnabled', true); await p.el.screen.fire('keydown', { code: 'KeyZ' });
  assert.equal(p.route('/api/input').at(-1).body.mediaKey, 'B'.repeat(32));
  assert.equal(p.route('/api/input').at(-1).body.mediaEpoch, 1, 'old epoch99 response never leaks into new media');
});

test('1.5-second presentation safety pause keeps the stream and polling; same-media recovery requires manual control', async () => {
  const p = setup(); await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
  const inflight = defer(); p.onInput = () => inflight.promise;
  await p.el.screen.fire('keydown', { code: 'KeyA' }); await p.el.screen.fire('keydown', { code: 'KeyB' });
  const before = p.media('poll').length, stream = p.video.srcObject;
  await p.advance(1700);
  assert(p.displayed() && p.video.srcObject === stream);
  assert(p.el.screenStack.classes.has('video-recovering'));
  assert(p.el.controlEnabled.disabled && !p.el.controlEnabled.checked);
  assert.match(p.el.desktopVideoState.textContent, /恢复中.*输入已释放/);
  assert.equal(p.media('close').length, 0);
  assert(p.media('poll').length > before);
  p.serverEpoch = 2;
  p.present(190); inflight.resolve(json({})); p.onInput = null;
  await p.until(() => !p.el.controlEnabled.disabled, 'fresh progress with new server epoch recovers view only');
  assert.equal(p.video.srcObject, stream); assert.equal(p.media('start').length, 1);
  assert(!p.el.controlEnabled.checked && !p.el.screenStack.classes.has('video-recovering'));
  assert.equal(p.route('/api/input').length, 1, 'old queued key B was discarded before recovery');
  await p.toggle('controlEnabled', true); await p.el.screen.fire('keydown', { code: 'KeyC' });
  assert.equal(p.route('/api/input').at(-1).body.mediaEpoch, 2);
});

test('runtime not-ready after 25 seconds does not reapply FIRST_VIEW startup timeout; server epoch changes fence queued input', async () => {
  const p = setup(); await p.login(); await p.showHd();
  await progress(p, 27, 90);
  await p.toggle('controlEnabled', true);
  const inflight = defer(); p.onInput = () => inflight.promise;
  await p.el.screen.fire('keydown', { code: 'KeyA' }); await p.el.screen.fire('keydown', { code: 'KeyB' });
  p.serverEpoch = 7;
  await p.advance(800); p.present(950);
  assert(p.displayed()); assert.equal(p.media('close').length, 0);
  assert(!p.el.controlEnabled.checked);
  inflight.resolve(json({})); p.onInput = null; await p.flush();
  assert.equal(p.route('/api/input').length, 1);
  p.onPoll = () => p.pollReply({ viewReady: false, recovering: true, inputEpoch: 0 });
  await p.advance(800); p.present(980); await p.advance(1700);
  assert(p.displayed() && !p.el.desktopVideoEnabled.disabled); assert.equal(p.media('close').length, 0);
  p.onPoll = null; p.present(1010); await p.until(() => !p.el.controlEnabled.disabled, 'recovered after original startup deadline');
  assert(!p.el.controlEnabled.checked);
});

test('transient polls retry only at 250/500ms; delayed responses do not renew input and never revive a stopped attempt', async () => {
  const p = setup(); await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
  let errors = 0;
  p.onPoll = () => ++errors <= 2 ? Promise.reject(new TypeError('offline private details')) : p.pollReply({ viewReady: true });
  const n = p.media('poll').length;
  await p.advance(760);
  assert(p.el.controlEnabled.disabled && !p.el.controlEnabled.checked);
  await p.advance(760);
  const retryCalls = p.media('poll').slice(n, n + 3);
  assert.equal(retryCalls.length, 3);
  assert.equal(retryCalls[1].at - retryCalls[0].at, 250);
  assert.equal(retryCalls[2].at - retryCalls[1].at, 500);
  assert.equal(p.media('close').length, 0);
  p.present(150); await p.until(() => !p.el.controlEnabled.disabled, 'poll recovery still needs a fresh acknowledged frame');
  const late = defer(); p.onPoll = () => late.promise;
  await p.advance(800); await p.advance(4300);
  assert(!p.displayed() && !p.video.srcObject, 'five seconds without an acknowledged poll ends the attempt');
  p.onPoll = null; late.resolve(p.pollReply({ viewReady: true, inputEpoch: 88 })); await p.flush();
  assert.equal(p.media('start').length, 1);
  assert(!p.el.desktopVideoEnabled.checked && !p.el.controlEnabled.checked);
});

test('poll auth/expiry/source errors never retry or silently reuse HD; malformed epochs stay PNG safe', async () => {
  for (const status of [401, 403, 410, 412]) {
    const p = setup(); await p.login(); p.onPoll = () => json({ reason: 'private', details: KEY }, status); await p.enable();
    await p.until(() => p.media('close').length, `status ${status} closes`); await p.advance(1600);
    assert.equal(p.media('poll').length, 1); assert.equal(p.media('start').length, 1);
    assert(!p.displayed() && !p.el.controlEnabled.checked);
  }
  for (const invalid of [{ viewReady: true, inputEpoch: 0 }, { viewReady: false, inputEpoch: 3 }, { inputEpoch: 1.2 }, { inputEpoch: -1 }]) {
    const p = setup(); await p.login(); p.onPoll = () => p.pollReply(invalid); await p.enable();
    await p.until(() => p.media('close').length, 'malformed epoch closes');
    assert.match(p.el.desktopVideoState.textContent, /输入代次无效/); assert(!p.displayed());
  }
});

test('actual inbound bytesReceived is shown separately from target, and statistics remain frozen after PNG fallback', async () => {
  const p = setup(); await p.login(); p.stats.bytesReceived = 10000; await p.showHd();
  for (let i = 1; i <= 12; i++) { p.stats.bytesReceived += 250000; await p.advance(500); p.present(90 + i * 15); }
  await p.toggle('statusOverlayEnabled', true);
  assert.match(p.el.statBitrate.textContent, /接收 [1-9][0-9]*\.[0-9]{2} Mbps · 目标 8 Mbps/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /实测 RTP 接收 .*非链路容量/);
  const last = p.el.desktopVideoDiagnostics.textContent;
  await p.toggle('desktopVideoEnabled', false); await p.advance(5000);
  assert.equal(p.el.desktopVideoDiagnostics.textContent, last);
});

function adaptive(p, quality = 'auto') {
  p.appliedTier = V2_LIMITS[`${quality}InitialTier`]; p.configRevision = 0; p.configState = 'applied'; p.queueAgeMs = 0;
  p.onPoll = (call) => p.pollReply({ viewReady: call.body.presented > 0, quality, tier: p.appliedTier,
    bitrate: V2_LIMITS[`${quality}BitratesBps`][p.appliedTier], pendingTier: p.pendingTier,
    configRevision: p.configRevision, configState: p.configState, queueAgeMs: p.queueAgeMs });
  p.onAdapt = (call) => {
    p.pendingTier = call.body.tier; p.configState = 'pending'; p.configRevision++;
    return json({ configRevision: p.configRevision, requestedTier: call.body.tier }, 202);
  };
  p.ackAdapt = (state = 'applied') => {
    if (state === 'applied') p.appliedTier = p.pendingTier;
    p.pendingTier = undefined; p.configState = state;
  };
  p.dynamic = async (seconds, { loss = 0, decoded = 15, fresh = 15 } = {}) => {
    for (let i = 0; i < seconds * 2; i++) {
      p.stats.packetsReceived = (p.stats.packetsReceived ?? 100) + 100;
      p.stats.packetsLost = (p.stats.packetsLost ?? 0) + loss;
      p.stats.framesDecoded = (p.stats.framesDecoded ?? 100) + decoded;
      p.freshSourceFrames = (p.freshSourceFrames ?? 100) + fresh;
      await p.advance(500); p.present(p.dynamicFrame = (p.dynamicFrame ?? 90) + 15);
    }
  };
}

test('v2 queue-only pacing never lowers; corroborated sustained pressure lowers with native ack and good frames raise cautiously', async () => {
  const p = setup({ limits: V2_LIMITS }); adaptive(p);
  await p.login(); await choose(p, 'auto'); await p.showHd(); await p.toggle('controlEnabled', true);
  const stream = p.video.srcObject;
  p.queueAgeMs = 150;
  await p.dynamic(7);
  assert.equal(p.media('adapt').length, 0, 'paced IDR queue age alone does not prove congestion or lower bitrate');
  await p.dynamic(4, { loss: 20 });
  assert.equal(p.media('adapt').length, 1, 'two sustained queue-plus-loss evidence windows can lower one tier');
  assert.deepEqual(p.media('adapt')[0].body, { op: 'adapt', key: KEY, tier: 3 });
  assert.equal(p.media('start').length, 1); assert.equal(p.media('close').length, 0);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /目标码率 4 Mbps/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /待编码器确认/);
  assert(p.el.controlEnabled.checked && p.video.srcObject === stream);
  await p.dynamic(6, { loss: 20 });
  assert.equal(p.media('adapt').length, 1, 'at most one pending native configuration');
  p.queueAgeMs = 0; p.ackAdapt();
  await p.dynamic(2);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /目标码率 2 Mbps/);
  await p.dynamic(12);
  assert.equal(p.media('adapt').length, 1, 'needs 15 seconds of sustained positive dynamic evidence');
  await p.dynamic(5);
  assert.equal(p.media('adapt').length, 2);
  assert.equal(p.media('adapt')[1].body.tier, 2);
  assert(p.media('adapt')[1].at - p.media('adapt')[0].at >= 10000);
  assert(p.el.controlEnabled.checked, 'bitrate-only adaptation does not force an unrelated input toggle');
  p.ackAdapt(); await p.dynamic(2);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /目标码率 4 Mbps/);
});

test('auto/economy use loss plus slow decode only jointly, reject unknown capacity probes, and honor cooldown/native rejection', async () => {
  const p = setup({ limits: V2_LIMITS }); adaptive(p, 'economy');
  await p.login(); await choose(p, 'economy'); await p.showHd();
  p.queueAgeMs = undefined;
  await p.dynamic(18, { decoded: 0, fresh: 0 });
  assert.equal(p.media('adapt').length, 0, 'slow or unknown progress without corroborating loss is not capacity evidence');
  await p.dynamic(4, { loss: 20, decoded: 0, fresh: 0 });
  assert.equal(p.media('adapt').length, 1);
  assert.equal(p.media('adapt')[0].body.tier, 2);
  const firstAt = p.media('adapt')[0].at;
  p.ackAdapt('rejected'); await p.dynamic(12, { loss: 20, decoded: 0, fresh: 0 });
  assert.equal(p.media('adapt').length, 1, 'same rejected tier is not retried in a loop');
  assert.match(p.el.desktopVideoDiagnostics.textContent, /拒绝自动档位调整.*保留上次批准目标/);
  assert.match(p.el.desktopVideoDiagnostics.textContent, /目标码率 1.5 Mbps/);
  assert(p.media('adapt')[0].at >= firstAt);
  await p.dynamic(20, { decoded: 15, fresh: 0 });
  assert.equal(p.media('adapt').length, 1, 'no upshift without genuinely new source-frame evidence');
  const fixed = setup({ limits: V2_LIMITS });
  await fixed.login(); await fixed.showHd(); fixed.onPoll = call => fixed.pollReply({ viewReady: call.body.presented > 0, queueAgeMs: 300 });
  await progress(fixed, 10, 90);
  assert.equal(fixed.media('adapt').length, 0, 'fixed HD never secretly becomes a lower bitrate');
});

test('adapt configuration revisions and stopped attempts ignore late apply responses', async () => {
  const p = setup({ limits: V2_LIMITS }); adaptive(p);
  const delayed = defer();
  p.onAdapt = () => delayed.promise;
  await p.login(); await choose(p, 'auto'); await p.showHd(); p.queueAgeMs = 200;
  await p.dynamic(7, { loss: 20 });
  assert.equal(p.media('adapt').length, 1);
  await p.dynamic(6);
  assert.equal(p.media('adapt').length, 1, 'old applied revision0 polls cannot settle an in-flight revision');
  await p.hide(true);
  delayed.resolve(json({ configRevision: 3, requestedTier: 3 }, 202)); await p.flush();
  await p.hide(false); await p.advance(2000);
  assert(!p.video.srcObject && !p.displayed());
  assert.equal(p.media('start').length, 1);
  assert.equal(p.media('adapt').length, 1);
});

test('terminal video_stalled allows exactly one lower auto/economy attempt only after a fresh same-lease full PNG', async () => {
  for (const quality of ['auto', 'economy']) {
    const p = setup({ limits: V2_LIMITS });
    await p.login(); await choose(p, quality); await p.showHd();
    const gate = defer(); p.onFrame = () => gate.promise;
    p.onPoll = () => p.pollReply({ state: 'failed', reason: 'video_stalled' });
    await p.until(() => p.media('close').length, 'terminal video stall');
    await p.advance(1000);
    assert.equal(p.media('start').length, 1, 'stall retry cannot reuse a previously shown PNG');
    p.onFrame = null; p.onPoll = null; gate.resolve(json(p.frame(true)));
    await p.until(() => p.media('start').length === 2 && p.video.srcObject, 'one bounded lower-tier retry');
    assert.equal(p.media('start')[1].body.tier, V2_LIMITS[`${quality}InitialTier`] + 1);
    assert.equal(p.media('start')[1].request.headers['X-Session-Id'], 'lease-1');
    p.present(900); await p.until(p.displayed, 'lower-tier view');
    assert(!p.el.controlEnabled.checked);
    p.onPoll = () => p.pollReply({ state: 'failed', reason: 'video_stalled' });
    await p.until(() => !p.displayed() && !p.el.controlEnabled.disabled, 'second stall remains PNG');
    await p.advance(2000); assert.equal(p.media('start').length, 2, 'no infinite auto-restart loop');
  }
});

test('pending Apply or stall retries are canceled by user stop, hidden, privacy, display, network, or newer draft boundaries', async () => {
  for (const boundary of ['stop', 'hidden', 'privacy', 'display', 'network', 'draft']) {
    const p = setup({ limits: V2_LIMITS });
    await p.login(); await choose(p, 'auto'); await p.showHd();
    const gate = defer(); p.onFrame = () => gate.promise;
    p.onPoll = () => p.pollReply({ state: 'failed', reason: 'video_stalled' });
    await p.until(() => p.media('close').length, `${boundary}: retry queued`);
    if (boundary === 'stop') await p.toggle('desktopVideoEnabled', false);
    if (boundary === 'hidden') await p.hide(true);
    if (boundary === 'privacy') {
      p.onPrivacy = () => { p.privacy = { ...p.privacy, state: 'on', revision: 2 }; return json({ privacy: p.privacy }); };
      await p.toggle('privacyEnabled', true); await p.flush();
    }
    if (boundary === 'display') { p.status = displayStatus(2, 'two'); p.serverGeneration = 2; await p.el.statusButton.fire('click'); await p.flush(); }
    if (boundary === 'network') { p.onStatus = () => json({}, 401); await p.el.statusButton.fire('click'); await p.flush(); }
    if (boundary === 'draft') await choose(p, 'clear', 60);
    p.onPoll = null; p.onFrame = null; p.nativeActive = false;
    gate.resolve(json(p.frame(true))); await p.flush();
    if (boundary === 'hidden') await p.hide(false);
    await p.advance(6000);
    assert.equal(p.media('start').length, 1, `${boundary}: no automatic reenable across a hard boundary`);
    assert(!p.el.controlEnabled.checked);
  }
});

test('0.5/1/3-second presentation pauses and a 3-second signaling delay recover in place, not through fresh HD starts', async () => {
  for (const ms of [500, 1000, 3000]) {
    const p = setup(); await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
    const stream = p.video.srcObject;
    await p.advance(ms);
    if (ms >= 1500) assert(!p.el.controlEnabled.checked && p.el.controlEnabled.disabled);
    assert(p.video.srcObject === stream && p.displayed());
    p.present(90 + Math.round(ms * .03));
    await p.until(() => !p.el.controlEnabled.disabled, 'presentation resumes with acknowledged progress');
    assert.equal(p.media('start').length, 1); assert.equal(p.media('close').length, 0);
    if (ms >= 1500) assert(!p.el.controlEnabled.checked);
  }
  const p = setup(); await p.login(); await p.showHd(); await p.toggle('controlEnabled', true);
  const gate = defer(); p.onPoll = () => gate.promise;
  await p.advance(800);
  for (let i = 1; i <= 6; i++) { await p.advance(500); p.present(90 + i * 15); }
  assert(p.displayed() && !p.el.controlEnabled.checked);
  p.onPoll = null; gate.resolve(p.pollReply({ viewReady: true })); await p.flush();
  assert(p.el.controlEnabled.disabled, 'old delayed poll cannot independently re-authorize current input');
  p.present(200); await p.until(() => !p.el.controlEnabled.disabled, 'new poll of new progress recovers');
  assert.equal(p.media('start').length, 1); assert.equal(p.media('close').length, 0);
  assert(!p.el.controlEnabled.checked);
});

test('third transient poll failure ends the bounded retry sequence and an auth failure aborts it immediately', async () => {
  for (const status of [503, 'network', 401]) {
    const p = setup(); await p.login(); await p.showHd();
    let calls = 0;
    p.onPoll = () => {
      calls++;
      if (status === 'network') return Promise.reject(new TypeError('untrusted'));
      return json({}, status === 401 && calls === 1 ? 503 : status);
    };
    const before = p.media('poll').length;
    await p.until(() => p.media('close').length, 'bounded failed polls return to PNG');
    assert.equal(p.media('poll').length - before, status === 401 ? 2 : 3);
    await p.advance(2000);
    assert.equal(p.media('start').length, 1); assert(!p.el.controlEnabled.checked);
  }
});

test('unknown or malformed v2 ladders never submit a mismapped automatic target; invalid server custom caps fail closed', async () => {
  for (const limits of [{ ...V2_LIMITS, autoBitratesBps: [4000000, 8000000] }, { ...V2_LIMITS, autoInitialTier: 9 },
    { ...V2_LIMITS, economyBitratesBps: null }, { ...V2_LIMITS, protocolVersion: 3 }]) {
    const p = setup({ limits }); await p.login(); await choose(p, 'auto'); await p.enable();
    assert.equal(p.media('start').length, 0); assert(!p.el.desktopVideoEnabled.checked);
    assert.match(p.el.desktopVideoState.textContent, /能力信息无效/);
  }
  for (const cap of [0, -1, 1.5, '30']) {
    const p = setup({ limits: { maxCustomMbps: cap } }); await p.login(); await choose(p, 'custom', 30, '1'); await p.enable();
    assert.equal(p.media('start').length, 0);
  }
});

test('send budget, sender, control and configuration timeouts retain distinct safe reasons and never silently change fixed targets', async () => {
  for (const [reason, pattern] of [['send_budget_exceeded', /发送预算.*提高码率/], ['sender_stalled', /发送器停止提交/],
    ['control_failed', /控制通道失败/], ['configuration_timeout', /时限内确认编码器配置/]]) {
    const p = setup({ limits: V2_LIMITS }); await p.login(); await choose(p, 'hd', 60);
    p.onPoll = () => p.pollReply({ state: 'failed', reason }); await p.enable();
    await p.until(() => p.media('close').length && !p.el.controlEnabled.disabled, 'specific native terminal reason');
    assert.match(p.el.desktopVideoState.textContent, pattern);
    assert.equal(p.media('start').length, 1); assert.equal(p.media('adapt').length, 0); assert(!p.el.controlEnabled.checked);
  }
});

test('packaged physical path ceiling is visible but higher FPS remains an unverified request, never an achieved label', async () => {
  const p = setup({ limits: { ...V2_LIMITS, physicalMaxFps: 30, highFpsHardwareVerified: false } });
  await p.login(); await choose(p, 'economy', 144);
  assert.match(p.el.desktopVideoSettingsHint.textContent, /物理发送路径声明上限 30 fps.*不是实测达标或显示器刷新率.*更高请求尚未验证/);
  p.onStart = () => json({ reason: 'unsupported_preset' }, 422);
  await p.enable(); await p.until(() => p.media('start').length && !p.el.desktopVideoEnabled.checked, 'native rejects unsupported fixed FPS');
  assert.equal(p.media('start')[0].body.fps, 144);
  assert.match(p.el.desktopVideoState.textContent, /不支持这组画质和帧率/);
  assert.match(p.el.streamModeText.textContent, /PNG/);
  assert.doesNotMatch(p.el.desktopVideoState.textContent, /144.*达标|144.*实测/);
});

test('actual encoder diagnostics require this media poll whitelist, never packaged capability labels or arbitrary strings', async () => {
  for (const [encoder, label] of [['software-mf', '软件MF'], ['hardware-mf', '硬件MF'], [undefined, null],
    ['__proto__', null], ['toString', null], [KEY, null]]) {
    const p = setup({ limits: { ...V2_LIMITS, encoder: 'hardware-mf', physicalMaxFps: 144, performanceVerified: false } });
    await p.login();
    assert.doesNotMatch(p.el.desktopVideoDiagnostics.textContent ?? '', /本轮实际编码器|硬件MF/);
    p.onPoll = call => p.pollReply({ viewReady: call.body.presented > 0, encoder });
    await p.showHd();
    const diagnostics = p.el.desktopVideoDiagnostics.textContent;
    if (label) assert.match(diagnostics, new RegExp(`本轮实际编码器 ${label}（Windows 原生确认，不代表目标帧率已达标）`));
    else assert.doesNotMatch(diagnostics, /本轮实际编码器|软件MF|硬件MF/);
    assert.doesNotMatch(diagnostics, /__proto__|toString|\[object Object\]/);
    assert.doesNotMatch(diagnostics, new RegExp(KEY));
    assert.match(diagnostics, /30 fps（目标，未作达标承诺）/);
  }
});
