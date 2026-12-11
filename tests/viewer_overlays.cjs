'use strict';
// Deterministic Node VM tests. No real browser, desktop, or listener is started.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const web = path.join(__dirname, '../src/main/resources/web');
const html = fs.readFileSync(path.join(web, 'index.html'), 'utf8');
const css = fs.readFileSync(path.join(web, 'style.css'), 'utf8');
const app = fs.readFileSync(path.join(web, 'app.js'), 'utf8');
const code = 'LOCAL_ONLY_MOCK';

const header = Buffer.alloc(33);
Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]).copy(header);
header.writeUInt32BE(13, 8);
header.write('IHDR', 12);
header.writeUInt32BE(240, 16);
header.writeUInt32BE(120, 20);
const png = header.toString('base64');
const json = (body, status = 200) => Response.json(body, { status });
const defer = () => {
  let resolve;
  const promise = new Promise((done) => { resolve = done; });
  return { promise, resolve };
};
class Element {
  listeners = {};
  classes = new Set();
  classList = { toggle: (name, on) => this.classes[on ? 'add' : 'delete'](name) };
  style = {};
  children = [];
  _text = '';
  get textContent() { return this._text; }
  set textContent(value) { this._text = value; this.children.length = 0; }
  appendChild(child) { this.children.push(child); }
  captured = new Set();
  focus() {}
  hasPointerCapture(id) { return this.captured.has(id); }
  setPointerCapture(id) { this.captured.add(id); }
  releasePointerCapture(id) { this.captured.delete(id); }
  className = '';
  value = '';
  checked = false;
  open = false;
  width = 1;
  height = 1;
  clientWidth = 800;
  clientHeight = 300;
  addEventListener(event, listener) { (this.listeners[event] ??= []).push(listener); }
  fire(event, data) { return Promise.all((this.listeners[event] ?? []).map((fn) => fn({ preventDefault() {}, ...data }))); }
  getContext() { return { drawImage() {} }; }
  setAttribute() {}
  getBoundingClientRect() {
    return { left: this.left ?? 0, top: this.top ?? 0, width: parseFloat(this.style.width), height: parseFloat(this.style.height) };
  }
}

function page({ protocol = 'http:', capability = true, revisions = true,
  loginMode = 'code', display = undefined, displayOnConnect = true } = {}) {
  const el = Object.fromEntries([...html.matchAll(/\bid="([^"]+)"/g)].map((m) => [m[1], new Element()]));
  el.viewMode.value = 'fit';
  const document = new Element();
  document.documentElement = { dataset: { login: loginMode } };
  document.hidden = false;
  document.getElementById = (id) => el[id];
  document.createElement = () => new Element();
  const calls = [];
  let now = 0;
  let timerSequence = 0;
  const timers = new Map();
  const setTimer = (fn, delay) => {
    const id = ++timerSequence;
    timers.set(id, { fn, at: now + Math.max(0, delay) });
    return id;
  };
  const flush = async () => { for (let i = 0; i < 50; i++) await Promise.resolve(); };
  const advance = async (ms) => {
    await flush();
    const end = now + ms;
    for (;;) {
      const next = [...timers].sort((a, b) => a[1].at - b[1].at)[0];
      if (!next || next[1].at > end) break;
      now = next[1].at;
      timers.delete(next[0]);
      next[1].fn();
      await flush();
    }
    now = end;
    await flush();
  };
  const until = async (condition, reason) => {
    for (let i = 0; i < 100 && !condition(); i++) await advance(25);
    assert(condition(), reason);
  };
  const client = { el, document, calls, now: () => now, advance, until, draws: [], decodes: [], decodeDelay: 7, lease: 0,
    onStatus: null, onPrivacy: null, onFrame: null, onInput: null, onDisplay: null, connectedAt: 0, display,
    privacy: capability ? { allowed: true, state: 'off', reason: 'off', ...(revisions ? { revision: 0 } : {}) } : undefined };
  const frame = (full, version = 1, displayGeneration = client.display?.displayGeneration) => ({ width: 240, height: 120, full, version,
    ...(displayGeneration !== undefined ? { displayGeneration } : {}),
    tiles: full ? [{ x: 0, y: 0, w: 240, h: 120, png }] : [], note: '载荷包含多字节' });
  const status = (privacy = client.privacy, topology = client.display) => json({ privacy, ...topology,
    captureHealthy: true, captureBackend: 'windows-dxgi' });
  client.status = status;
  client.frame = frame;
  el.screen.getContext = () => ({ drawImage: () => client.draws.push(now) });
  const mockFetch = async (url, request) => {
    const call = { url, signal: request.signal, headers: request.headers, at: now,
      submitted: request.body ? JSON.parse(request.body) : null };
    calls.push(call);
    if (url === '/api/pairing') return json({ supported: false, remembered: false });
    assert.equal(call.headers.Authorization, `Bearer ${code}`);
    if (url === '/api/connect') {
      client.connectedAt = now;
      return json({ session: `mock-lease-${++client.lease}`, width: 0, height: 0, version: 0, fps: 8,
        privacy: client.privacy, captureMode: 'dxgi', ...(displayOnConnect ? client.display : undefined) });
    }
    assert.equal(call.headers['X-Session-Id'], `mock-lease-${client.lease}`);
    if (url === '/api/status') {
      const override = client.onStatus?.(call);
      if (override) return override;
      const current = status();
      return new Promise((resolve) => setTimer(() => resolve(current), 6));
    }
    if (url === '/api/privacy') {
      assert.equal(request.method, 'POST');
      const tagged = call.submitted.enabled && client.privacy?.livePermission === true;
      assert.deepEqual(Object.keys(call.submitted), tagged ? ['enabled', 'revision'] : ['enabled']);
      const override = client.onPrivacy?.(call.submitted.enabled, call);
      if (override) return override;
      assert.fail('unexpected privacy POST');
    }
    if (url.startsWith('/api/frame?after=')) {
      const result = client.onFrame?.(call) || { data: frame(url.endsWith('=-1')), status: 200 };
      const text = JSON.stringify(result.data);
      call.failed = result.status >= 400;
      call.bytes = call.failed ? 0 : Buffer.byteLength(text, 'utf8');
      // Deliberately no Content-Length; test must exercise counted JSON bytes.
      return new Response(text, { status: result.status });
    }
    if (url === '/api/display') {
      assert.equal(request.method, 'POST');
      assert(client.onDisplay, 'unexpected display POST');
      return client.onDisplay(call);
    }
    if (url === '/api/input') return client.onInput?.(call) || json({ ok: true });
    assert(['/api/release', '/api/disconnect'].includes(url), url);
    return json({ ok: true });
  };
  class MockImage {
    naturalWidth = 240;
    naturalHeight = 120;
    set src(value) {
      if (value) {
        client.decodes.push(now);
        setTimer(() => this.onload(), client.decodeDelay);
      }
    }
  }
  vm.runInNewContext(app, { document, window: new Element(), location: { protocol }, fetch: mockFetch,
    setTimeout: setTimer, clearTimeout: (id) => timers.delete(id), performance: { now: () => now },
    AbortController, TextDecoder, Blob, atob, Image: MockImage,
    URL: { createObjectURL: () => 'blob:mock', revokeObjectURL() {} } });
  client.login = async () => {
    el.token.value = code;
    await el.connectForm.fire('submit');
    await until(() => el.screenOverlay.hidden && !el.controlEnabled.disabled, 'initial frame not rendered');
  };
  client.toggle = async (element, enabled) => {
    element.checked = enabled;
    await element.fire('change');
    await flush();
  };
  client.statusCalls = () => calls.filter(({ url }) => url === '/api/status');
  client.privacyWrites = () => calls.filter(({ url }) => url === '/api/privacy').map(({ submitted }) => submitted.enabled);
  return client;
}

async function telemetry() {
  const p = page({ protocol: 'https:', capability: false });
  const { el } = p;
  assert(el.statusOverlayEnabled.disabled && el.privacyEnabled.disabled);
  assert(el.statusOverlay.hidden);
  await p.login();
  assert(el.privacyEnabled.disabled, 'no privacy on older servers');
  assert(!el.statusOverlayEnabled.disabled && !el.statusOverlayEnabled.checked);
  await p.advance(1100);
  assert.equal(p.statusCalls().length, 1, 'default viewer uses only the connect status');
  await p.toggle(el.statusOverlayEnabled, true);
  assert.equal(el.statTransport.textContent, 'HTTPS/TCP');
  assert.equal(el.statSource.textContent, '源 240×120');
  assert.equal(el.statElapsed.textContent, '00:00:01');
  assert(!el.statusOverlay.hidden);
  await el.fullscreenButton.fire('click');
  assert(el.viewer.classes.has('expanded') && !el.statusOverlay.hidden);
  await el.zoomInButton.fire('click');
  assert.equal(el.screen.style.width, '720px');
  assert.equal(el.statSource.textContent, '源 240×120', 'source dimensions do not follow zoom');
  p.onFrame = () => { p.onFrame = null; return { data: { error: 'temporary' }, status: 503 }; };
  await p.advance(2100);
  // Refresh instantly at a known simulated time, reusing the sample window.
  await p.toggle(el.statusOverlayEnabled, false);
  await p.toggle(el.statusOverlayEnabled, true);
  const frames = p.calls.filter(({ url, at }) => url.startsWith('/api/frame') && p.now() - at <= 5000);
  const span = p.now() - p.connectedAt;
  const bytes = frames.reduce((sum, call) => sum + call.bytes, 0);
  assert.equal(el.statBitrate.textContent, `${(bytes * 8 / span).toFixed(1)} Kbps`);
  assert.equal(el.statFps.textContent, `${(p.draws.length * 1000 / span).toFixed(1)} fps`);
  assert(p.draws.length < frames.length, 'empty polls are not rendered FPS');
  assert.equal(el.statFrameMs.textContent, '帧处理 7 ms');
  assert.equal(el.statRtt.textContent, 'RTT 6 ms');
  assert.match(el.statFailures.textContent, new RegExp(`\\(1/${frames.length}\\)`));
  const statusTimes = p.statusCalls().map(({ at }) => at);
  assert(statusTimes.length >= 3 && statusTimes.every((at, i) => i === 0 || at - statusTimes[i - 1] >= 995));
  assert.deepEqual(p.privacyWrites(), [], 'status overlay never mutates privacy');

  const pending = defer();
  p.onStatus = () => { p.onStatus = null; return pending.promise; };
  await el.statusButton.fire('click');
  const visibilityCall = p.statusCalls().at(-1);
  p.document.hidden = true;
  await p.document.fire('visibilitychange');
  assert(visibilityCall.signal.aborted && el.statusOverlay.hidden);
  pending.resolve(p.status({ allowed: true, state: 'on', revision: 99 }));
  const hiddenCount = p.statusCalls().length;
  await p.advance(2200);
  assert.equal(p.statusCalls().length, hiddenCount, 'hidden tab stops status requests');
  assert(!el.privacyEnabled.checked, 'response ignored even if fetch completes after abort');
  p.document.hidden = false;
  await p.document.fire('visibilitychange');
  assert(!el.statusOverlay.hidden);
  await p.until(() => p.statusCalls().length > hiddenCount, 'status polling not resumed');
  const disconnectPending = defer();
  p.onStatus = () => disconnectPending.promise;
  await p.advance(1050);
  const disconnectCall = p.statusCalls().at(-1);
  await el.disconnectButton.fire('click');
  assert(disconnectCall.signal.aborted && el.statusOverlay.hidden && !el.statusOverlayEnabled.checked);
  disconnectPending.resolve(p.status({ allowed: true, state: 'on', revision: 100 }));
  await p.advance(1100);
  assert(el.privacyEnabled.disabled && !el.privacyEnabled.checked);
}

async function privacyTransitions() {
  const p = page();
  const { el } = p;
  await p.login();
  assert(!el.privacyEnabled.disabled && !el.privacyEnabled.checked);
  const old = defer();
  const oldState = p.privacy;
  p.onStatus = () => { p.onStatus = null; return old.promise; };
  await el.statusButton.fire('click');
  const oldCall = p.statusCalls().at(-1);
  p.onPrivacy = (enabled) => {
    assert(enabled);
    // Even a fast POST that returns ON cannot confirm the actual state in the UI.
    p.privacy = { allowed: true, state: 'on', reason: 'off', revision: 3 };
    return json({ privacy: p.privacy });
  };
  await p.toggle(el.privacyEnabled, true);
  assert(oldCall.signal.aborted);
  assert(el.privacyEnabled.checked && el.privacyEnabled.indeterminate && !el.privacyEnabled.disabled);
  assert(el.controlEnabled.disabled && !el.statusOverlayEnabled.checked);
  old.resolve(p.status(oldState));
  p.onStatus = () => { p.onStatus = null; return p.status(oldState); }; // A newer GET with stale server revision.
  await p.advance(1050);
  assert(el.privacyEnabled.checked && el.privacyEnabled.indeterminate);
  assert.doesNotMatch(el.privacyState.textContent, /已开启/);
  const beforeOn = p.calls.length;
  await p.until(() => !el.controlEnabled.disabled, 'control never became available after confirmed ON and full frame');
  assert.equal(p.calls.slice(beforeOn).find(({ url }) => url.startsWith('/api/frame'))?.url, '/api/frame?after=-1');
  assert.match(el.privacyState.textContent, /已开启/);
  assert(el.privacyEnabled.checked && !el.privacyEnabled.indeterminate && !el.controlEnabled.checked);
  await p.toggle(el.controlEnabled, true);
  await el.screen.fire('keydown', { code: 'KeyA' });
  const keyed = p.calls.find(({ url }) => url === '/api/input');
  assert(keyed, 'normal input can be manually enabled while privacy is on');
  assert(!Object.hasOwn(keyed.submitted, 'displayGeneration'), 'legacy frames retain the original input schema');
  const inputCount = p.calls.filter(({ url }) => url === '/api/input').length;
  const drawCount = p.draws.length;
  p.privacy = { allowed: false, state: 'stopping', reason: 'local_exit', revision: 4 };
  p.onFrame = () => {
    p.onFrame = null;
    // A 202 carries a plausible old full frame; none of it may be decoded or applied.
    return { data: { ...p.frame(true, 999), pending: true, privacyTransition: true }, status: 202 };
  };
  await p.until(() => el.controlEnabled.disabled, '202 did not pause input on an existing screen');
  await el.screen.fire('keydown', { code: 'KeyB' });
  assert.equal(p.calls.filter(({ url }) => url === '/api/input').length, inputCount);
  assert.equal(p.draws.length, drawCount);
  assert(!el.privacyNotice.hidden);
  assert(!el.controlEnabled.checked);
  p.privacy = { allowed: false, state: 'off', reason: 'local_exit', revision: 5 };
  const beforeExit = p.calls.length;
  await p.until(() => !el.controlEnabled.disabled, 'no full frame after 202 and local exit');
  assert.equal(p.calls.slice(beforeExit).find(({ url }) => url.startsWith('/api/frame'))?.url, '/api/frame?after=-1');
  assert(!el.privacyEnabled.checked && el.privacyEnabled.disabled);
  assert.match(el.privacyNotice.textContent, /Windows 本机退出/);
  assert.match(el.privacyState.textContent, /Windows 本机退出/);
  assert(!el.controlEnabled.checked);
  assert.deepEqual(p.privacyWrites(), [true]);
  await el.disconnectButton.fire('click');
  await p.until(() => !el.connectForm.hidden, 'disconnect not completed');
  p.privacy = { allowed: true, state: 'off', reason: 'off', revision: 6 };
  await p.login();
  assert(!el.privacyEnabled.checked && !el.controlEnabled.checked, 'new lease starts viewer-only and privacy-off');
  assert.deepEqual(p.privacyWrites(), [true], 'never re-enable privacy automatically');
}

async function cancelBeforeAck() {
  const p = page({ revisions: false });
  const { el } = p;
  await p.login();
  const enable = defer();
  p.onPrivacy = (enabled) => enabled ? enable.promise : json({ privacy: p.privacy });
  await p.toggle(el.privacyEnabled, true);
  assert(!el.privacyEnabled.disabled && el.privacyEnabled.indeterminate, 'opening can be cancelled remotely');
  await p.toggle(el.privacyEnabled, false);
  assert.deepEqual(p.privacyWrites(), [true]);
  assert(!el.privacyEnabled.checked && el.privacyEnabled.indeterminate);
  enable.resolve(json({ privacy: { allowed: true, state: 'starting', reason: 'off' } }));
  await p.until(() => p.privacyWrites().length === 2, 'remote cancellation not sent');
  assert.deepEqual(p.privacyWrites(), [true, false]);
  await p.until(() => !el.privacyEnabled.indeterminate && !el.controlEnabled.disabled, 'cancellation not resolved');
  assert(!el.privacyEnabled.checked && el.statusOverlay.hidden && !el.controlEnabled.checked);
  await p.toggle(el.statusOverlayEnabled, true);
  assert.equal(el.statTransport.textContent, 'HTTP/TCP');
}

async function displayFailureMessages() {
  const p = page();
  const { el } = p;
  await p.login();
  p.onPrivacy = () => {
    p.privacy = { allowed: true, state: 'failed', reason: 'display_unsupported', revision: 2 };
    return json({ privacy: p.privacy });
  };
  await p.toggle(el.privacyEnabled, true);
  await p.until(() => el.privacyState.textContent.includes('当前显示布局不支持'), 'initial layout failure not reported');
  assert(!el.privacyEnabled.checked && !el.privacyEnabled.disabled);
  assert.doesNotMatch(el.privacyState.textContent, /已改变/);
  p.onPrivacy = () => {
    p.privacy = { allowed: true, state: 'on', reason: 'off', revision: 3 };
    return json({ privacy: p.privacy });
  };
  await p.toggle(el.privacyEnabled, true);
  await p.until(() => el.privacyState.textContent === '隐私屏已开启', 'retry never became active');
  p.privacy = { allowed: true, state: 'failed', reason: 'topology_changed', revision: 4 };
  await p.until(() => el.privacyState.textContent.includes('已恢复所有屏幕'), 'runtime topology failure not reported');
  assert(!el.privacyEnabled.checked && !el.controlEnabled.checked);
}

const PRIMARY = { id: 'opaque-main', x: 0, y: 0, width: 240, height: 120, dpiX: 96, dpiY: 96, primary: true };
const SECONDARY = { ...PRIMARY, id: 'opaque-left', x: -240, y: -120, dpiX: 144, dpiY: 144, primary: false };
const topology = (displayGeneration, displayId = PRIMARY.id, displays = [SECONDARY, PRIMARY], displaySwitching = false) =>
  ({ displaySelection: true, displays, displayId, displayGeneration, displaySwitching });
const apiCalls = (p, url) => p.calls.filter((call) => call.url === url);
const frameCalls = (p) => p.calls.filter((call) => call.url.startsWith('/api/frame?'));
const frameReply = (data, status = 200) => ({ data, status });
const choose = (el, value) => { el.displaySelect.value = value; return el.displaySelect.fire('change'); };

async function combinedDisplayOption() {
  const combined = { ...SECONDARY, id: 'desktop-all', width: 480, height: 240 };
  const displays = [SECONDARY, PRIMARY, combined];
  const p = page({ capability: false, display: topology(50, PRIMARY.id, displays) });
  const { el } = p;
  await p.login();
  assert.deepEqual(el.displaySelect.children.slice(1).map((d) => d.textContent),
    ['主显示器 · 240 × 120', '副显示器 · 240 × 120', '全部显示器 · 480 × 240']);
  assert(!el.displayAction.hidden && !el.displayAction.disabled && el.displayAction.textContent === '多屏');
  p.onDisplay = (call) => {
    assert.deepEqual(call.submitted, { id: combined.id, displayGeneration: 50 });
    p.display = topology(51, combined.id, displays);
    p.onFrame = (frameCall) => {
      const full = frameCall.url.endsWith('=-1');
      return frameReply({ ...p.frame(full), width: 480, height: 240,
        tiles: full ? [[0, 0], [240, 0], [0, 120], [240, 120]].map(([x, y]) => ({ x, y, w: 240, h: 120, png })) : [] });
    };
    return json(p.display, 202);
  };
  await el.displayAction.fire('click');
  await p.until(() => !el.displayAction.disabled && el.displayName.textContent === '全部显示器',
    'combined view requires a fresh frame and status');
  assert(!el.controlEnabled.checked && el.displayChoices.hidden);
  await el.displayAction.fire('click');
  assert(!el.displayChoices.hidden && el.controlEnabled.disabled);
  const [main, left] = el.displayChoices.children;
  assert.deepEqual([main.children[0].textContent, left.children[0].textContent], ['主显示器', '副显示器']);
  assert.deepEqual(main.style, { left: '50%', top: '50%', width: '50%', height: '50%' });
  assert.deepEqual(left.style, { left: '0%', top: '0%', width: '50%', height: '50%' });
  await p.document.fire('keydown', { key: 'Escape' });
  assert(el.displayChoices.hidden && !el.controlEnabled.disabled);
  await left.fire('click');
  assert.equal(apiCalls(p, '/api/display').length, 1, 'cancelled tile cannot switch displays');

  await el.displayAction.fire('click');
  const oldLeft = el.displayChoices.children[1];
  p.display = topology(52, combined.id, displays);
  await el.statusButton.fire('click');
  await p.until(() => el.displayChoices.hidden && !el.displayAction.disabled,
    'new display generation should close the previous selection and wait for a fresh full frame');
  await oldLeft.fire('click');
  assert.equal(apiCalls(p, '/api/display').length, 1, 'an earlier display generation cannot switch sources');

  await p.toggle(el.controlEnabled, true);
  const oldInput = defer();
  p.onInput = () => oldInput.promise;
  const pointer = { isPrimary: true, pointerId: 1, pointerType: 'mouse', button: 0, clientX: 25, clientY: 25 };
  await el.screen.fire('pointerdown', pointer);
  await el.displayAction.fire('click');
  assert(!el.controlEnabled.checked && el.controlEnabled.disabled && el.screen.captured.size === 0);
  await el.screen.fire('pointerdown', { ...pointer, clientX: 400 });
  assert.equal(apiCalls(p, '/api/input').length, 1, 'canvas input is blocked while choosing a tile');
  p.onDisplay = (call) => {
    assert.deepEqual(call.submitted, { id: SECONDARY.id, displayGeneration: 52 });
    p.display = topology(53, SECONDARY.id, displays);
    p.onFrame = null;
    return json(p.display, 202);
  };
  await el.displayChoices.children[1].fire('click');
  assert(el.displayChoices.hidden && el.controlEnabled.disabled);
  assert.equal(apiCalls(p, '/api/display').length, 1, 'switch waits for outstanding input and the release');
  oldInput.resolve(json({ ok: true }));
  await p.until(() => !el.controlEnabled.disabled && el.displayName.textContent === '副显示器',
    'individual display needs a new full frame');
  assert.equal(p.lease, 1);
  assert(!el.controlEnabled.checked && el.displayAction.textContent === '多屏');
  assert.equal(apiCalls(p, '/api/input').length, 1, 'queued button press never replays on the new source');
  assert(p.calls.indexOf(apiCalls(p, '/api/release').at(-1)) < p.calls.indexOf(apiCalls(p, '/api/display').at(-1)));

  // A catalog reporting overlapping physical bounds cannot arm overview selection.
  p.display = topology(53, SECONDARY.id, [{ ...SECONDARY, x: -120, y: -60 }, PRIMARY, combined]);
  await el.statusButton.fire('click');
  await p.until(() => el.displayAction.hidden, 'invalid overview geometry cannot yield clickable regions');
}

async function displayMetadata() {
  const valid = topology(7);
  const p = page({ capability: false, displayOnConnect: false, display: valid });
  const { el } = p;
  assert(el.displayPicker.hidden && el.webrtcCheck.hidden);
  assert(!page({ protocol: 'https:', loginMode: 'account' }).el.webrtcCheck.hidden);
  await p.login();
  assert(!el.displayPicker.hidden && !el.displaySelect.disabled);
  assert.equal(el.displayName.textContent, '主显示器');
  assert.deepEqual(el.displaySelect.children.slice(1).map((d) => d.textContent), ['主显示器 · 240 × 120', '副显示器 · 240 × 120']);
  await choose(el, PRIMARY.id);
  await choose(el, 'not-advertised');
  assert.equal(apiCalls(p, '/api/display').length, 0, 'no-op/unknown choices must not POST');
  await p.advance(1100);
  assert.equal(p.statusCalls().length, 1, 'closed menu does not poll an idle topology');

  el.viewerMenu.open = true;
  await el.viewerMenu.fire('toggle');
  await p.toggle(el.statusOverlayEnabled, true);
  await p.advance(2100);
  const times = p.statusCalls().map((call) => call.at);
  assert(times.length >= 3 && times.every((at, i) => i === 0 || at - times[i - 1] >= 995), 'one shared status poll');
  for (const bad of [
    { ...valid, displays: [PRIMARY, PRIMARY] },
    { ...valid, displays: [PRIMARY, { ...SECONDARY, x: '-240' }] },
    { ...valid, displays: [PRIMARY, { ...SECONDARY, width: 0 }] },
    { ...valid, displays: [PRIMARY, { ...SECONDARY, dpiX: 0 }] },
    { ...valid, displayId: 'not-advertised' }
  ]) {
    p.display = bad;
    await el.statusButton.fire('click');
    await p.advance(25);
    assert(el.displayPicker.hidden && el.displaySelect.disabled && !el.displaySelect.children.length, 'invalid catalog must not offer choices');
  }
  p.display = { ...valid, displaySelection: false };
  await el.statusButton.fire('click');
  await p.advance(25);
  assert(el.displayPicker.hidden && !el.controlEnabled.disabled, 'disabled selection does not disable viewer control');
  const unsafe = page({ capability: false, display: { ...valid, displayGeneration: Number.MAX_SAFE_INTEGER + 1 } });
  unsafe.onFrame = (call) => frameReply(unsafe.frame(call.url.endsWith('=-1'), 1, 7));
  await unsafe.login();
  assert(unsafe.el.displayPicker.hidden, 'unsafe generations cannot enable selection');

  const loading = page({ capability: false, display: topology(0, '', []) });
  loading.onFrame = () => frameReply({ pending: true }, 202);
  loading.el.token.value = code;
  await loading.el.connectForm.fire('submit');
  await loading.until(() => frameCalls(loading).length > 0, 'no request for first frame');
  assert(loading.el.controlEnabled.disabled && loading.el.displaySelect.disabled);
  assert.equal(loading.el.displaySelect.children[0].textContent, '未检测到显示器');
}

async function switchSameSize() {
  const p = page({ display: topology(11) });
  const { el } = p;
  p.privacy = { allowed: true, state: 'on', reason: 'off', revision: 1 };
  await p.login();
  assert(el.privacyEnabled.checked && !el.controlEnabled.checked);
  await el.zoomInButton.fire('click');
  assert.equal(el.screen.style.width, '720px');
  Object.assign(el.screen, { left: 113, top: 41 });
  const pointer = { isPrimary: true, pointerId: 1, pointerType: 'mouse', button: 0, clientX: 173, clientY: 71 };
  await p.toggle(el.controlEnabled, true);
  const oldInput = defer();
  p.onInput = () => oldInput.promise;
  await el.screen.fire('pointerdown', pointer); // Move in flight, button down queued behind it.
  await el.screen.fire('keydown', { code: 'KeyQ' });
  assert.deepEqual(apiCalls(p, '/api/input').map((call) => call.submitted), [{ type: 'move', x: 20, y: 10, displayGeneration: 11 }]);

  // Invalidate a full old frame mid-decode and an in-flight status read mid-fetch.
  const draws = p.draws.length;
  const decodes = p.decodes.length;
  p.decodeDelay = 350;
  p.onFrame = () => { p.onFrame = null; return frameReply(p.frame(true, 8)); };
  await p.until(() => p.decodes.length > decodes, 'old full frame did not begin decoding');
  const oldStatus = defer();
  p.onStatus = () => { p.onStatus = null; return oldStatus.promise; };
  await el.statusButton.fire('click');
  const oldStatusCall = p.statusCalls().at(-1);
  p.onDisplay = (call) => {
    assert.deepEqual(call.submitted, { id: SECONDARY.id, displayGeneration: 11 });
    return json(topology(11, PRIMARY.id, [PRIMARY, SECONDARY], true), 202);
  };
  await choose(el, SECONDARY.id);
  assert(el.controlEnabled.disabled && !el.controlEnabled.checked && el.displaySelect.disabled && oldStatusCall.signal.aborted);
  assert.equal(apiCalls(p, '/api/display').length, 0, 'wait for the in-flight input and ordered release');
  oldStatus.resolve(p.status());
  oldInput.resolve(new Response(null, { status: 412 }));
  await p.until(() => apiCalls(p, '/api/display').length === 1, 'no display POST after release');
  assert(p.calls.indexOf(apiCalls(p, '/api/release').at(-1)) < p.calls.indexOf(apiCalls(p, '/api/display')[0]));
  assert.deepEqual(apiCalls(p, '/api/release').at(-1).submitted, {}, 'release body is unchanged');
  const pausedFrameCount = frameCalls(p).length;
  await p.advance(1150); // A fresh GET still claims stable, but reports the old gen during an acknowledged 202.
  assert.equal(frameCalls(p).length, pausedFrameCount, 'same-generation status cannot settle accepted 202');
  assert.equal(p.draws.length, draws, 'abandoned old full did not paint');
  assert(el.controlEnabled.disabled);

  p.display = topology(12, SECONDARY.id);
  p.privacy = { allowed: true, state: 'off', reason: 'off', revision: 2 };
  p.decodeDelay = 7;
  let requests = 0;
  p.onFrame = (call) => {
    if (requests < 3) assert.equal(call.url, '/api/frame?after=-1');
    if (++requests === 1) return frameReply(p.frame(true, 999, 11));
    if (requests === 2) {
      const incomplete = p.frame(true, 1);
      incomplete.tiles[0].w--;
      return frameReply(incomplete);
    }
    return frameReply(p.frame(call.url.endsWith('=-1')));
  };
  await p.until(() => requests >= 2, 'no retry after stale old-generation full');
  assert(el.controlEnabled.disabled && p.draws.length === draws, 'old or incomplete full cannot enable control or paint');
  await p.until(() => !el.controlEnabled.disabled, 'committed new-generation full did not enable the control toggle');
  assert(!el.controlEnabled.checked && !el.privacyEnabled.checked);
  assert.deepEqual(p.privacyWrites(), [], 'switch does not auto-enable privacy');
  assert.equal(el.displaySelect.value, SECONDARY.id);
  assert.equal(el.displayName.textContent, '副显示器');
  assert.equal(el.screen.style.width, '720px', 'same-size switch preserves zoom');
  assert.equal(apiCalls(p, '/api/input').length, 1, 'old queued button/key never sent');
  p.onInput = null;
  await p.toggle(el.controlEnabled, true);
  await el.screen.fire('pointermove', pointer);
  assert.deepEqual(apiCalls(p, '/api/input').at(-1).submitted, { type: 'move', x: 20, y: 10, displayGeneration: 12 },
    'negative-origin monitor still uses canvas-local coordinates');
}

async function hotplugAndPending() {
  const p = page({ display: topology(20, SECONDARY.id) });
  const { el } = p;
  await p.login();
  await p.toggle(el.controlEnabled, true);
  p.display = topology(21, PRIMARY.id, [PRIMARY]);
  let requests = 0;
  p.onFrame = (call) => {
    if (++requests === 1) {
      assert.notEqual(call.url, '/api/frame?after=-1');
      return frameReply(p.frame(false, 0)); // Same size + a lower version, but a newer generation.
    }
    assert.equal(call.url, '/api/frame?after=-1');
    p.onFrame = null;
    return frameReply(p.frame(true, 0));
  };
  await p.until(() => el.controlEnabled.disabled, 'hotplug generation did not pause input');
  await p.until(() => !el.controlEnabled.disabled && el.displayName.textContent === '主显示器', 'primary fallback not reconciled');
  assert(!el.controlEnabled.checked && el.displaySelect.disabled && el.displaySelect.value === PRIMARY.id);
  assert.equal(apiCalls(p, '/api/display').length, 0, 'fallback is decided on the host');
  assert.equal(p.statusCalls().length, 2, 'one shared refresh on frame-detected hotplug while menu closed');
  await p.toggle(el.controlEnabled, true);

  const draws = p.draws.length;
  p.onFrame = () => {
    p.onFrame = null;
    return frameReply({ ...p.frame(true, 999), pending: true, displayTransition: true, privacyTransition: true }, 202);
  };
  await p.until(() => el.controlEnabled.disabled, 'frame 202 did not revoke control');
  assert(el.privacyEnabled.indeterminate, 'both transition flags were considered');
  assert(!el.controlEnabled.checked && p.draws.length === draws);
  const pendingFrameCount = frameCalls(p).length;
  p.display = topology(22);
  p.privacy = { allowed: true, state: 'stopping', reason: 'topology_changed', revision: 2 };
  await p.until(() => el.privacyState.textContent.includes('正在关闭'), 'no privacy-state readback during display change');
  assert.equal(frameCalls(p).length, pendingFrameCount, 'display settled but privacy transition still prevents drawing');
  p.privacy = { allowed: true, state: 'off', reason: 'topology_changed', revision: 3 };
  await p.until(() => !el.controlEnabled.disabled, 'dual-flag transition did not resume');
  assert.equal(frameCalls(p)[pendingFrameCount].url, '/api/frame?after=-1');
  assert.equal(p.draws.length, draws + 1);
  assert(!el.controlEnabled.checked && !el.privacyEnabled.checked);
  assert.deepEqual(p.privacyWrites(), []);
}

async function staleDisplayRequests() {
  const p = page({ capability: false, display: topology(30) });
  const { el } = p;
  await p.login();
  p.onDisplay = () => {
    p.display = topology(31, SECONDARY.id);
    return new Response(null, { status: 412 });
  };
  await choose(el, SECONDARY.id);
  assert(el.controlEnabled.disabled);
  await p.until(() => !el.controlEnabled.disabled, '412 display did not re-sync through status');
  assert.match(el.displayState.textContent, /显示器已更新/);
  assert(el.screenOverlay.hidden && !el.controlEnabled.checked);
  assert.equal(p.lease, 1, '412 is not an authentication failure or a reconnect');

  p.onInput = () => {
    p.display = topology(32);
    return new Response(null, { status: 412 });
  };
  const beforeInput = frameCalls(p).length;
  await p.toggle(el.controlEnabled, true);
  await el.screen.fire('keydown', { code: 'KeyA' });
  await p.until(() => el.controlEnabled.disabled && !el.controlEnabled.checked, '412 input did not pause control');
  assert.equal(apiCalls(p, '/api/input').at(-1).submitted.displayGeneration, 31);
  await p.until(() => !el.controlEnabled.disabled, '412 input did not re-sync through status');
  assert.equal(frameCalls(p)[beforeInput].url, '/api/frame?after=-1');
  assert.equal(p.lease, 1);
  assert(el.screenOverlay.hidden && !el.controlEnabled.checked);

  p.onDisplay = () => json({ error: 'invalid display' }, 400);
  await choose(el, SECONDARY.id);
  await p.until(() => !el.controlEnabled.disabled, '400 must recover with a fresh full of the same generation');
  assert.match(el.displayState.textContent, /显示器不可用/);
  p.onDisplay = () => {
    p.display = { ...p.display, displaySelection: false };
    return json({ error: 'disabled' }, 404);
  };
  await choose(el, SECONDARY.id);
  await p.until(() => !el.controlEnabled.disabled, '404 must recover with a fresh full of the same generation');
  assert(el.displayPicker.hidden && el.screenOverlay.hidden && !el.controlEnabled.checked);
}

async function statusFencesPendingDraw() {
  const p = page({ capability: false, display: topology(40) });
  const { el } = p;
  await p.login();
  await p.toggle(el.controlEnabled, true);
  const draws = p.draws.length;
  const decodes = p.decodes.length;
  p.decodeDelay = 350;
  p.onFrame = () => { p.onFrame = null; return frameReply(p.frame(true, 2)); };
  await p.until(() => p.decodes.length > decodes, 'old generation did not reach the decoder');

  p.display = topology(41, SECONDARY.id);
  p.decodeDelay = 7;
  let missingGeneration = false;
  p.onFrame = (call) => {
    assert.equal(call.url, '/api/frame?after=-1');
    p.onFrame = null;
    const invalid = p.frame(true);
    delete invalid.displayGeneration;
    missingGeneration = true;
    return frameReply(invalid);
  };
  await el.statusButton.fire('click');
  await p.until(() => el.controlEnabled.disabled, 'same-size generation from GET did not pause input');
  assert(!el.controlEnabled.checked && !el.privacyEnabled.checked);
  await p.until(() => missingGeneration, 'no reset request after status changed generation');
  assert.equal(p.draws.length, draws, 'unversioned full and abandoned old decode cannot commit');
  await p.until(() => !el.controlEnabled.disabled, 'valid full did not recover after invalid generation');
  assert.equal(p.draws.length, draws + 1);
  assert(!el.controlEnabled.checked && el.displaySelect.value === SECONDARY.id);
}

async function liveHostAuthorization() {
  const p = page();
  const { el } = p;
  const value = (allowed,state,revision) => ({allowed, livePermission:true, state, revision, reason:allowed?'off':'host_disabled'});
  p.privacy = value(false,'off',0);
  await p.login();
  assert(el.privacyEnabled.disabled && /尚未授权/.test(el.privacyState.textContent));
  el.viewerMenu.open = true;
  await el.viewerMenu.fire('toggle');
  p.privacy = value(true,'off',1);
  await p.until(() => !el.privacyEnabled.disabled, 'open menu picks up Windows grant while stats overlay is off');
  assert.deepEqual(p.privacyWrites(), []);
  p.onPrivacy = (enabled,call) => {
    assert(enabled && call.submitted.revision===1);
    p.privacy = value(true,'off',3); // Windows revoked and granted again while the request was in flight.
    return json({privacy:p.privacy},412);
  };
  await p.toggle(el.privacyEnabled, true);
  await p.until(() => !el.privacyEnabled.indeterminate && !el.controlEnabled.disabled, '412 rechecks authorization without reconnect');
  assert(!el.privacyEnabled.checked && p.lease===1);
  p.onPrivacy = (enabled,call) => {
    assert(enabled && call.submitted.revision===3, 'explicit second click uses the fresh revision');
    p.privacy = value(true,'on',4);
    return json({privacy:p.privacy});
  };
  await p.toggle(el.privacyEnabled, true);
  await p.until(() => el.privacyState.textContent==='隐私屏已开启' && !el.controlEnabled.disabled, 'current authorization can activate');
  await p.toggle(el.controlEnabled,true);
  p.privacy = value(false,'stopping',5);
  await p.until(() => el.privacyState.textContent.includes('正在关闭'), 'local revocation pauses the viewer');
  assert(el.controlEnabled.disabled && !el.controlEnabled.checked);
  p.privacy = value(false,'off',6);
  await p.until(() => !el.controlEnabled.disabled, 'local revocation refreshes the full frame and preserves the lease');
  assert(!el.privacyEnabled.checked && el.privacyEnabled.disabled && !el.controlEnabled.checked);
  p.privacy = value(true,'off',7);
  await p.until(() => !el.privacyEnabled.disabled, 'new authorization is available without reconnect');
  assert.deepEqual(p.privacyWrites(), [true,true], 'grant and revoke never cause automatic viewer requests');
  assert.equal(p.lease,1);
}

(async () => {
  assert.match(css, /\.status-overlay,\s*\.privacy-notice\s*\{[^}]*pointer-events:\s*none/);
  assert(!app.includes('localStorage') && !app.includes('sessionStorage'));
  assert.match(html, /<a\b[^>]*href="\/webrtc-check\.html"[^>]*target="_blank"[^>]*rel="noopener"[^>]*hidden>WebRTC 播放自检<\/a>/);
  assert.match(html, /PNG 文字清晰/);
  assert.doesNotMatch(html, /流畅档/);
  await telemetry();
  await privacyTransitions();
  await liveHostAuthorization();
  await cancelBeforeAck();
  await displayFailureMessages();
  await displayMetadata();
  await combinedDisplayOption();
  await switchSameSize();
  await hotplugAndPending();
  await staleDisplayRequests();
  await statusFencesPendingDraw();
  console.log('PASS mocked telemetry, privacy lifecycle, monitor validation, same-size switch, input epochs, hotplug and 202/412 resync');
})().catch((error) => { console.error(error); process.exitCode = 1; });
