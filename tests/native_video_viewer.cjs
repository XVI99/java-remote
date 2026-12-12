'use strict';
// No network or browser: run the exact page script against a virtual clock, DOM and WebRTC primitives.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');

const web = join(__dirname, '../src/main/resources/web');
const html = readFileSync(join(web, 'native-video-check.html'), 'utf8');
const script = readFileSync(join(web, 'native-video-check.js'), 'utf8');
const css = readFileSync(join(web, 'native-video-check.css'), 'utf8');
const IP = '100.64.9.5', CODE = '028953', KEY = 'A'.repeat(31) + '_', NEXT_KEY = 'B'.repeat(31) + '-';
const H264 = 'packetization-mode=1;level-asymmetry-allowed=1;profile-level-id=42e01f';
const candidate = (id, ip, { protocol = 'udp', type = 'host', port = 49200, component = 1 } = {}) =>
  `a=candidate:${id} ${component} ${protocol} 2122260223 ${ip} ${port} typ ${type}`;
const sdp = (direction, extras = [], { fmtp = H264, payloads = '102' } = {}) => [
  'v=0', 'o=- 1 1 IN IP4 127.0.0.1', 's=-', 't=0 0', 'a=group:BUNDLE 0', `m=video 9 UDP/TLS/RTP/SAVPF ${payloads}`,
  'c=IN IP4 0.0.0.0', 'a=mid:0', 'a=rtcp-mux', 'a=ice-ufrag:abcd', 'a=ice-pwd:0123456789abcdefghijkl',
  `a=fingerprint:sha-256 ${Array(32).fill('12').join(':')}`, `a=setup:${direction === 'recvonly' ? 'actpass' : 'active'}`,
  `a=${direction}`, 'a=rtpmap:102 H264/90000',
  `a=fmtp:102 ${fmtp}`, ...extras, ''
].join('\r\n');
const reply = (status, value) => ({ status, json: async () => value });
const ready = (sdpText = sdp('sendonly', [candidate('1', IP)])) => ({ state: 'connecting', sdp: sdpText, encoded: 0, submitted: 0 });
const defer = () => {
  let resolve;
  const promise = new Promise(r => { resolve = r; });
  return { promise, resolve };
};
const turn = () => new Promise(resolve => setImmediate(resolve));

function events(obj = {}) {
  const handlers = new Map();
  return Object.assign(obj, {
    addEventListener(type, callback) { handlers.set(type, callback); },
    removeEventListener(type, callback) { if (handlers.get(type) === callback) handlers.delete(type); },
    emit(type, ...args) { handlers.get(type)?.(...args); }
  });
}

function setup(options = {}) {
  const widgets = Object.fromEntries(['receive', 'code', 'start', 'stop', 'play', 'result', 'preview', 'details', 'diagnostic'].map(id =>
    [id, events({ hidden: true, disabled: false, textContent: '', value: '' })]));
  const window = events(), calls = [], peers = [], timers = new Map(), frameCallbacks = new Map();
  let now = 0, seq = 0, playCalls = 0, source = null;
  let stats = { ice: 'new', peer: 'new', dtls: 'new', packets: 0, frames: 0 };
  const native = { ...ready() };
  const video = Object.assign(widgets.preview, {
    paused: true, currentTime: 0, videoWidth: 0, readyState: 0, muted: false,
    play() {
      playCalls++;
      assert.ok(this.srcObject && this.muted);
      if (options.autoplayBlocked && playCalls === 1) return Promise.reject({ name: 'NotAllowedError', message: `raw ${KEY}` });
      this.paused = false;
      return Promise.resolve();
    },
    pause() { this.paused = true; }
  });
  Object.defineProperty(video, 'srcObject', {
    get: () => source,
    set(value) { source = value; video.currentTime = video.videoWidth = video.readyState = 0; video.error = null; }
  });
  if (options.frameCallbacks !== false) {
    video.requestVideoFrameCallback = (callback) => { frameCallbacks.set(++seq, callback); return seq; };
    video.cancelVideoFrameCallback = (id) => frameCallbacks.delete(id);
  }

  class Peer {
    constructor(config) {
      assert.equal(config.iceServers.length, 0);
      peers.push(this);
      this.iceGatheringState = options.gathering ? 'gathering' : 'complete';
      this.trace = [];
      Object.assign(this, events());
    }
    get iceConnectionState() { return this.closed ? 'closed' : stats.ice; }
    get connectionState() { return this.closed ? 'closed' : stats.peer; }
    addTransceiver(kind, { direction }) {
      assert.equal(kind, 'video');
      assert.equal(direction, 'recvonly');
      assert.equal(this.trace.length, 0);
      this.trace.push('recvonly');
      return options.preferences === false ? {} : { setCodecPreferences: codecs => { this.codecs = [...codecs]; } };
    }
    async createOffer() { return { type: 'offer', sdp: options.offer ?? sdp('recvonly') }; }
    async setLocalDescription(description) { this.localDescription = description; }
    async setRemoteDescription(description) {
      assert.equal(description.type, 'answer');
      assert.doesNotMatch(description.sdp, /(?:candidate|remote-candidates):|end-of-candidates|a=rtcp:|203\.0\.113/);
      assert.match(description.sdp, /a=sendonly/);
      this.trace.push('base');
      this.remoteDescription = description;
      this.ontrack?.({ track: { kind: 'video' } });
    }
    async addIceCandidate(init) {
      assert.ok(this.remoteDescription && !this.closed);
      assert.ok(init === null || init.sdpMLineIndex === 0);
      const value = init === null ? null : init.candidate;
      this.trace.push(value);
      return options.addCandidate?.(value);
    }
    async getStats() {
      return new Map([
        ['in', { type: 'inbound-rtp', mediaType: 'video', packetsReceived: stats.packets, framesDecoded: stats.frames,
          codecId: 'codec', transportId: 'transport' }],
        ['codec', { mimeType: stats.codec }], ['transport', { type: 'transport', dtlsState: stats.dtls }]
      ]);
    }
    close() { this.closed = true; }
  }

  runInNewContext(script, {
    document: { getElementById: id => widgets[id] }, window, location: { hostname: options.host ?? IP },
    RTCPeerConnection: options.rtc === false ? undefined : Peer,
    RTCRtpReceiver: { getCapabilities: () => ({ codecs: [
      { mimeType: 'video/H264', sdpFmtpLine: 'packetization-mode=1;profile-level-id=640c1f' },
      { mimeType: 'video/H264', sdpFmtpLine: 'packetization-mode=0;profile-level-id=42e01f' },
      { mimeType: 'video/H264', sdpFmtpLine: 'packetization-mode=1;profile-level-id=42e00a' },
      { mimeType: 'video/H264', sdpFmtpLine: H264 },
      { mimeType: 'video/H264', sdpFmtpLine: 'packetization-mode=1' },
      { mimeType: 'video/VP8' }
    ] }) },
    MediaStream: class { constructor(tracks) { assert.equal(tracks.length, 1); assert.equal(tracks[0].kind, 'video'); } },
    AbortController, performance: { now: () => now },
    setTimeout(fn, ms) { timers.set(++seq, [now + ms, fn]); return seq; },
    clearTimeout(id) { timers.delete(id); },
    fetch(url, request) {
      const payload = JSON.parse(request.body);
      calls.push({ url, request, payload });
      const override = options.respond?.(payload);
      if (override !== undefined) return Promise.resolve(override);
      if (payload.op === 'start') return Promise.resolve(reply(202, { key: KEY, state: 'starting' }));
      if (payload.op === 'poll') return Promise.resolve(reply(200, { ...native }));
      return Promise.resolve(reply(204));
    }
  });

  return {
    widgets, video, peers, native, calls,
    get text() { return `${widgets.result.textContent}\n${widgets.diagnostic.textContent}`; },
    get playCalls() { return playCalls; }, get pending() { return timers.size + frameCallbacks.size; },
    payloads(op) { return calls.filter(c => c.payload.op === op).map(c => c.payload); },
    measure(values) { stats = { ...stats, ...values }; },
    async submit(code = CODE) { let prevented = false; widgets.code.value = code;
      widgets.receive.emit('submit', { preventDefault: () => { prevented = true; } }); assert.ok(prevented); await turn(); },
    async click(id) { widgets[id].emit('click'); await turn(); },
    async pagehide() { window.emit('pagehide'); await turn(); },
    frame(presented, currentTime) {
      video.readyState = 3; video.videoWidth = 640; video.currentTime = currentTime;
      const first = frameCallbacks.entries().next().value;
      if (first) { const [id, fn] = first; frameCallbacks.delete(id); fn(now, { presentedFrames: presented }); }
      video.emit('loadeddata');
    },
    async advance(ms) {
      const until = now + ms;
      for (;;) {
        const next = [...timers].filter(([, [when]]) => when <= until).sort((a, b) => a[1][0] - b[1][0])[0];
        if (!next) break;
        const [id, [when, fn]] = next;
        now = when; timers.delete(id); fn(); await turn();
      }
      now = until;
      await turn();
    }
  };
}

function expectNoSecrets(client) {
  assert.doesNotMatch(client.text, /v=0|a=(?:candidate|ice-)|m=video|(?:\d{1,3}\.){3}\d{1,3}|\.local|[\w-]{32}/);
  assert.doesNotMatch(client.text, new RegExp(CODE));
}

function expectRequestPolicy(client) {
  for (const { url, request, payload } of client.calls) {
    assert.equal(url, '/api/native-video-check');
    assert.equal(request.method, 'POST');
    assert.deepEqual({ ...request.headers }, { 'Content-Type': 'application/json', 'X-Remote-Browser': '1' });
    assert.equal(request.mode, 'same-origin');
    assert.equal(request.credentials, 'omit');
    assert.equal(request.redirect, 'error');
    assert.equal(request.referrerPolicy, 'same-origin');
    assert.equal(request.cache, 'no-store');
    assert.equal(Boolean(request.keepalive), payload.op === 'close');
    assert.deepEqual(Object.keys(payload).sort(), payload.op === 'start' ? ['code', 'op', 'sdp'] : ['key', 'op']);
    if (payload.op === 'close') assert.equal(request.signal, undefined);
  }
}

test('dedicated Chinese receive-only markup has an inline muted player and 48px controls', () => {
  assert.match(html, /giantsRemote · Native · 仅测试/);
  assert.match(html, /Windows：在 giantsRemote 启动器点「原生视频自检」/);
  assert.match(html, /<input[^>]*inputmode="numeric"[^>]*maxlength="6"/);
  assert.match(html, /<video[^>]*autoplay muted playsinline/);
  assert.match(html, /点按播放/);
  assert.doesNotMatch(html, /<iframe|<canvas|<textarea|https?:|["'](?:app\.js|webrtc-check\.js)/i);
  assert.doesNotMatch(script, /getUserMedia|getDisplayMedia|captureStream|createDataChannel|stuns?:|turns?:|console\./i);
  assert.match(css, /min-height: 48px/);
});

test('candidate-free offer, prioritized H264, filtered complete answer, and actual playback metrics', async () => {
  const offer = sdp('recvonly', [candidate('1', 'ipad-hidden.local'), candidate('2', '192.168.2.3'), 'a=end-of-candidates'])
    .replace('0.0.0.0', '203.0.113.55');
  const valid = candidate('7', IP), answer = sdp('sendonly', [
    candidate('2', '100.64.9.7'), candidate('3', '100.128.2.7'), candidate('4', IP, { type: 'srflx' }),
    candidate('5', IP, { protocol: 'tcp' }), candidate('6', IP, { component: 2 }), candidate('8', 'server.local'),
    candidate('9', IP, { port: 0 }), valid + ' raddr 203.0.113.22 rport 9', valid,
    'a=remote-candidates:1 203.0.113.66 4451', 'a=rtcp:9 IN IP4 203.0.113.66'
  ]).replace('0.0.0.0', '203.0.113.22');
  const client = setup({ offer });
  Object.assign(client.native, ready(answer));
  await client.submit();
  assert.equal(client.payloads('start').length, 1);
  assert.equal(client.payloads('start')[0].code, CODE);
  assert.match(client.payloads('start')[0].sdp, /a=recvonly/);
  assert.doesNotMatch(client.payloads('start')[0].sdp, /candidate|\.local|192\.168|203\.0\.113/);
  assert.deepEqual(client.peers[0].codecs.map(c => c.sdpFmtpLine), [H264, 'packetization-mode=1']);
  assert.deepEqual(client.peers[0].trace, ['recvonly', 'base', valid.slice(2), null]);
  assert.equal(client.widgets.code.value, '');
  assert.equal(client.widgets.code.disabled, true);
  assert.match(client.text, /ICE new.*实际编码 —/);
  assert.match(client.text, /接纳 1 \/ 1 个（不代表 ICE 已选中路径）/);
  assert.doesNotMatch(client.text, /正在播放/);
  expectNoSecrets(client);

  client.measure({ ice: 'connected', peer: 'connected', dtls: 'connected', frames: 7, packets: 21, codec: 'video/H264' });
  client.frame(6, 0.6);
  Object.assign(client.native, { state: 'connected', encoded: 9, submitted: 8 });
  await client.advance(900);
  assert.equal(client.peers[0].trace.length, 4, 'poll can repeat the same held answer without renegotiation');
  assert.match(client.text, /正在播放原生测试画面/);
  assert.match(client.text, /ICE connected \/ DTLS connected \/ 媒体 connected · 实际编码 H\.264/);
  assert.match(client.text, /接收 21 包 \/ 解码 7 帧 \/ 呈现 6 帧/);
  assert.match(client.text, /播放 0\.6 秒 · 已用时 0\.9 秒/);
  assert.match(client.text, /Windows 原生：connected · 编码 9 帧 \/ 提交 8 帧/);

  client.native.state = 'disconnected';
  await client.advance(900);
  assert.match(client.text, /Windows 原生：disconnected/);
  assert.equal(client.widgets.stop.disabled, false);
  Object.assign(client.native, { state: 'finished', encoded: 15, submitted: 14 });
  await client.advance(900);
  assert.match(client.text, /原生发送已结束.*iPad 曾显示/);
  assert.match(client.text, /finished · 编码 15 帧 \/ 提交 14 帧/);
  assert.match(client.text, /接收 21 包/);
  assert.equal(client.video.srcObject, null);
  assert.equal(client.pending, 0);
  assert.equal(client.peers[0].closed, true);
  assert.deepEqual(client.payloads('close'), [{ op: 'close', key: KEY }]);
  expectNoSecrets(client);
  expectRequestPolicy(client);
});

test('autoplay block keeps a tap target after decoded frames; total limit is independent', async () => {
  const client = setup({ autoplayBlocked: true, frameCallbacks: false });
  await client.submit();
  assert.equal(client.playCalls, 1);
  assert.equal(client.widgets.play.hidden, false);
  assert.match(client.text, /未自动播放/);
  client.measure({ ice: 'connected', peer: 'connected', dtls: 'connected', frames: 2, packets: 6, codec: 'video/H264' });
  await client.advance(30000);
  assert.match(client.text, /已解码，但尚未播放/);
  assert.equal(client.widgets.play.hidden, false);
  assert.equal(client.payloads('close').length, 0);
  await client.click('play');
  client.frame(2, 0.4);
  assert.match(client.text, /正在播放原生测试画面/);
  assert.equal(client.playCalls, 2);
  assert.equal(client.widgets.play.hidden, true);
  await client.advance(65000);
  assert.match(client.text, /达到总时限.*诊断已保留/);
  assert.match(client.text, /解码 2 帧/);
  assert.equal(client.pending, 0);
  assert.equal(client.payloads('close').length, 1);
  expectNoSecrets(client);
});

test('no ICE, no first decoded frame, and explicit decoder error are different diagnoses', async () => {
  const noIce = setup(), noDecoded = setup(), decoderError = setup();
  await Promise.all([noIce.submit(), noDecoded.submit(), decoderError.submit()]);
  noDecoded.measure({ ice: 'completed', peer: 'connected', dtls: 'connected', packets: 12, frames: 0 });
  Object.assign(noDecoded.native, { encoded: 15, submitted: 15 });
  await Promise.all([noIce.advance(30000), noDecoded.advance(30000)]);
  assert.match(noIce.text, /等待首帧超时。iPad 尚未建立 ICE 媒体连接。 诊断已保留/);
  assert.match(noIce.text, /ICE new/);
  assert.match(noDecoded.text, /收到视频包，但还没有解码出画面/);
  assert.match(noDecoded.text, /提交 15 帧.*\n.*ICE completed/);
  assert.match(noDecoded.text, /接收 12 包 \/ 解码 0 帧/);
  for (const client of [noIce, noDecoded]) {
    assert.equal(client.widgets.details.hidden, false);
    assert.equal(client.video.srcObject, null);
    assert.equal(client.payloads('close').length, 1);
    assert.equal(client.pending, 0);
  }
  decoderError.video.error = { code: 3, message: 'raw failure' };
  decoderError.video.emit('error');
  assert.match(decoderError.text, /播放器报告视频解码失败/);
  assert.doesNotMatch(decoderError.text, /raw failure|等待首帧超时/);
  assert.equal(decoderError.payloads('close').length, 1);
});

test('bounded ICE gathering with Safari without codec preferences, and loopback only at the exact host', async () => {
  const localTailnet = candidate('3', '100.127.1.2');
  const client = setup({ host: '127.0.0.1', gathering: true, preferences: false,
    offer: sdp('recvonly', [candidate('1', '127.0.0.1'), candidate('2', '100.128.1.2'), localTailnet,
      'a=rtpmap:111 VP8/90000'], { payloads: '111 102' }) });
  const loopback = candidate('4', '127.0.0.1');
  Object.assign(client.native, ready(sdp('sendonly', [candidate('5', '127.0.0.2'), candidate('6', IP), loopback])));
  await client.submit();
  assert.equal(client.calls.length, 0);
  await client.advance(1200);
  assert.match(client.payloads('start')[0].sdp, /127\.0\.0\.1 49200 typ host/);
  assert.match(client.payloads('start')[0].sdp, /100\.127\.1\.2 49200 typ host/);
  assert.doesNotMatch(client.payloads('start')[0].sdp, /100\.128/);
  assert.deepEqual(client.peers[0].trace, ['recvonly', 'base', loopback.slice(2), null]);
  await client.pagehide();
  assert.match(client.text, /已离开页面/);
  assert.equal(client.pending, 0);
  expectRequestPolicy(client);

  const nonNumeric = setup({ host: 'launcher.example.local' });
  await nonNumeric.submit();
  assert.equal(nonNumeric.calls.length, 0);
  assert.match(nonNumeric.text, /Tailscale IPv4 地址/);
  const incompatible = setup({ offer: sdp('recvonly', [], { fmtp: 'packetization-mode=0' }) });
  await incompatible.submit();
  assert.equal(incompatible.calls.length, 0);
  assert.match(incompatible.text, /H\.264 受限基线/);
});

test('unsafe and rejected remote candidates are not interpreted as a selected route', async () => {
  const wrongHost = setup();
  Object.assign(wrongHost.native, ready(sdp('sendonly', [candidate('1', '127.0.0.1'), candidate('2', '100.64.9.6')])));
  await wrongHost.submit();
  assert.deepEqual(wrongHost.peers[0].trace, ['recvonly']);
  assert.match(wrongHost.text, /未提供与本页地址一致的私网 UDP 候选/);
  assert.equal(wrongHost.payloads('close').length, 1);
  expectNoSecrets(wrongHost);
  const rejected = setup({ addCandidate() { throw Error(`candidate IP ${IP}`); } });
  await rejected.submit();
  assert.deepEqual(rejected.peers[0].trace, ['recvonly', 'base', candidate('1', IP).slice(2)]);
  assert.match(rejected.text, /接纳 0 \/ 1 个（不代表 ICE 已选中路径）/);
  expectNoSecrets(rejected);
  await rejected.click('stop');
});

test('status codes and terminal state failures use safe messages and keep the last counters', async () => {
  for (const [status, hint] of [[400, /未接受本次视频协商/], [404, /测试码无效、已使用/], [410, /已过期/], [429, /过于频繁/]]) {
    const client = setup({ respond: () => reply(status, { error: `${CODE} ${KEY} ${IP} v=0` }) });
    await client.submit();
    assert.match(client.text, hint);
    assert.equal(client.widgets.start.disabled, false);
    assert.equal(client.payloads('close').length, 0);
    expectNoSecrets(client);
  }
  const client = setup();
  await client.submit();
  Object.assign(client.native, { state: 'failed', reason: `raw ${KEY} ${IP}`, encoded: 3, submitted: 2 });
  await client.advance(900);
  assert.match(client.text, /Windows 原生自检失败/);
  assert.match(client.text, /failed · 编码 3 帧 \/ 提交 2 帧/);
  expectNoSecrets(client);
  const invalid = setup();
  await invalid.submit('1234');
  assert.match(invalid.text, /6 位数字/);
  assert.equal(invalid.calls.length, 0);
});

test('malformed or non-video signaling is rejected without losing the last valid metrics', async () => {
  for (const answer of [sdp('recvonly', [candidate('1', IP)]), sdp('sendonly', [candidate('2', IP), 'm=audio 9 UDP/TLS/RTP/SAVPF 111'])]) {
    const client = setup();
    Object.assign(client.native, ready(answer));
    await client.submit();
    assert.match(client.text, /不符合单路 H\.264 自检格式/);
    assert.deepEqual(client.peers[0].trace, ['recvonly']);
    assert.equal(client.payloads('close').length, 1);
    expectNoSecrets(client);
  }
  const client = setup();
  Object.assign(client.native, { encoded: 11, submitted: 7 });
  await client.submit();
  Object.assign(client.native, { state: 'finished', encoded: -1, submitted: `raw ${KEY}` });
  await client.advance(900);
  assert.match(client.text, /自检状态格式无效/);
  assert.match(client.text, /编码 11 帧 \/ 提交 7 帧/);
  assert.equal(client.payloads('close').length, 1);
  expectNoSecrets(client);
});

test('stop and restart fence a late start key, an aborted poll, and an in-flight candidate', async () => {
  const lateStart = defer(), stalePoll = defer();
  let starts = 0;
  const client = setup({ respond({ op, key }) {
    if (op === 'start') return ++starts === 1 ? lateStart.promise : reply(202, { key: NEXT_KEY, state: 'starting' });
    if (op === 'poll' && key === NEXT_KEY) return stalePoll.promise;
  } });
  await client.submit();
  await client.click('stop');
  assert.equal(client.pending, 0);
  await client.submit();
  const beforeOldStart = client.text;
  lateStart.resolve(reply(202, { key: KEY, state: 'starting' }));
  await turn();
  assert.equal(client.text, beforeOldStart);
  assert.deepEqual(client.payloads('close'), [{ op: 'close', key: KEY }]);
  const poll = client.calls.find(c => c.payload.op === 'poll');
  assert.equal(poll.request.signal.aborted, false);
  await client.pagehide();
  assert.equal(poll.request.signal.aborted, true);
  const stopped = client.text;
  stalePoll.resolve(reply(200, ready()));
  await turn();
  assert.equal(client.text, stopped);
  assert.deepEqual(client.peers.map(p => p.trace), [['recvonly'], ['recvonly']]);
  assert.deepEqual(client.payloads('close').map(x => x.key), [KEY, NEXT_KEY]);
  assert.equal(client.pending, 0);
  expectRequestPolicy(client);

  const add = defer();
  const other = setup({ addCandidate: () => add.promise });
  Object.assign(other.native, ready(sdp('sendonly', [candidate('1', IP), candidate('2', IP, { port: 49201 })])));
  await other.submit();
  await other.click('stop');
  add.resolve();
  await turn();
  assert.deepEqual(other.peers[0].trace, ['recvonly', 'base', candidate('1', IP).slice(2)]);
  assert.equal(other.pending, 0);
  assert.equal(other.payloads('close').length, 1);
});
