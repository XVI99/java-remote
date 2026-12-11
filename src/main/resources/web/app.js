'use strict';

(() => {
  const $ = (id) => document.getElementById(id);
  const ui = {
    form: $('connectForm'), token: $('token'), connect: $('connectButton'),
    phone: $('phone'), phoneField: $('phoneField'), accessLabel: $('accessLabel'),
    disconnect: $('disconnectButton'), state: $('connectionState'),
    control: $('controlEnabled'), view: $('viewMode'), release: $('releaseButton'),
    status: $('statusButton'), info: $('frameInfo'), viewport: $('viewport'),
    displayName: $('displayName'), displayPicker: $('displayPicker'), displaySelect: $('displaySelect'),
    displayState: $('displayState'), displayAction: $('displayAction'), displayChoices: $('displayChoices'),
    webrtcCheck: $('webrtcCheck'),
    video: $('desktopVideo'), screenStack: $('screenStack'), modeText: $('streamModeText'),
    videoOption: $('desktopVideoOption'), videoToggle: $('desktopVideoEnabled'), videoState: $('desktopVideoState'),
    videoPlay: $('desktopVideoPlay'), videoDiagnostics: $('desktopVideoDiagnostics'), videoNotice: $('desktopVideoNotice'),
    videoSettings: $('desktopVideoSettings'), videoQuality: $('desktopVideoQuality'), videoFps: $('desktopVideoFps'),
    videoCustomOption: $('desktopVideoCustomOption'), videoCustom: $('desktopVideoCustom'), videoCustomHint: $('desktopVideoCustomHint'),
    videoSettingsHint: $('desktopVideoSettingsHint'), videoApply: $('desktopVideoApply'), videoSlider: $('desktopVideoCustomSlider'),
    canvas: $('screen'), overlay: $('screenOverlay'), title: $('overlayTitle'),
    detail: $('overlayDetail'), diagnostic: $('diagnostic'), text: $('remoteText'),
    count: $('textCount'), send: $('sendTextButton'),
    zoomIn: $('zoomInButton'), zoomOut: $('zoomOutButton'), fullscreen: $('fullscreenButton'),
    viewer: $('viewer'), menu: $('viewerMenu'), fullscreenLabel: $('fullscreenLabel'),
    rememberOption: $('rememberOption'), remember: $('rememberBrowser'), rememberedActions: $('rememberedActions'),
    reconnect: $('reconnectButton'), forget: $('forgetButton'), forgetOffline: $('forgetOfflineButton'),
    feedback: $('connectFeedback'), privacy: $('privacyEnabled'), privacyState: $('privacyState'),
    privacyNotice: $('privacyNotice'), statsToggle: $('statusOverlayEnabled'), statsPanel: $('statusOverlay'),
    stats: ['Elapsed', 'Transport', 'Fps', 'Bitrate', 'Rtt', 'FrameMs', 'Failures', 'Source'].map((key) => $(`stat${key}`))
  };
  const accountMode = document.documentElement?.dataset?.login === 'account';
  const loginPrompt = accountMode ? '输入 Windows 启动器中设置的手机号和密码。' : '输入被控电脑终端显示的口令。';
  const ctx = ui.canvas.getContext('2d', { alpha: false });
  const LIMIT = Object.freeze({
    dimension: 16384, pixels: 12000000, tiles: 2048, tilePixels: 24000000,
    frameBytes: 64 * 1024 * 1024, pngChars: 64 * 1024 * 1024,
    queue: 64, eventAge: 1500, text: 4096
  });
  const STATUS_INTERVAL = 1000;
  const STATS_WINDOW = 5000;
  const NO_PRIVACY = Object.freeze({ allowed: false, livePermission: false, state: 'off', reason: '', revision: null });
  const PRIVACY_REASONS = new Map(Object.entries({
    host_disabled: 'Windows 尚未授权，可在启动器运行中勾选授权',
    not_ready: '桌面采集尚未就绪', local_exit: '已由 Windows 本机退出', timeout: '隐私屏操作超时',
    monitor: '当前 Windows 桌面或显示状态不支持隐私屏', hotkey: 'Windows 无法注册紧急退出键',
    display_unsupported: '当前显示布局不支持隐私屏，请用单屏或两块未旋转的扩展物理屏',
    topology_changed: '启用后显示布局已改变，已恢复所有屏幕', unsupported: '无法验证 Windows 遮罩',
    capture_check: '未通过采集安全检查', capture_lost: '桌面采集中断', guard_failed: '本机隐私保护异常'
  }));
  let secret = ''; // A manually entered code is never persisted, logged or placed in a URL.
  let enteredAccount = null; // Cleared after login; account mode uses the random session ID thereafter.
  // The EXE account screen is private-only. Probe still confirms availability,
  // but a quick first submit can request pairing before that probe returns.
  let pairingSupported = accountMode;
  let remembered = false;
  let pairingBusy = false;
  let rememberRequested = false;
  let expanded = false;
  let changingFullscreen = false;
  let session = '';
  let generation = 0;
  let running = false;
  let disconnecting = false;
  let version = -1;
  let viewerSession = null; // Discarded on lease replacement, even within the same connect loop.
  let hasFrame = false;
  let healthy = false;
  let applying = false;
  let failures = 0;
  let pollAbort = null;
  let pendingFault = null;
  let demo = false;
  let dxgi = false;
  let inputEpoch = 0;
  let pumping = false;
  const inputQueue = [];
  const releases = [];
  const heldKeys = new Set();
  let pointer = null;
  let composing = false;
  let wheelRemainder = 0;

  class ApiError extends Error {
    constructor(status, message = '请求未完成') { super(message); this.status = status; }
  }
  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const integer = (n, min, max) => Number.isSafeInteger(n) && n >= min && n <= max;
  const snapshot = () => ({ session, secret, generation });
  const current = (s) => running && s.generation === generation && s.session === session;
  const validSize = (w, h) => integer(w, 1, LIMIT.dimension) && integer(h, 1, LIMIT.dimension) && w * h <= LIMIT.pixels;

  // Bound response bytes before JSON.parse, including chunked responses.
  async function readJson(response, maxBytes, receipt) {
    const size = response.headers.get('Content-Length');
    if (size !== null && Number(size) > maxBytes) {
      if (response.body) await response.body.cancel().catch(() => {});
      throw new ApiError(0, '响应超过安全大小限制');
    }
    if (!response.body) throw new ApiError(0, '浏览器不支持安全读取响应');
    const reader = response.body.getReader();
    const chunks = [];
    let bytes = 0;
    try {
      for (;;) {
        const part = await reader.read();
        if (part.done) break;
        bytes += part.value.byteLength;
        if (bytes > maxBytes) throw new ApiError(0, '响应超过安全大小限制');
        chunks.push(part.value);
      }
    } catch (error) {
      await reader.cancel().catch(() => {});
      throw error;
    } finally { reader.releaseLock(); }
    if (receipt) receipt.bytes = bytes; // Actual JSON payload, not decoded image bytes.
    const body = new Uint8Array(bytes);
    let offset = 0;
    for (const chunk of chunks) { body.set(chunk, offset); offset += chunk.byteLength; }
    try { return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(body)); }
    catch (_) { throw new ApiError(0, '响应不是有效 JSON'); }
  }

  async function api(path, { method = 'GET', body, auth = snapshot(), signal,
    json = false, maxBytes = 65536, keepalive = false, pairing = false, receipt, acceptStatus, timeoutMs = 8000 } = {}) {
    if (method === 'POST' && body === undefined) body = {};
    const headers = {};
    const useCookie = pairing || !auth.secret;
    if (auth.secret) headers.Authorization = `Bearer ${auth.secret}`;
    if (useCookie) headers['X-Remote-Browser'] = '1';
    if (auth.session) headers['X-Session-Id'] = auth.session;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const controller = new AbortController();
    const abort = () => controller.abort();
    if (signal) {
      if (signal.aborted) controller.abort();
      else signal.addEventListener('abort', abort, { once: true });
    }
    const timer = setTimeout(abort, timeoutMs);
    try {
      const response = await fetch(path, {
        method, headers, body: body === undefined ? undefined : JSON.stringify(body),
        signal: controller.signal, cache: 'no-store', credentials: useCookie ? 'same-origin' : 'omit',
        redirect: 'error', referrerPolicy: 'no-referrer', keepalive
      });
      if (receipt) receipt.status = response.status;
      if (!response.ok && response.status !== acceptStatus) {
        if (response.body) await response.body.cancel().catch(() => {});
        throw new ApiError(response.status);
      }
      if (json) return await readJson(response, maxBytes, receipt);
      if (response.body) await response.body.cancel().catch(() => {});
      return null;
    } finally {
      clearTimeout(timer);
      if (signal) signal.removeEventListener('abort', abort);
    }
  }

  const anonymous = { session: '', secret: '' };
  async function pairingState() {
    const data = await api('/api/pairing', { auth: anonymous, json: true });
    return { supported: data?.supported === true, saved: data?.remembered === true };
  }
  function overlay(title, detail, danger = false) {
    if (ui.title.textContent !== title) ui.title.textContent = title;
    if (ui.detail.textContent !== detail) ui.detail.textContent = detail;
    ui.overlay.classList.toggle('danger', danger);
    ui.overlay.hidden = false;
  }
  function state(text, kind = '') {
    if (ui.state.textContent !== text) ui.state.textContent = text;
    const style = kind ? `state ${kind}` : 'state';
    if (ui.state.className !== style) ui.state.className = style;
  }
  function parsePrivacy(value) {
    if (typeof value?.allowed !== 'boolean' || !['off', 'starting', 'on', 'stopping', 'failed'].includes(value.state)) return null;
    return { allowed: value.allowed, livePermission: value.livePermission === true, state: value.state, reason: value.reason,
      revision: integer(value.revision, 0, Number.MAX_SAFE_INTEGER) ? value.revision : null };
  }
  const privacyTransitioning = (status) => status === 'starting' || status === 'stopping';
  const privacyActive = (status) => status === 'on' || privacyTransitioning(status);
  const privacyWaiting = (scope) => Boolean(scope && (scope.intent || scope.frameHint || privacyTransitioning(scope.privacy.state)));
  const privacyStopping = (scope) => scope?.intent ? !scope.intent.enabled : scope?.privacy.state === 'stopping';
  const privacyChecked = (scope) => scope?.intent?.enabled ?? Boolean(scope && (scope.privacy.state === 'on' ||
    scope.privacy.state === 'starting' || (scope.frameHint && !privacyStopping(scope))));
  const displayGenerationValid = (value, minimum = 0) => integer(value, minimum, Number.MAX_SAFE_INTEGER);
  const combinedDesktop = 'desktop-all';
  function displayOptions(displays, id) {
    if (!Array.isArray(displays) || typeof id !== 'string') return null;
    const ids = new Set();
    let primary = null;
    let combined = null;
    const secondary = [];
    for (const d of displays) {
      if (!d || typeof d.id !== 'string' || !d.id || ids.has(d.id) ||
        !Number.isSafeInteger(d.x) || !Number.isSafeInteger(d.y) ||
        !integer(d.width, 1, Number.MAX_SAFE_INTEGER) || !integer(d.height, 1, Number.MAX_SAFE_INTEGER) ||
        !integer(d.dpiX, 1, Number.MAX_SAFE_INTEGER) || !integer(d.dpiY, 1, Number.MAX_SAFE_INTEGER) ||
        typeof d.primary !== 'boolean' || (d.primary && (primary || d.id === combinedDesktop))) return null;
      ids.add(d.id);
      if (d.id === combinedDesktop && !d.primary) combined = d;
      else if (d.primary) primary = d;
      else secondary.push(d);
    }
    if (id && !ids.has(id)) return null;
    return [...(primary ? [primary] : []), ...secondary, ...(combined ? [combined] : [])].map((d, i) => ({ id: d.id,
      name: d.id === combinedDesktop ? '全部显示器' :
        d.primary ? '主显示器' : secondary.length === 1 ? '副显示器' : `副显示器 ${i + (primary ? 0 : 1)}`,
      size: `${d.width} × ${d.height}`, x: d.x, y: d.y, width: d.width, height: d.height }));
  }
  function overviewTiles(options) {
    const bounds = options?.find((entry) => entry.id === combinedDesktop);
    if (!bounds || !validSize(bounds.width, bounds.height) || options.length < 3 || options.length > 16) return null;
    const tiles = [];
    for (const entry of options) {
      if (entry === bounds) continue;
      const left = entry.x - bounds.x;
      const top = entry.y - bounds.y;
      const right = left + entry.width;
      const bottom = top + entry.height;
      if (!integer(left, 0, bounds.width - 1) || !integer(top, 0, bounds.height - 1) ||
        !integer(right, left + 1, bounds.width) || !integer(bottom, top + 1, bounds.height) ||
        tiles.some((t) => left < t.right && right > t.left && top < t.bottom && bottom > t.top)) return null;
      tiles.push({ entry, left, top, right, bottom });
    }
    if (!tiles.some((t) => t.left === 0) || !tiles.some((t) => t.top === 0) ||
      !tiles.some((t) => t.right === bounds.width) || !tiles.some((t) => t.bottom === bounds.height)) return null;
    return { tiles, width: bounds.width, height: bounds.height };
  }
  function parseDisplayStatus(data) {
    if (typeof data?.displaySelection !== 'boolean' || !displayGenerationValid(data.displayGeneration) ||
      typeof data.displaySwitching !== 'boolean') return null;
    const options = displayOptions(data.displays, data.displayId);
    return { enabled: data.displaySelection, options, key: options ? JSON.stringify(options) : '', id: options ? data.displayId : '',
      overview: overviewTiles(options), generation: data.displayGeneration, switching: data.displaySwitching };
  }
  const displayWaiting = (scope) => Boolean(scope && (scope.display.job || scope.display.waitForStatus || scope.display.status?.switching));
  function maySelectDisplay(scope) {
    const d = scope?.display;
    const status = d?.status;
    return status?.enabled && status.id && status.options?.length > 1 && healthy && hasFrame && !scope.resync &&
      !displayWaiting(scope) && !privacyWaiting(scope) && !scope.post && !document.hidden &&
      d.viewedGeneration > 0 && d.viewedGeneration === d.generation && status.generation === d.viewedGeneration;
  }
  function currentOverview(scope) {
    if (!maySelectDisplay(scope) || scope.display.status.id !== combinedDesktop) return null;
    const overview = scope.display.status.overview;
    return overview?.width === ui.canvas.width && overview.height === ui.canvas.height ? overview : null;
  }
  function updateDisplayChoices(scope) {
    const d = scope?.display;
    const status = d?.status;
    const combined = status?.id === combinedDesktop;
    const overview = currentOverview(scope);
    if (d?.choices && (!overview || d.choices.generation !== d.viewedGeneration || d.choices.key !== status.key)) {
      d.choices = null;
    }
    ui.displayAction.hidden = !status?.enabled || !status.id || !status.overview;
    ui.displayAction.disabled = combined ? !overview : !maySelectDisplay(scope);
    const label = combined ? '选屏' : '多屏';
    if (ui.displayAction.textContent !== label) {
      ui.displayAction.textContent = label;
      ui.displayAction.setAttribute('aria-label', combined ? '从总览选取显示器' : '返回多屏总览');
    }
    const open = Boolean(d?.choices);
    if (ui.displayChoices.hidden === open) ui.displayAction.setAttribute('aria-expanded', String(open));
    if (!open && !ui.displayChoices.hidden) ui.displayChoices.textContent = '';
    ui.displayChoices.hidden = !open;
  }
  function showDisplayChoices(scope, overview) {
    const d = scope.display;
    const choices = { generation: d.viewedGeneration, key: d.status.key };
    d.choices = choices;
    ui.displayChoices.textContent = '';
    for (const { entry, left, top } of overview.tiles) {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'display-choice';
      button.style.left = `${left / overview.width * 100}%`;
      button.style.top = `${top / overview.height * 100}%`;
      button.style.width = `${entry.width / overview.width * 100}%`;
      button.style.height = `${entry.height / overview.height * 100}%`;
      const label = document.createElement('span');
      label.textContent = entry.name;
      button.appendChild(label);
      button.addEventListener('click', () => {
        if (scope !== viewerSession || d.choices !== choices || !currentOverview(scope) ||
          d.viewedGeneration !== choices.generation || d.status.key !== choices.key) return;
        ui.displayAction.focus({ preventScroll: true });
        void switchDisplay(entry.id);
      });
      ui.displayChoices.appendChild(button);
    }
    if (ui.control.checked || pointer || heldKeys.size) void stopInput();
    else updateUi();
    ui.displayChoices.firstElementChild?.focus({ preventScroll: true });
  }
  let displayOptionsKey = '';
  function updateDisplayUi(scope) {
    const d = scope?.display;
    const status = d?.status;
    const showPicker = Boolean(status?.enabled && status.options);
    ui.displayPicker.hidden = !showPicker;
    const key = showPicker ? status.key : '';
    if (key !== displayOptionsKey) {
      displayOptionsKey = key;
      ui.displaySelect.textContent = '';
      if (showPicker) {
        const option = document.createElement('option');
        option.value = '';
        option.textContent = status.options.length ? '等待当前显示器' : '未检测到显示器';
        option.disabled = true;
        ui.displaySelect.appendChild(option);
        for (const entry of status.options) {
          const item = document.createElement('option');
          item.value = entry.id;
          item.textContent = `${entry.name} · ${entry.size}`;
          ui.displaySelect.appendChild(item);
        }
      }
    }
    const selected = showPicker ? status.id : '';
    if (ui.displaySelect.value !== selected) ui.displaySelect.value = selected;
    ui.displaySelect.disabled = !maySelectDisplay(scope);
    const viewedName = status?.generation === d?.viewedGeneration && status?.options?.find((entry) => entry.id === status.id)?.name;
    const name = viewedName || (d?.tagged ? '显示器' : '主显示器');
    if (ui.displayName.textContent !== name) ui.displayName.textContent = name;
    const notice = displayWaiting(scope) ? '正在确认显示器，请稍候…' : d?.resync ? '正在同步完整画面…' : d?.notice || '';
    if (ui.displayState.textContent !== notice) ui.displayState.textContent = notice;
    ui.displayState.hidden = !notice;
    updateDisplayChoices(scope);
  }
  function openViewerSession(data) {
    let privacy = parsePrivacy(data.privacy) || NO_PRIVACY;
    // A connect or POST response alone never confirms that the screen is black.
    if (privacy.state === 'on') privacy = { ...privacy, state: 'starting' };
    const now = performance.now();
    viewerSession = { startedAt: now, measuredSince: now, samples: [], privacy, serverRevision: privacy.revision ?? -1,
      order: 0, intent: null, post: null, notice: '', frameHint: false, frameEpoch: 0, resync: false,
      display: { status: null, tagged: false, generation: 0, viewedGeneration: 0, afterGeneration: null,
        job: null, choices: null, waitForStatus: false, refresh: false, resync: false, notice: '' },
      media: { supported: data.desktopVideoSupported === true && globalThis.DesktopVideo?.privateHost(location.hostname),
        attempt: null, displayed: false, closing: null, intent: null, restart: null, fencedEpoch: 0,
        limits: globalThis.DesktopVideo?.limitsFor(data.desktopVideoLimits),
        notice: '', announce: false, noticeTimer: null, diagnostics: '' },
      lastStatusAt: -Infinity, statusTickAt: -Infinity, statusJob: null, statusTimer: null, statusSeen: false, rtt: null };
    acceptDisplayStatus(viewerSession, data, false);
    if (privacyWaiting(viewerSession)) pauseForPrivacy(viewerSession);
  }
  function dropViewerSession() {
    const scope = viewerSession;
    viewerSession = null;
    ui.statsToggle.checked = false;
    if (!scope) return;
    stopStatusPolling(scope);
    detachDesktopVideo(scope)?.();
    clearTimeout(scope.media.noticeTimer);
    clearTimeout(scope.media.closeTimer);
    scope.post?.controller.abort();
    scope.post?.close?.();
    scope.display.job?.controller.abort();
    scope.display.job?.close?.();
  }
  function requireFullFrame(scope) {
    scope.frameEpoch++;
    scope.resync = true;
    version = -1;
    healthy = false;
    pollAbort?.abort();
  }
  function pauseForPrivacy(scope, releaseVideo = false) {
    const close = detachDesktopVideo(scope, '隐私屏状态变化，已切回 PNG。');
    requireFullFrame(scope);
    if (ui.control.checked || close || releaseVideo) void stopInput();
    close?.();
  }
  function pauseForDisplay(scope) {
    const close = detachDesktopVideo(scope, '显示器状态变化，已切回 PNG。');
    const alreadyPaused = scope.display.resync;
    scope.display.resync = true;
    requireFullFrame(scope);
    close?.();
    // No additional release is needed until a new full frame has made input available again.
    if (!alreadyPaused) return stopInput();
  }
  function expectNewDisplayFrame(display) {
    display.afterGeneration = Math.max(display.afterGeneration ?? 0, display.viewedGeneration);
  }
  function acceptDisplayStatus(scope, data, confirmed = true) {
    const d = scope.display;
    const next = parseDisplayStatus(data);
    if (!next) {
      // Missing optional metadata is normal on legacy servers. It cannot settle an explicit transition.
      if (confirmed) d.refresh = false;
      return;
    }
    if (next.generation < d.generation) return;
    const changed = next.generation > d.generation && (d.generation > 0 || hasFrame);
    const switching = next.switching && !d.status?.switching;
    d.tagged ||= next.enabled || next.generation > 0 || next.switching;
    d.generation = next.generation;
    d.status = next;
    d.refresh = false;
    if (next.switching) {
      expectNewDisplayFrame(d);
      d.waitForStatus = true;
    } else if (confirmed && (d.afterGeneration === null || next.generation > d.afterGeneration)) {
      d.waitForStatus = false;
      d.afterGeneration = null;
    }
    if (changed || switching) void pauseForDisplay(scope);
  }
  function waitForDisplayStatus(scope, transition = false) {
    const d = scope.display;
    if (transition) expectNewDisplayFrame(d);
    d.waitForStatus = true;
    fenceStatus(scope);
    const released = pauseForDisplay(scope);
    updateUi();
    syncStatusPolling(scope);
    return released;
  }
  function updatePrivacyUi() {
    const scope = viewerSession;
    const privacy = scope?.privacy || NO_PRIVACY;
    const waiting = privacyWaiting(scope);
    const stopping = privacyStopping(scope);
    ui.privacy.checked = privacyChecked(scope);
    ui.privacy.indeterminate = waiting;
    ui.privacy.disabled = !scope || !privacy.allowed || (privacy.livePermission && privacy.revision === null) ||
      stopping || displayWaiting(scope) || scope.display.resync || Boolean(document.hidden);
    const reason = PRIVACY_REASONS.get(privacy.reason);
    const progress = stopping ? '正在关闭隐私屏…' : scope?.frameHint && !scope.intent && !privacyTransitioning(privacy.state)
      ? '正在切换隐私屏…' : '正在开启隐私屏…';
    const text = !scope ? '连接后可用' : scope.notice || (waiting ? progress : privacy.state === 'on' ? '隐私屏已开启'
      : privacy.state === 'failed' ? `隐私屏未开启${reason ? `：${reason}` : '：操作失败'}`
        : reason || (privacy.allowed ? '隐私屏已关闭' : '当前会话不支持隐私屏'));
    const unexpected = privacy.state === 'failed' || (reason && !['not_ready', 'unsupported', 'host_disabled'].includes(privacy.reason));
    const notice = !scope ? '' : scope.notice || (waiting ? progress : unexpected ? text : displayWaiting(scope)
      ? '正在确认显示器，请稍候…' : scope.resync ? '正在同步完整画面…' : '');
    if (ui.privacyState.textContent !== text) ui.privacyState.textContent = text;
    if (ui.privacyNotice.textContent !== notice) ui.privacyNotice.textContent = notice;
    ui.privacyNotice.hidden = !notice;
  }
  function desktopVideoDraft(scope) {
    const raw = ui.videoCustom?.value ?? '';
    return globalThis.DesktopVideo?.settingsFor({ quality: ui.videoQuality?.value ?? 'hd', fps: Number(ui.videoFps?.value ?? 30),
      bitrateMbps: /^[0-9]+$/.test(raw) ? Number(raw) : NaN }, scope?.media.limits);
  }
  function updateDesktopVideoSettings(scope, browser) {
    if (!ui.videoSettings) return;
    const media = scope?.media, attempt = media?.attempt, limits = media?.limits;
    const custom = ui.videoQuality.value === 'custom';
    const draft = desktopVideoDraft(scope);
    const invalid = custom && !draft;
    ui.videoSettings.hidden = !media?.supported;
    ui.videoCustomOption.hidden = !custom;
    const max = limits?.maxCustomMbps ?? 30;
    ui.videoCustom.max = String(max);
    ui.videoCustom.setAttribute('aria-invalid', String(invalid));
    if (ui.videoSlider) {
      ui.videoSlider.max = String(max);
      const n = Number(ui.videoCustom.value);
      if (Number.isSafeInteger(n) && n >= 1 && n <= max) ui.videoSlider.value = String(n);
    }
    ui.videoCustomHint.textContent = `${invalid ? '未应用：请输入范围内的整数，不会静默裁剪。' : ''}本次运行上限 ${max} Mbps（会话策略；具体组合仍需协商）；产品上限 500 Mbps 尚未开放，不代表原生支持。`;
    const dirty = attempt && JSON.stringify(draft) !== JSON.stringify(attempt.settings);
    if (ui.videoApply) ui.videoApply.disabled = !browser || !attempt || !draft || !dirty || Boolean(media.restart) || !canUseDesktopVideo(scope);
    if (ui.videoSettingsHint) ui.videoSettingsHint.textContent = invalid ? '自定义请求无效，当前视频或 PNG 保持不变。' :
      media?.restart ? '正在关闭旧视频并获取同屏完整 PNG；确认后应用已提交的设置。控制不会自动恢复。' :
        attempt && dirty ? '设置尚未应用，当前视频保持原配置。点击「应用并重启视频」，或关闭后手动重新开启。' :
          '仅手动开启或点击应用才提交。30 / 60 / 90 / 144 fps 均为请求目标，未验证达标；不支持的组合会拒绝并保留 PNG，不自动降帧。原画不是无损或自动提升分辨率；视频不含音频。';
    if (ui.videoSettingsHint && limits?.physicalMaxFps) ui.videoSettingsHint.textContent +=
      ` 本机当前物理发送路径声明上限 ${limits.physicalMaxFps} fps（不是实测达标或显示器刷新率）；更高请求尚未验证，会明确拒绝不支持的组合。`;
    if (ui.videoSettingsHint && limits?.physicalMaxFps > 30) ui.videoSettingsHint.textContent +=
      ' 超过30 fps会尝试实验性硬件编码，仅限通过校验的720p尺寸、源刷新率及接收能力；默认30 fps保持软件路径，建议先用30验收稳定性。';
  }
  function canUseDesktopVideo(scope) {
    const d = scope?.display;
    return scope === viewerSession && scope?.media.supported && running && session && healthy && hasFrame && version >= 0 &&
      !scope.resync && !d.resync && !displayWaiting(scope) && !privacyWaiting(scope) && !scope.post && !document.hidden &&
      ['off', 'failed'].includes(scope.privacy.state) && d.status?.id !== combinedDesktop &&
      d.viewedGeneration > 0 && d.viewedGeneration === d.generation;
  }
  function updateDesktopVideoUi(scope) {
    if (!ui.videoToggle) return; // Older viewers/tests do not have the optional controls.
    const media = scope?.media;
    const attempt = media?.attempt;
    const supported = Boolean(media?.supported);
    const browser = supported && globalThis.DesktopVideo.supported(ui.video, location.hostname);
    const setText = (node, text) => {
      if (!node) return;
      if (node.textContent !== text) node.textContent = text;
      node.hidden = !text;
    };
    ui.videoToggle.checked = Boolean(attempt || media?.restart);
    ui.videoToggle.disabled = !attempt && !media?.restart && !(browser && !media.closing && canUseDesktopVideo(scope));
    updateDesktopVideoSettings(scope, browser);
    if (ui.videoOption) ui.videoOption.hidden = !supported;
    if (ui.videoPlay) ui.videoPlay.hidden = !attempt?.autoplayBlocked || Boolean(document.hidden);
    const recovering = Boolean(attempt?.recovering);
    const qualityName = { economy: '省流', clear: '清晰', hd: '高清', original: '原画', auto: '自动', custom: '自定义' }[attempt?.settings?.quality] ?? '';
    const recoveryText = `视频恢复中：${attempt?.recoveryReason ?? '正在确认新画面'}。输入已释放；恢复只看，须手动开启控制。`;
    setText(ui.modeText, media?.displayed ? recovering ? '视频恢复中 · 禁止控制' : `视频 · ${qualityName}（预览）` : 'PNG 文字清晰');
    setText(ui.videoNotice, recovering ? recoveryText : media?.announce ? media.notice : '');
    setText(ui.videoDiagnostics, attempt?.diagnostics() ?? media?.diagnostics ?? '');
    setText(ui.videoState, !supported ? '' : recovering ? recoveryText : media.displayed ? '正在显示高清桌面；可手动开启控制。' :
      attempt ? (attempt.autoplayBlocked ? '浏览器未自动播放，请点按播放。' : '准备高清；确认浏览器呈现首帧前继续显示 PNG。') :
        scope.privacy.state === 'on' || privacyWaiting(scope) ? '隐私屏开启或切换期间仅使用 PNG。' :
          media.notice || (!browser ? '此浏览器无法确认高清画面呈现，继续使用 PNG。' :
            ui.videoToggle.disabled ? '等待当前显示器的完整 PNG 画面。' : '手动开启；所选码率与帧率是目标，具体组合需 Windows 编码器和浏览器共同批准。'));
  }
  function videoRequest(auth, body, options) {
    const close = body.op === 'close';
    return api('/api/desktop-video', { method: 'POST', auth, body, json: !close, keepalive: close,
      timeoutMs: close ? 1200 : body.op === 'poll' ? 2500 : 8000, ...options });
  }
  function updateDesktopVideo(scope, attempt) {
    if (scope !== viewerSession || scope.media.attempt !== attempt) return;
    if (!canUseDesktopVideo(scope) || scope.display.viewedGeneration !== attempt.displayGeneration) {
      returnToPng(scope, '当前画面状态已变化。');
      return;
    }
    const ready = attempt.ready();
    const epoch = ready ? attempt.inputEpoch : 0;
    if (scope.media.fencedEpoch !== epoch) {
      scope.media.fencedEpoch = epoch;
      void stopInput(); // A server epoch change or local stale transition never restores the checkbox.
    }
    ui.screenStack.classList.toggle('video-recovering', Boolean(scope.media.displayed && !ready));
    if (!scope.media.displayed && ready) {
      scope.media.displayed = true;
      // Do not invalidate the committed physical coordinates or viewer lease.
      // Only fence any PNG request or decode already in flight at this cutover.
      scope.frameEpoch++;
      pollAbort?.abort();
      ui.screenStack.classList.toggle('video-displaying', true);
      attempt.markDisplayed();
      ui.info.textContent = `${attempt.width} × ${attempt.height} · 高清`;
    }
    updateUi();
    renderStats(scope);
  }
  async function startDesktopVideo(scope, settings = desktopVideoDraft(scope), intent = null) {
    const controller = globalThis.DesktopVideo;
    if (!canUseDesktopVideo(scope) || scope.media.attempt || scope.media.closing || !ui.screenStack ||
        !controller?.supported(ui.video, location.hostname)) return;
    const auth = snapshot();
    const media = scope.media;
    settings = controller.settingsFor(settings, media.limits);
    if (!settings) {
      media.notice = '视频设置无效：请选择有效画质和帧率，自定义须为当前会话上限内的整数 Mbps。自动档能力信息无效时请改用固定档；当前 PNG 保持不变。';
      updateUi();
      return;
    }
    intent ??= { auth, displayGeneration: scope.display.viewedGeneration, retries: 0 };
    media.intent = intent;
    const attempt = new controller.Attempt({ video: ui.video, host: location.hostname, settings, limits: media.limits,
      width: ui.canvas.width, height: ui.canvas.height, displayGeneration: scope.display.viewedGeneration,
      request: (body, options) => videoRequest(auth, body, options),
      onUpdate: () => updateDesktopVideo(scope, attempt),
      onFailure: (message, detail) => {
        if (scope !== viewerSession || media.attempt !== attempt) return;
        if ([401, 403, 409, 410].includes(detail?.status)) {
          signalFault(new ApiError(detail.status), auth);
          return;
        }
        const ladder = media.limits?.[settings.quality];
        const retry = detail?.reason === 'video_stalled' && ladder && intent === media.intent && !intent.retries &&
          performance.now() - attempt.lastPollContact < 1500 && !attempt.transportInterrupted() &&
          attempt.tier + 1 < ladder.length && canUseDesktopVideo(scope);
        if (retry) {
          intent.retries++;
          returnToPng(scope, `${message} 自动画质将仅降一档重试一次。`, { ...settings, tier: attempt.tier + 1 });
        } else returnToPng(scope, message);
      }
    });
    clearTimeout(media.noticeTimer);
    Object.assign(media, { attempt, displayed: false, restart: null, fencedEpoch: 0, notice: '', announce: false, diagnostics: '' });
    // Discard queued input and release the one ordered input request before requesting native media.
    await stopInput({ auth });
    if (scope !== viewerSession || media.attempt !== attempt) return;
    if (!current(auth) || !canUseDesktopVideo(scope)) { returnToPng(scope, '当前画面状态已变化。'); return; }
    syncStatusPolling(scope);
    void attempt.start();
  }
  function detachDesktopVideo(scope, notice = '', keepIntent = false) {
    const media = scope?.media;
    if (!media) return null;
    if (!keepIntent) { media.intent = null; media.restart = null; }
    const attempt = media.attempt;
    if (!attempt) return null;
    const diagnostics = attempt.diagnostics();
    Object.assign(media, { attempt: null, displayed: false, notice, announce: Boolean(notice), diagnostics });
    // The old PNG under the video also must not be exposed as a fresh picture.
    ctx.clearRect(0, 0, ui.canvas.width, ui.canvas.height);
    ui.screenStack.classList.toggle('video-displaying', false);
    ui.screenStack.classList.toggle('video-recovering', false);
    ui.info.textContent = hasFrame ? `${ui.canvas.width} × ${ui.canvas.height}` : '';
    scope.samples.length = 0;
    scope.measuredSince = performance.now();
    clearTimeout(media.noticeTimer);
    if (notice) media.noticeTimer = setTimeout(() => {
      media.announce = false;
      if (scope === viewerSession) updateDesktopVideoUi(scope);
    }, 5500);
    return attempt.stop();
  }
  function returnToPng(scope, message, restartSettings = null) {
    const intent = restartSettings ? scope?.media.intent : null;
    const close = detachDesktopVideo(scope, `${message} 正在重新获取完整 PNG。`, Boolean(intent));
    if (!close) return;
    fenceStatus(scope);
    requireFullFrame(scope);
    if (intent) scope.media.restart = { settings: Object.freeze({ ...restartSettings }), intent,
      frameEpoch: scope.frameEpoch, expires: performance.now() + 12000 };
    const closing = close();
    if (closing) {
      const media = scope.media;
      media.closing = closing;
      // A failed close must not block PNG indefinitely. The server's short
      // media lease will expire without polls, and PNG can return pending until then.
      const unlock = () => {
        if (media.closing !== closing) return;
        clearTimeout(media.closeTimer);
        media.closing = null;
        if (scope === viewerSession) updateUi();
      };
      media.closeTimer = setTimeout(unlock, 1400);
      void closing.then(unlock);
    }
    void stopInput();
    renderStats(scope);
    syncStatusPolling(scope);
  }
  function resumeDesktopVideoAfterPng(scope, frame) {
    const ticket = scope.media.restart;
    if (!ticket || !frame.full || !frame.tiles.length) return;
    const { intent, settings } = ticket;
    const valid = ticket.frameEpoch === scope.frameEpoch && performance.now() <= ticket.expires && current(intent.auth) &&
      scope.media.intent === intent && scope.display.viewedGeneration === intent.displayGeneration && canUseDesktopVideo(scope);
    scope.media.restart = null;
    if (!valid) { scope.media.intent = null; return; }
    void startDesktopVideo(scope, settings, intent);
  }
  function applyDesktopVideoSettings() {
    const scope = viewerSession, settings = desktopVideoDraft(scope);
    if (!scope?.media.attempt || !settings || !canUseDesktopVideo(scope) || scope.media.restart) return;
    scope.media.intent = { auth: snapshot(), displayGeneration: scope.display.viewedGeneration, retries: 0 };
    returnToPng(scope, '正在应用视频设置，旧输入已释放。', settings);
  }
  function currentMediaKey() {
    const media = viewerSession?.media;
    return media?.displayed && media.attempt?.ready() ? media.attempt.key : undefined;
  }
  function currentMediaEpoch() {
    const media = viewerSession?.media;
    return media?.displayed && media.attempt?.ready() ? media.attempt.inputEpoch : undefined;
  }
  function releasePending() { return releases.length > 0; }
  function controlAvailable() {
    const media = viewerSession?.media;
    return running && Boolean(session) && healthy && hasFrame && !viewerSession?.resync &&
      !viewerSession?.display.choices && !displayWaiting(viewerSession) &&
      (!media?.attempt || (media.displayed && media.attempt.ready() && canUseDesktopVideo(viewerSession))) &&
      !releasePending() && !document.hidden;
  }
  function canControl() { return ui.control.checked && controlAvailable(); }
  function updateUi() {
    const idle = !running && !disconnecting;
    updateDisplayUi(viewerSession);
    const control = canControl();
    ui.form.hidden = !idle || remembered;
    ui.rememberedActions.hidden = !idle || !remembered;
    ui.rememberOption.hidden = !pairingSupported;
    ui.connect.disabled = !idle || pairingBusy;
    ui.token.disabled = !idle || pairingBusy;
    ui.phone.disabled = !accountMode || !idle || pairingBusy;
    ui.remember.disabled = !idle || pairingBusy;
    ui.reconnect.disabled = !idle || pairingBusy;
    ui.forget.hidden = !remembered || idle;
    ui.forget.disabled = pairingBusy || disconnecting;
    ui.forgetOffline.disabled = pairingBusy;
    ui.disconnect.hidden = idle;
    ui.disconnect.disabled = !running || disconnecting;
    ui.control.disabled = !controlAvailable();
    updateDesktopVideoUi(viewerSession);
    ui.zoomIn.disabled = !hasFrame;
    ui.zoomOut.disabled = !hasFrame;
    ui.fullscreen.disabled = changingFullscreen || (!hasFrame && !isExpanded());
    ui.release.disabled = !running || !session;
    ui.status.disabled = !running || !session;
    ui.statsToggle.disabled = !viewerSession || Boolean(document.hidden);
    ui.statsPanel.hidden = !viewerSession || !ui.statsToggle.checked || Boolean(document.hidden);
    updatePrivacyUi();
    ui.send.disabled = !control || !ui.text.value.length;
    ui.canvas.tabIndex = control ? 0 : -1;
    ui.viewport.classList.toggle('controlling', control);
  }
  function resetLocalInput() {
    heldKeys.clear();
    wheelRemainder = 0;
    composing = false;
    if (pointer) {
      const id = pointer.id;
      pointer = null;
      if (ui.canvas.hasPointerCapture(id)) ui.canvas.releasePointerCapture(id);
    }
  }

  // Explicit zoom is applied as real layout size (not a CSS transform) so pointer
  // coordinates from getBoundingClientRect stay accurate.
  const ZOOM_LEVELS = [0.1, 0.15, 0.2, 0.25, 0.33, 0.5, 0.67, 0.75, 1, 1.25, 1.5, 2, 3, 4];
  let zoom = 0;
  function applyZoom() {
    const { width, height } = ui.canvas;
    const fit = !zoom && ui.view.value === 'fit';
    ui.viewport.classList.toggle('fit', fit);
    ui.viewport.classList.toggle('zoom', zoom > 0);
    const scale = zoom || (fit ? Math.min(ui.viewport.clientWidth / width, ui.viewport.clientHeight / height) : 1);
    if (!(scale > 0)) return;
    const displayWidth = Math.max(1, Math.floor(width * scale)) + 'px';
    const displayHeight = Math.max(1, Math.floor(height * scale)) + 'px';
    if (ui.canvas.style.width !== displayWidth || ui.canvas.style.height !== displayHeight) {
      if (pointer) void stopInput({ disable: false });
      ui.canvas.style.width = displayWidth;
      ui.canvas.style.height = displayHeight;
    }
    if (fit) { ui.viewport.scrollLeft = 0; ui.viewport.scrollTop = 0; }
  }
  function stepZoom(direction) {
    if (!hasFrame) return;
    const current = zoom || ui.canvas.getBoundingClientRect().width / ui.canvas.width;
    const next = direction > 0 ? ZOOM_LEVELS.find((level) => level > current)
      : [...ZOOM_LEVELS].reverse().find((level) => level < current);
    if (next === undefined) return;
    zoom = next;
    ui.view.value = 'custom';
    applyZoom();
  }

  // A release is a barrier behind the one in-flight input request, never an
  // unordered parallel fetch. Old pending events are discarded, not replayed.
  function stopInput({ disable = true, auth = snapshot() } = {}) {
    inputEpoch++;
    inputQueue.length = 0;
    resetLocalInput();
    if (disable) ui.control.checked = false;
    if (!auth.session) { updateUi(); return Promise.resolve(); }
    let job = releases.find((item) => item.auth.session === auth.session && item.auth.generation === auth.generation);
    if (!job) {
      job = { auth, waiters: [] };
      releases.push(job);
    }
    const done = new Promise((resolve) => job.waiters.push(resolve));
    updateUi();
    void pumpInputs();
    return done;
  }
  function signalFault(error, auth) {
    if (!current(auth)) return;
    // Preserve a terminal authentication/session error over a later abort.
    if (!pendingFault || [401, 403, 409, 410].includes(error.status)) pendingFault = error;
    healthy = false;
    detachDesktopVideo(viewerSession, '连接或输入异常，正在切回 PNG。')?.();
    ui.control.checked = false;
    overlay('连接或输入异常 · 已暂停控制', '正在确认连接；旧画面不可操作，恢复后请重新启用远程输入。', true);
    if (pollAbort) pollAbort.abort();
    updateUi();
  }
  function enqueue(event) {
    if (!canControl()) return false;
    // The server expects display-local coordinates and the generation actually painted when they were mapped.
    const displayGeneration = viewerSession.display.viewedGeneration;
    const mediaKey = currentMediaKey(), mediaEpoch = currentMediaEpoch();
    const body = { ...event, ...(displayGeneration ? { displayGeneration } : {}), ...(mediaKey ? { mediaKey, mediaEpoch } : {}) };
    const item = { event: body, epoch: inputEpoch, at: performance.now(), auth: snapshot() };
    const last = inputQueue[inputQueue.length - 1];
    // Only replace the last pending move: never cross button/key/text boundaries.
    if (event.type === 'move' && last && last.event.type === 'move' && last.epoch === inputEpoch) {
      inputQueue[inputQueue.length - 1] = item;
    } else {
      if (inputQueue.length >= LIMIT.queue) {
        ui.diagnostic.textContent = '输入过快，队列已清空并释放；请重新启用远程输入。';
        void stopInput();
        return false;
      }
      inputQueue.push(item);
    }
    void pumpInputs();
    return true;
  }
  async function pumpInputs() {
    if (pumping) return;
    pumping = true;
    try {
      while (releases.length || inputQueue.length) {
        if (releases.length) {
          // Keep the job in the list until acknowledged so no new input can pass it.
          const job = releases[0];
          try { await api('/api/release', { method: 'POST', auth: job.auth }); }
          catch (error) { signalFault(error, job.auth); }
          releases.shift();
          for (const resolve of job.waiters) resolve();
          updateUi();
          continue;
        }
        const item = inputQueue.shift();
        if (!current(item.auth) || item.epoch !== inputEpoch || !canControl() ||
          (item.event.displayGeneration ?? 0) !== viewerSession.display.viewedGeneration || item.event.mediaKey !== currentMediaKey() ||
          item.event.mediaEpoch !== currentMediaEpoch()) continue;
        if (performance.now() - item.at > LIMIT.eventAge) {
          ui.diagnostic.textContent = '输入已过期，已丢弃并释放；请重新启用远程输入。';
          void stopInput();
          continue;
        }
        try { await api('/api/input', { method: 'POST', body: item.event, auth: item.auth }); }
        catch (error) {
          if (!current(item.auth) || item.epoch !== inputEpoch) continue;
          if (error.status === 412 && item.event.mediaKey && viewerSession.media.attempt?.key === item.event.mediaKey) {
            viewerSession.media.attempt.pause('input');
            void stopInput();
            void checkStatus(viewerSession);
          } else if (error.status === 412 && item.event.displayGeneration) {
            viewerSession.display.notice = '所查看的显示器已更新，请重新启用控制。';
            void waitForDisplayStatus(viewerSession);
          } else {
            signalFault(error, item.auth);
            void stopInput({ auth: item.auth });
          }
        }
      }
    } finally { pumping = false; updateUi(); }
  }

  function observeFrameDisplay(scope, frame) {
    const d = scope.display;
    const seen = frame?.displayGeneration;
    if (seen === undefined && !d.tagged) return 0; // Legacy servers omitted the field entirely.
    if (!displayGenerationValid(seen, 1)) throw new ApiError(0, '画面显示器版本不合法');
    d.tagged = true;
    if (seen < d.generation) return null; // Never let a delayed full frame roll back the canvas.
    if (seen > d.generation) {
      const changed = d.generation > 0 || hasFrame;
      d.generation = seen;
      d.refresh = true;
      if (changed) {
        fenceStatus(scope);
        void pauseForDisplay(scope);
      }
      syncStatusPolling(scope);
      // The request may have used the old display's version, even at identical dimensions.
      if (changed) return null;
    }
    return seen;
  }
  function validateFrame(frame) {
    if (!frame || typeof frame !== 'object' || !validSize(frame.width, frame.height) ||
      !integer(frame.version, 0, Number.MAX_SAFE_INTEGER) || frame.version < version ||
      typeof frame.full !== 'boolean' || !Array.isArray(frame.tiles) || frame.tiles.length > LIMIT.tiles) {
      throw new ApiError(0, '画面元数据不合法或超过安全限制');
    }
    const changedSize = !hasFrame || frame.width !== ui.canvas.width || frame.height !== ui.canvas.height;
    if ((version === -1 || changedSize) && !frame.full) throw new ApiError(0, '需要完整画面，服务端却返回了增量');
    if (frame.full && frame.tiles.length === 0) throw new ApiError(0, '完整画面没有图块');
    let pixels = 0;
    let encoded = 0;
    for (const tile of frame.tiles) {
      if (!tile || !integer(tile.x, 0, frame.width - 1) || !integer(tile.y, 0, frame.height - 1) ||
        !integer(tile.w, 1, frame.width) || !integer(tile.h, 1, frame.height) ||
        tile.x + tile.w > frame.width || tile.y + tile.h > frame.height ||
        typeof tile.png !== 'string' || tile.png.length === 0 || tile.png.length % 4 !== 0) {
        throw new ApiError(0, '图块边界或 PNG 数据不合法');
      }
      pixels += tile.w * tile.h;
      encoded += tile.png.length;
      if (pixels > LIMIT.tilePixels || encoded > LIMIT.pngChars) throw new ApiError(0, '图块超过安全限制');
    }
    if (frame.full && !coversScreen(frame)) throw new ApiError(0, '完整画面没有覆盖当前显示器');
  }
  // A full frame must cover the entire screen, even if the server splits it.
  function coversScreen(frame) {
    const edges = [...new Set([0, frame.height, ...frame.tiles.flatMap((t) => [t.y, t.y + t.h])])].sort((a, b) => a - b);
    for (let i = 0; i < edges.length - 1; i++) {
      const intervals = frame.tiles.filter((t) => t.y <= edges[i] && t.y + t.h >= edges[i + 1])
        .map((t) => [t.x, t.x + t.w]).sort((a, b) => a[0] - b[0]);
      let end = 0;
      for (const range of intervals) { if (range[0] > end) return false; end = Math.max(end, range[1]); }
      if (end < frame.width) return false;
    }
    return true;
  }
  async function decodeTile(tile) {
    // Inspect PNG IHDR before asking the browser to allocate decoded pixels.
    let binary;
    try { binary = atob(tile.png); } catch (_) { throw new ApiError(0, '图块不是有效 Base64'); }
    const data = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) data[i] = binary.charCodeAt(i);
    const signature = [137, 80, 78, 71, 13, 10, 26, 10];
    if (data.length < 33 || !signature.every((byte, i) => data[i] === byte)) throw new ApiError(0, '图块不是 PNG');
    const header = new DataView(data.buffer);
    if (header.getUint32(8) !== 13 || header.getUint32(12) !== 0x49484452 ||
      header.getUint32(16) !== tile.w || header.getUint32(20) !== tile.h) {
      throw new ApiError(0, 'PNG 尺寸与图块不一致');
    }
    const url = URL.createObjectURL(new Blob([data], { type: 'image/png' }));
    const image = new Image();
    let timer;
    try {
      await new Promise((resolve, reject) => {
        timer = setTimeout(() => { image.src = ''; reject(new ApiError(0, 'PNG 解码超时')); }, 8000);
        image.onload = resolve;
        image.onerror = () => reject(new ApiError(0, 'PNG 解码失败'));
        image.src = url;
      });
      if (image.naturalWidth !== tile.w || image.naturalHeight !== tile.h) throw new ApiError(0, 'PNG 解码尺寸不一致');
      return image;
    } finally { clearTimeout(timer); URL.revokeObjectURL(url); }
  }
  const frameCurrent = (scope, epoch, auth) => current(auth) && viewerSession === scope &&
    scope.frameEpoch === epoch && !document.hidden;
  async function applyFrame(frame, auth, stillFresh) {
    validateFrame(frame);
    if (!frame.tiles.length) { version = frame.version; return null; }
    applying = true;
    updateUi();
    const drawAt = performance.now();
    // Work offscreen: a failed tile never exposes a partially applied batch.
    const staging = document.createElement('canvas');
    staging.width = frame.width;
    staging.height = frame.height;
    const paint = staging.getContext('2d', { alpha: false });
    try {
      if (!paint) throw new ApiError(0, '无法分配画布');
      if (!frame.full) paint.drawImage(ui.canvas, 0, 0);
      for (const tile of frame.tiles) {
        const image = await decodeTile(tile); // Deliberately sequential decode + draw.
        if (!stillFresh()) { image.src = ''; return null; }
        paint.drawImage(image, tile.x, tile.y, tile.w, tile.h);
        image.src = '';
      }
      const decodedMs = performance.now() - drawAt;
      const resized = ui.canvas.width !== frame.width || ui.canvas.height !== frame.height;
      // Dropping stale mapped coordinates is mandatory on a resolution change.
      if (resized && hasFrame && !viewerSession?.display.resync) await stopInput();
      if (!stillFresh()) return null;
      const submitAt = performance.now(); // Exclude any asynchronous input release above from frame processing time.
      if (resized) { ui.canvas.width = frame.width; ui.canvas.height = frame.height; applyZoom(); }
      ctx.drawImage(staging, 0, 0);
      version = frame.version; // Commit only after every decode and draw succeeded.
      hasFrame = true;
      return decodedMs + (performance.now() - submitAt);
    } finally {
      staging.width = 1;
      staging.height = 1;
      if (generation === auth.generation) { applying = false; updateUi(); }
    }
  }

  function rememberViewerSample(scope, requestAt, bytes, failed) {
    const now = performance.now();
    if (scope.samples.length === 120) scope.samples.shift();
    const sample = { at: now, requestMs: now - requestAt, bytes: bytes ?? 0, failed, drawAt: null, drawMs: null };
    scope.samples.push(sample);
    return sample;
  }

  function latencyText(p50, p95, samples) {
    if (!integer(samples, 1, 120) || !Number.isFinite(p50) || !Number.isFinite(p95) ||
        p50 < 0 || p95 < p50) return '暂无';
    return `${p50.toFixed(1)} / ${p95.toFixed(1)} ms（${samples} 次）`;
  }
  const hostLatency = (stat) => latencyText(stat?.p50 / 1000, stat?.p95 / 1000, stat?.samples);
  const actualRate = (rate) => Number.isFinite(rate) && rate >= 0 ? rate.toFixed(1) : '暂无';

  function statsWindow(scope, now) {
    return {
      requests: scope.samples.filter((s) => now - s.at <= STATS_WINDOW),
      draws: scope.samples.filter((s) => s.drawAt !== null && now - s.drawAt <= STATS_WINDOW),
      span: Math.min(STATS_WINDOW, now - scope.measuredSince)
    };
  }
  function viewerTimingLines(scope, now) {
    const { requests, draws, span } = statsWindow(scope, now);
    const summarize = (values) => {
      values.sort((a, b) => a - b);
      const n = values.length;
      return latencyText(values[Math.ceil(n * 0.5) - 1], values[Math.ceil(n * 0.95) - 1], n);
    };
    const rate = scope.samples.length && span >= 250 ? draws.length * 1000 / span : -1;
    return [
      `网页取帧（含传输和 JSON）：${summarize(requests.filter((s) => !s.failed).map((s) => s.requestMs))}`,
      `PNG 解码和画布提交：${summarize(draws.map((s) => s.drawMs))}；提交 ${actualRate(rate)} 帧/秒`
    ];
  }
  function renderStats(scope) {
    if (!ui.statsToggle.checked || document.hidden || scope !== viewerSession) return;
    const now = performance.now();
    const seconds = Math.floor((now - scope.startedAt) / 1000);
    const elapsed = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
      .map((n) => String(n).padStart(2, '0')).join(':');
    const { requests, draws, span } = statsWindow(scope, now);
    const measured = span >= 250 && scope.samples.length > 0;
    const bytes = requests.reduce((sum, s) => sum + s.bytes, 0);
    const failed = requests.filter((s) => s.failed).length;
    const rtt = scope.rtt && now - scope.rtt.at <= 3 * STATUS_INTERVAL ? Math.round(scope.rtt.ms) : '--';
    const frameMs = draws.length ? Math.round(draws.reduce((sum, s) => sum + s.drawMs, 0) / draws.length) : '--';
    const source = `源 ${hasFrame ? `${ui.canvas.width}×${ui.canvas.height}` : '--'}`;
    const media = scope.media.displayed ? scope.media.attempt.metrics() : null;
    const values = media ? [elapsed, `WebRTC/UDP · ${media.codec}`, `${media.rate?.toFixed(1) ?? '--'} fps`,
      `接收 ${media.receiveMbps?.toFixed(2) ?? '未知'} Mbps · 目标 ${media.target}`,
      `状态 RTT ${rtt} ms`, `解码 ${media.decoded ?? '—'} / 呈现 ${media.presented}`, `ICE ${media.ice} · DTLS ${media.dtls}`,
      `输出 ${media.output} · ${source}`] : [elapsed, location.protocol === 'https:' ? 'HTTPS/TCP' : 'HTTP/TCP',
      `${measured ? (draws.length * 1000 / span).toFixed(1) : '--'} fps`, `${measured ? (bytes * 8 / span).toFixed(1) : '--'} Kbps`,
      `RTT ${rtt} ms`, `帧处理 ${frameMs} ms`,
      `取帧失败 ${requests.length ? `${(100 * failed / requests.length).toFixed(1)}% (${failed}/${requests.length})` : '--'}`, source];
    ui.stats.forEach((element, i) => { if (element.textContent !== values[i]) element.textContent = values[i]; });
  }

  function abortStatus(scope) {
    const job = scope.statusJob;
    scope.statusJob = null;
    job?.controller.abort();
  }
  function fenceStatus(scope) {
    scope.order++;
    abortStatus(scope);
  }
  function stopStatusPolling(scope) {
    clearTimeout(scope.statusTimer);
    scope.statusTimer = null;
    abortStatus(scope);
  }
  function syncStatusPolling(scope = viewerSession) {
    if (!scope || scope !== viewerSession) return;
    const display = scope.display;
    const wanted = ui.statsToggle.checked || privacyWaiting(scope) || scope.privacy.state === 'on' || scope.media.attempt ||
      displayWaiting(scope) || display.refresh || (ui.menu.open && (display.status?.enabled || scope.privacy.livePermission));
    if (document.hidden || !wanted) {
      clearTimeout(scope.statusTimer);
      scope.statusTimer = null;
      if (document.hidden || !scope.statusJob?.report) abortStatus(scope);
      return;
    }
    if (scope.statusTimer !== null) return;
    const nextAt = Math.max(scope.lastStatusAt, scope.statusTickAt) + STATUS_INTERVAL;
    scope.statusTimer = setTimeout(() => {
      scope.statusTimer = null;
      if (scope !== viewerSession || document.hidden) return;
      scope.statusTickAt = performance.now();
      renderStats(scope);
      // Share the single in-flight GET with manual diagnostics. Never start a GET
      // between serialized writes; only a subsequent status can confirm them.
      if (scope.statusTickAt - scope.lastStatusAt >= STATUS_INTERVAL - 5) void checkStatus(scope, false);
      syncStatusPolling(scope);
    }, Math.max(0, nextAt - performance.now()));
  }
  function checkStatus(scope = viewerSession, report = true) {
    const auth = snapshot();
    if (!scope || scope !== viewerSession || !auth.session || !current(auth) || document.hidden || scope.post || scope.display.job) return;
    if (scope.statusJob) {
      scope.statusJob.report ||= report;
      return scope.statusJob.done;
    }
    const job = { controller: new AbortController(), order: scope.order, report };
    scope.statusJob = job;
    scope.lastStatusAt = performance.now();
    job.done = readStatus(scope, job, auth);
    return job.done;
  }
  function acceptPrivacyStatus(scope, value) {
    const next = parsePrivacy(value);
    if (!next) {
      if (privacyWaiting(scope) || scope.privacy.state === 'on') scope.notice = '隐私屏状态暂未确认，正在重试。';
      return;
    }
    if (next.revision !== null && next.revision < scope.serverRevision) return;
    if (next.revision !== null) scope.serverRevision = next.revision;
    const previous = scope.privacy;
    scope.privacy = next;
    scope.intent = null;
    scope.frameHint = false;
    scope.notice = '';
    const activeChange = previous.state !== next.state && (privacyActive(previous.state) || privacyActive(next.state));
    const nativeGuardChanged = scope.media.attempt && (previous.state !== next.state || previous.allowed !== next.allowed);
    if (activeChange || nativeGuardChanged) pauseForPrivacy(scope);
  }
  async function readStatus(scope, job, auth) {
    const started = scope.lastStatusAt;
    const stillCurrent = () => current(auth) && scope === viewerSession && scope.statusJob === job &&
      scope.order === job.order && !document.hidden;
    try {
      const data = await api('/api/status', { auth, json: true, signal: job.controller.signal });
      if (!stillCurrent()) return;
      if (!data || typeof data !== 'object' || Array.isArray(data)) throw new ApiError(0, '状态响应不合法');
      const now = performance.now();
      scope.rtt = { at: now, ms: now - started };
      scope.statusSeen = true;
      acceptDisplayStatus(scope, data);
      acceptPrivacyStatus(scope, data.privacy);
      demo = data.demo === true;
      if (job.report) {
        reportCaptureStatus(data, scope, now);
        if (data.captureHealthy === false && data.captureStarting !== true && !scope.resync) {
          signalFault(new ApiError(503), auth);
          void stopInput();
        }
      }
    } catch (error) {
      if (!stillCurrent()) return;
      scope.rtt = null;
      if (job.report) ui.diagnostic.textContent = '采集状态查询失败；请检查主机、网络与会话。';
      if (privacyWaiting(scope) || scope.privacy.state === 'on') scope.notice = '隐私屏状态暂未确认，正在重试。';
      if ([401, 403, 409, 410].includes(error.status)) { signalFault(error, auth); void stopInput(); }
    } finally {
      if (scope.statusJob === job) {
        scope.statusJob = null;
        updateUi();
        renderStats(scope);
        syncStatusPolling(scope);
      }
    }
  }
  function reportCaptureStatus(data, scope, now) {
    const capture = data.captureStarting === true ? '等待首帧' : typeof data.captureHealthy === 'boolean'
      ? (data.captureHealthy ? '正常' : '不可用') : '未知';
    const age = Number.isFinite(data.lastFrameAgeMs) && data.lastFrameAgeMs >= 0 ? `${Math.round(data.lastFrameAgeMs)} ms` : '未知';
    const mode = demo ? '【演示模式：不采集或控制真实桌面】 ' : '';
    const backend = data.captureBackend === 'windows-dxgi' ? 'Windows DXGI（未回退）'
      : data.captureBackend === 'windows-gdi' ? 'Windows GDI'
        : data.captureBackend === 'robot' ? 'Java Robot（回退）' : demo ? '合成画面' : '未确认';
    const reason = typeof data.captureError === 'string' && data.captureError.length <= 140
      ? `；${data.captureError}` : '';
    const timing = data.timing;
    const restarts = integer(data.restarts, 0, Number.MAX_SAFE_INTEGER) ? `；异常退出或重启：${data.restarts} 次` : '';
    ui.diagnostic.textContent = [
      `${mode}采集状态：${capture}；${backend}；最近更新：${age}${restarts}${reason}`,
      '最近约 5 秒 · 耗时为 P50 / P95，分项不能相加当作操作延迟',
      `${demo ? '生成测试卡' : '取帧与光标合成'}：${hostLatency(timing?.captureUs)}；采集 ${actualRate(timing?.captureMilliHz / 1000)} 轮/秒`,
      `图块比对与 PNG：${hostLatency(timing?.pngUs)}；主机更新 ${actualRate(timing?.updateMilliHz / 1000)} 帧/秒`,
      ...viewerTimingLines(scope, now),
      `主机输入入队到执行确认：${hostLatency(timing?.inputAckUs)}（不是看到画面的时间）`
    ].join('\n');
  }
  async function sendPrivacy(scope) {
    if (scope !== viewerSession || scope.post || !scope.intent) return;
    const auth = snapshot();
    const intent = scope.intent;
    const job = { controller: new AbortController(), close: intent.close };
    scope.post = job;
    const stillCurrent = () => current(auth) && scope === viewerSession && scope.intent === intent;
    try {
      const body = { enabled: intent.enabled };
      if (intent.enabled && intent.revision !== null) body.revision = intent.revision;
      const data = await api('/api/privacy', { method: 'POST', auth, body,
        json: true, signal: job.controller.signal });
      if (!stillCurrent()) return;
      const reply = parsePrivacy(data?.privacy);
      if (!reply) throw new ApiError(0, '隐私屏响应不合法');
      if (reply.revision !== null) scope.serverRevision = Math.max(scope.serverRevision, reply.revision);
      // POST acknowledges an asynchronous request, not actual ON. Keep the user's
      // checkbox intent until a status requested after the write observes it.
    } catch (error) {
      if (!stillCurrent()) return;
      scope.notice = error.status === 412 ? 'Windows 隐私屏状态已更新，正在重新核对；不会自动开启。' : '隐私屏请求未确认，正在核对。';
      if ([401, 403, 409, 410].includes(error.status)) signalFault(error, auth);
    } finally {
      job.close?.();
      scope.post = null;
      if (current(auth) && scope === viewerSession) {
        // A user can uncheck while the previous POST is still in flight. Submit
        // that cancellation next, never let concurrent mutations arrive reversed.
        if (scope.intent !== intent && scope.intent) void sendPrivacy(scope);
        updateUi();
        syncStatusPolling(scope);
      }
    }
  }
  async function switchDisplay(id) {
    const scope = viewerSession;
    const d = scope?.display;
    if (!maySelectDisplay(scope) || id === d.status.id || !d.status.options.some((option) => option.id === id)) {
      updateUi();
      return;
    }
    const auth = snapshot();
    const body = { id, displayGeneration: d.viewedGeneration };
    const job = { controller: new AbortController() };
    const receipt = {};
    const stillCurrent = () => current(auth) && viewerSession === scope && d.job === job;
    d.job = job;
    d.notice = '';
    // Blank now, but let /api/display consume the last delivered generation
    // and stop the sender before best-effort closing its old key.
    job.close = detachDesktopVideo(scope, '切换显示器，已切回 PNG。');
    try {
      // Finish the ordered release after any old in-flight input before changing targets.
      await waitForDisplayStatus(scope);
      if (!stillCurrent() || document.hidden || pendingFault) return;
      const data = await api('/api/display', { method: 'POST', body, auth, signal: job.controller.signal,
        json: true, receipt, acceptStatus: 412 });
      if (!stillCurrent()) return;
      if (receipt.status === 202) expectNewDisplayFrame(d);
      acceptDisplayStatus(scope, data, false);
      if (receipt.status === 412) d.notice = '所查看的显示器已更新，请确认后重试。';
    } catch (error) {
      if (!stillCurrent()) return;
      const status = receipt.status ?? error.status;
      if (status === 202) expectNewDisplayFrame(d);
      if (status === 412) d.notice = '所查看的显示器已更新，请确认后重试。';
      else if (status === 400 || status === 404) {
        // The server rejected the operation; the old generation may still be current.
        if (status === 404) d.status = { ...d.status, enabled: false };
        d.notice = status === 400 ? '显示器不可用，请确认后重试。' : '当前会话不支持切换显示器。';
        d.waitForStatus = false;
        d.refresh = true;
      } else {
        d.notice = '切换请求未确认，正在核对显示器。';
        if ([401, 403, 409, 410].includes(status)) signalFault(error, auth);
      }
    } finally {
      job.close?.();
      if (stillCurrent()) {
        d.job = null;
        updateUi();
        syncStatusPolling(scope);
      }
    }
  }
  function errorDescription(error) {
    if (error.status === 503) return ['采集不可用 · 禁止控制', dxgi
      ? 'DXGI 正在重试，没有切回旧抓屏。请确认 Windows 已解锁；仍失败时可在本机停用并勾选「兼容抓屏」重启。'
      : '服务端无法采集主显示器，正在退避重试。请检查 Windows 登录状态、锁屏与采集权限。'];
    if (error.status === 409) return ['已有控制者 · 等待空闲', '不会抢占现有会话；仅在服务端允许后重新连接。'];
    if (error.status === 410) return ['会话已过期 · 重新连接', '旧事件已丢弃，不会重放；连接恢复后需要重新启用输入。'];
    return ['画面或连接异常 · 禁止控制', '正在重新请求完整画面。请检查网络与主机；恢复前旧画面不可操作。'];
  }
  async function runLoop(id) {
    while (running && generation === id) {
      const started = performance.now();
      let liveFrame;
      try {
        if (pendingFault) throw pendingFault;
        if (document.hidden) { await sleep(300); continue; }
        if (!session) {
          state(failures ? '正在重连' : '连接中');
          pollAbort = new AbortController();
          const connectAuth = snapshot();
          const wantsPairing = rememberRequested;
          const loginBody = { ...enteredAccount };
          if (wantsPairing) loginBody.remember = true;
          const data = await api('/api/connect', { method: 'POST', auth: connectAuth,
            body: loginBody, pairing: wantsPairing, signal: pollAbort.signal, json: true });
          if (generation === id) enteredAccount = null;
          const validSession = data && typeof data.session === 'string' && data.session.length > 0 &&
            data.session.length <= 512 && !/[\r\n]/.test(data.session);
          if (!running || generation !== id) {
            if (validSession) void api('/api/disconnect', { method: 'POST',
              auth: { ...connectAuth, session: data.session } }).catch(() => {});
            return;
          }
          if (!validSession) throw new ApiError(0, '连接响应不合法');
          // Retain the granted id even if other metadata is malformed: a retry
          // must not leak the granted lease or accidentally ask for another one.
          session = data.session;
          dxgi = data.captureMode === 'dxgi';
          const sizePending = data.width === 0 && data.height === 0;
          const validMetadata = (sizePending || validSize(data.width, data.height)) &&
            integer(data.version, 0, Number.MAX_SAFE_INTEGER) && Number.isFinite(data.fps) && data.fps >= 0;
          version = -1;
          hasFrame = false;
          healthy = false;
          ui.control.checked = false;
          openViewerSession(validMetadata ? data : {});
          if (!validMetadata) throw new ApiError(0, '连接响应不合法');
          if (wantsPairing) {
            rememberRequested = false;
            ui.remember.checked = accountMode;
            remembered = data.remembered === true;
          }
          overlay('正在获取画面', '收到首帧后可开启右上角的「控制」。');
          updateUi();
          void checkStatus();
          syncStatusPolling();
          if (wantsPairing) void confirmPairing(id);
        }
        const scope = viewerSession;
        if (document.hidden || privacyWaiting(scope) || displayWaiting(scope) || scope.media.displayed || scope.media.closing) {
          await sleep(200); // PNG pauses for transitions and while native polls own the displayed feed.
          continue;
        }
        const auth = snapshot();
        const epoch = scope.frameEpoch;
        liveFrame = () => frameCurrent(scope, epoch, auth);
        pollAbort = new AbortController();
        const requestAt = performance.now();
        const receipt = {};
        let frame;
        try {
          frame = await api(`/api/frame?after=${version}`, {
            auth, signal: pollAbort.signal, json: true, maxBytes: LIMIT.frameBytes, receipt
          });
        } catch (error) {
          if (liveFrame() && !pendingFault) rememberViewerSample(scope, requestAt, receipt.bytes, true);
          throw error;
        }
        if (!current(auth)) return;
        if (pendingFault) throw pendingFault;
        if (!liveFrame()) continue;
        const sample = rememberViewerSample(scope, requestAt, receipt.bytes, false);
        if (receipt.status === 202) {
          const displayPending = frame?.displayTransition === true;
          const privacyPending = frame?.privacyTransition === true;
          // Cutover can race an in-flight PNG request. A lost close can also
          // leave this response until the bounded server-side media lease ends.
          const desktopPending = scope.media.supported && frame?.desktopVideo === true;
          if (frame?.pending !== true || (hasFrame && !scope.resync && !displayPending && !privacyPending && !desktopPending)) {
            throw new ApiError(0, '画面等待响应不合法');
          }
          // Ignore all returned frame metadata, even a plausible old full frame. Both flags can apply.
          if (privacyPending) scope.frameHint = true;
          if (displayPending) void waitForDisplayStatus(scope, true);
          else if (privacyPending) {
            fenceStatus(scope);
            pauseForPrivacy(scope);
            updateUi();
            syncStatusPolling(scope);
          } else if (desktopPending && !scope.media.attempt && !scope.resync) {
            requireFullFrame(scope);
            void stopInput();
          }
          await sleep(200);
          continue;
        }
        const viewedGeneration = observeFrameDisplay(scope, frame);
        if (viewedGeneration === null) { await sleep(125); continue; }
        const attempt = scope.media.attempt;
        if (attempt && (frame.width !== attempt.sourceWidth || frame.height !== attempt.sourceHeight)) {
          returnToPng(scope, '桌面尺寸已变化。');
          continue;
        }
        const drawMs = await applyFrame(frame, auth, () => liveFrame() && !pendingFault);
        if (!current(auth)) return;
        if (pendingFault) throw pendingFault;
        if (!liveFrame()) continue;
        if (drawMs !== null) {
          sample.drawAt = performance.now();
          sample.drawMs = drawMs;
        }
        scope.resync = false;
        scope.display.resync = false;
        scope.display.viewedGeneration = viewedGeneration;
        healthy = true;
        failures = 0;
        resumeDesktopVideoAfterPng(scope, frame);
        ui.overlay.hidden = true;
        state(demo ? '已连接 · 演示' : '已连接', 'ok');
        const size = `${ui.canvas.width} × ${ui.canvas.height}`;
        if (ui.info.textContent !== size) ui.info.textContent = size;
        updateUi();
        // One loop owns /frame. No interval and no concurrent frame fetches.
        await sleep(Math.max(0, 125 - (performance.now() - started)));
      } catch (caught) {
        if (!running || generation !== id) return;
        if (liveFrame && !liveFrame() && !pendingFault) continue; // An intentional privacy/visibility fence.
        let error = pendingFault || caught;
        pendingFault = null;
        healthy = false;
        detachDesktopVideo(viewerSession, '连接或取帧异常，正在切回 PNG。')?.();
        applying = false;
        version = -1;
        failures++;
        state('连接异常', 'error');
        const description = errorDescription(error);
        overlay(description[0], description[1], true);
        await stopInput();
        if (!running || generation !== id) return;
        if (pendingFault && [401, 403, 409, 410].includes(pendingFault.status)) error = pendingFault;
        pendingFault = null;
        if ([401, 403].includes(error.status) || (error.status === 429 && !session && (secret || enteredAccount))) {
          const retryLogin = !secret && !enteredAccount;
          const invalidPairing = retryLogin && remembered;
          running = false;
          session = '';
          dropViewerSession();
          secret = '';
          enteredAccount = null;
          rememberRequested = false;
          if (retryLogin) remembered = false;
          clearFrame();
          state('未连接', 'error');
          overlay(invalidPairing ? '浏览器配对已失效' : '无法连接',
            retryLogin ? loginPrompt : error.status === 429 ? '尝试次数过多，请稍后再试。'
              : accountMode ? '手机号或密码不正确，请检查后再试。' : '口令无效或无权限，请检查后再试。', true);
          updateUi();
          return;
        }
        if ([409, 410].includes(error.status)) {
          session = '';
          dropViewerSession();
          hasFrame = false;
        }
        if (error.status === 503 && viewerSession && performance.now() - viewerSession.lastStatusAt > STATS_WINDOW) await checkStatus();
        updateUi();
        await sleep(Math.min(3000, 300 * (2 ** Math.min(failures - 1, 4))));
      } finally { if (generation === id) pollAbort = null; }
    }
  }

  function clearFrame() {
    hasFrame = false;
    version = -1;
    ui.canvas.width = 1;
    ui.canvas.height = 1;
    ui.info.textContent = '';
    applyZoom();
  }
  function beginConnection(code = '', remember = false, account = null) {
    if (running || disconnecting || pairingBusy) return;
    if (!ctx || typeof fetch !== 'function' || typeof AbortController !== 'function') {
      ui.feedback.textContent = '浏览器不支持远控所需功能，请更新浏览器。';
      return;
    }
    secret = code;
    enteredAccount = account;
    rememberRequested = remember;
    ui.token.value = '';
    ui.phone.value = '';
    session = '';
    running = true;
    healthy = false;
    applying = false;
    hasFrame = false;
    demo = false;
    dxgi = false;
    failures = 0;
    version = -1;
    pendingFault = null;
    generation++;
    ui.control.checked = false;
    ui.diagnostic.textContent = '';
    ui.feedback.textContent = '';
    overlay('正在连接', '连接后默认只查看画面，不会抢占其他控制者。');
    updateUi();
    void runLoop(generation);
  }
  async function confirmPairing(id) {
    const auth = snapshot();
    if (remembered) {
      try {
        const { saved } = await pairingState();
        if (!current(auth)) return;
        remembered = saved;
      } catch (_) { return; } // A transient network error cannot decide whether the cookie was saved.
    }
    if (!remembered && generation === id) {
      ui.diagnostic.textContent = '未能记住此浏览器。本次仍可用口令连接，下次需要重新输入。';
      updateUi();
    }
  }
  async function restorePairing() {
    const id = generation;
    try {
      const { supported, saved } = await pairingState();
      if (generation !== id || running || disconnecting || pairingBusy) return;
      pairingSupported = supported;
      remembered = supported && saved;
      updateUi();
      if (remembered) beginConnection();
    } catch (_) { /* Old builds, public entry or offline: leave manual pairing available. */ }
  }
  ui.form.addEventListener('submit', (event) => {
    event.preventDefault();
    const code = ui.token.value;
    const remember = pairingSupported && ui.remember.checked;
    if (accountMode) {
      const phone = ui.phone.value.trim();
      if (!/^\+?[0-9]{8,15}$/.test(phone) || code.length < 8 || code.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(code)) {
        ui.feedback.textContent = '请输入完整手机号和 8–128 位密码。';
        return;
      }
      beginConnection('', remember, { phone, password: code });
      return;
    }
    if (!/^[A-Za-z0-9._~-]{8,128}$/.test(code)) {
      ui.feedback.textContent = '请输入终端显示的 8–128 位口令。';
      return;
    }
    beginConnection(code, remember);
  });
  ui.reconnect.addEventListener('click', () => { if (remembered) beginConnection(); });
  async function endConnection() {
    if (!running || disconnecting) return;
    const auth = snapshot();
    disconnecting = true;
    running = false;
    generation++;
    if (pollAbort) pollAbort.abort();
    healthy = false;
    session = '';
    dropViewerSession();
    secret = '';
    enteredAccount = null;
    rememberRequested = false;
    state('正在断开');
    overlay('正在断开', '正在释放远端按键并结束会话。');
    updateUi();
    await stopInput({ auth });
    let acknowledged = true;
    if (auth.session) {
      try { await api('/api/disconnect', { method: 'POST', auth }); }
      catch (_) { acknowledged = false; }
    }
    clearFrame();
    state('未连接');
    overlay('已断开', acknowledged ? (remembered ? '此浏览器已配对，可直接重新连接。' : loginPrompt)
      : '断开请求未确认，服务端会在会话超时后释放按键。', !acknowledged);
    disconnecting = false;
    updateUi();
  }
  async function forgetBrowser() {
    if (!remembered || pairingBusy || disconnecting) return;
    pairingBusy = true;
    ui.menu.open = false;
    ui.feedback.textContent = '';
    updateUi();
    await endConnection();
    try {
      await api('/api/pairing', { method: 'DELETE', auth: anonymous });
      remembered = false;
      state('未连接');
      overlay('连接到 Windows', `已忘记此浏览器。${loginPrompt}`);
    } catch (_) {
      ui.feedback.textContent = '未能撤销配对，请检查连接后再试。';
    } finally {
      pairingBusy = false;
      updateUi();
    }
  }
  ui.disconnect.addEventListener('click', () => { void endConnection(); });
  ui.forget.addEventListener('click', () => { void forgetBrowser(); });
  ui.forgetOffline.addEventListener('click', () => { void forgetBrowser(); });
  ui.control.addEventListener('change', () => {
    if (!ui.control.checked) void stopInput();
    else if (!canControl()) ui.control.checked = false;
    updateUi();
  });
  ui.release.addEventListener('click', () => { void stopInput(); });
  ui.status.addEventListener('click', () => { void checkStatus(); });
  ui.menu.addEventListener('toggle', () => syncStatusPolling());
  ui.displaySelect.addEventListener('change', () => { void switchDisplay(ui.displaySelect.value); });
  ui.displayAction.addEventListener('click', () => {
    const scope = viewerSession;
    if (!maySelectDisplay(scope) || !scope.display.status.overview) return;
    if (scope.display.status.id !== combinedDesktop) {
      void switchDisplay(combinedDesktop);
    } else if (scope.display.choices) {
      scope.display.choices = null;
      updateUi();
    } else {
      const overview = currentOverview(scope);
      if (overview) showDisplayChoices(scope, overview);
    }
  });
  ui.videoToggle?.addEventListener('change', () => {
    const scope = viewerSession;
    if (ui.videoToggle.checked) void startDesktopVideo(scope);
    else returnToPng(scope, '高清预览已关闭。');
    updateDesktopVideoUi(scope);
  });
  ui.videoPlay?.addEventListener('click', () => { if (!document.hidden) viewerSession?.media.attempt?.play(); });
  ui.videoApply?.addEventListener('click', applyDesktopVideoSettings);
  const videoDraftChanged = () => {
    const media = viewerSession?.media;
    if (media?.restart) {
      media.restart = null;
      media.intent = null;
      media.notice = '设置已再次编辑，待应用的重启已取消；请在完整 PNG 后手动开启。';
    }
    updateDesktopVideoUi(viewerSession);
  };
  ui.videoQuality?.addEventListener('change', videoDraftChanged);
  ui.videoFps?.addEventListener('change', videoDraftChanged);
  ui.videoCustom?.addEventListener('input', videoDraftChanged);
  ui.videoSlider?.addEventListener('input', () => { ui.videoCustom.value = ui.videoSlider.value; videoDraftChanged(); });
  ui.statsToggle.addEventListener('change', () => {
    const scope = viewerSession;
    if (!scope) ui.statsToggle.checked = false;
    updateUi();
    if (scope) renderStats(scope);
    syncStatusPolling(scope);
  });
  ui.privacy.addEventListener('change', () => {
    const scope = viewerSession;
    const enabled = ui.privacy.checked;
    if (scope?.privacy.allowed && !document.hidden && !privacyStopping(scope) && !displayWaiting(scope) &&
      !scope.display.resync && enabled !== privacyChecked(scope) && (!scope.privacy.livePermission || scope.privacy.revision !== null)) {
      // Keep the server's last delivered HD view valid long enough for the
      // privacy POST to authorize the change. It stops native media atomically.
      const close = detachDesktopVideo(scope, '切换隐私屏，已切回 PNG。');
      scope.intent = { enabled, revision: scope.privacy.livePermission ? scope.privacy.revision : null, close };
      scope.notice = '';
      fenceStatus(scope);
      pauseForPrivacy(scope, Boolean(close));
      updateUi();
      void sendPrivacy(scope);
      syncStatusPolling(scope);
    } else updateUi();
  });
  ui.view.addEventListener('change', () => { zoom = 0; applyZoom(); });
  ui.zoomIn.addEventListener('click', () => stepZoom(1));
  ui.zoomOut.addEventListener('click', () => stepZoom(-1));
  const nativeFullscreen = () => (document.fullscreenElement || document.webkitFullscreenElement ||
    document.webkitCurrentFullScreenElement) === ui.viewer;
  function isExpanded() { return expanded || nativeFullscreen(); }
  function syncFullscreen() {
    const native = nativeFullscreen();
    if (native) expanded = false;
    const active = native || expanded;
    ui.viewer.classList.toggle('expanded', expanded);
    ui.viewer.classList.toggle('immersive', active);
    ui.fullscreenLabel.textContent = native ? '退出全屏' : expanded ? '退出铺满' : '全屏';
    ui.fullscreen.title = expanded ? '当前只铺满网页，浏览器地址栏可能仍在' : '';
    ui.fullscreen.setAttribute('aria-pressed', String(active));
    applyZoom();
    updateUi();
  }
  ui.fullscreen.addEventListener('click', async () => {
    if (changingFullscreen) return;
    changingFullscreen = true;
    ui.menu.open = false;
    try {
      if (nativeFullscreen()) {
        const exit = document.exitFullscreen || document.webkitExitFullscreen;
        if (exit) await exit.call(document);
      } else if (expanded) {
        expanded = false;
      } else {
        // Apply the page-level fallback immediately. An older WebKit request can
        // return void without entering fullscreen or rejecting a promise.
        expanded = true;
        syncFullscreen();
        const enter = (document.fullscreenEnabled !== false && ui.viewer.requestFullscreen) ||
          (document.webkitFullscreenEnabled !== false && ui.viewer.webkitRequestFullscreen);
        if (enter) {
          try { await enter.call(ui.viewer); } catch (_) { /* Keep the working fallback. */ }
        }
      }
    } catch (_) { ui.diagnostic.textContent = '退出系统全屏失败，可用浏览器的退出全屏操作。'; }
    finally { changingFullscreen = false; syncFullscreen(); }
  });
  document.addEventListener('fullscreenchange', syncFullscreen);
  document.addEventListener('webkitfullscreenchange', syncFullscreen);
  document.addEventListener('pointerdown', (event) => {
    if (ui.menu.open && !ui.menu.contains(event.target)) ui.menu.open = false;
  });
  document.addEventListener('keydown', (event) => {
    if (event.key !== 'Escape' || event.defaultPrevented) return;
    if (viewerSession?.display.choices) {
      viewerSession.display.choices = null;
      updateUi();
      ui.displayAction.focus({ preventScroll: true });
      event.preventDefault();
    } else if (ui.menu.open) { ui.menu.open = false; ui.menu.querySelector('summary').focus(); }
    else if (expanded) { expanded = false; syncFullscreen(); }
  });
  if (typeof ResizeObserver === 'function') new ResizeObserver(applyZoom).observe(ui.viewport);
  else window.addEventListener('resize', applyZoom);
  function point(event) {
    const rect = ui.canvas.getBoundingClientRect();
    if (!rect.width || !rect.height) return null;
    return {
      x: Math.max(0, Math.min(ui.canvas.width - 1, Math.floor((event.clientX - rect.left) * ui.canvas.width / rect.width))),
      y: Math.max(0, Math.min(ui.canvas.height - 1, Math.floor((event.clientY - rect.top) * ui.canvas.height / rect.height)))
    };
  }
  function move(event) {
    const p = point(event);
    return p ? enqueue({ type: 'move', ...p }) : false;
  }
  const buttonMap = { 0: 1, 1: 2, 2: 3 }; // AWT BUTTON1/2/3 = left/middle/right.
  ui.canvas.addEventListener('pointerdown', (event) => {
    if (!canControl() || !event.isPrimary || pointer) return;
    const button = event.pointerType === 'touch' ? 1 : buttonMap[event.button];
    if (!button) return;
    event.preventDefault();
    ui.canvas.focus({ preventScroll: true });
    if (!move(event) || !enqueue({ type: 'button', button, down: true })) return;
    pointer = { id: event.pointerId, button };
    ui.canvas.setPointerCapture(event.pointerId);
  });
  ui.canvas.addEventListener('pointermove', (event) => {
    if (!canControl() || !event.isPrimary || (pointer && event.pointerId !== pointer.id)) return;
    if (event.pointerType === 'touch' && !pointer) return;
    event.preventDefault();
    move(event);
  });
  ui.canvas.addEventListener('pointerup', (event) => {
    if (!pointer || event.pointerId !== pointer.id) return;
    event.preventDefault();
    const old = pointer;
    pointer = null;
    if (canControl()) { move(event); enqueue({ type: 'button', button: old.button, down: false }); }
    else void stopInput();
    if (ui.canvas.hasPointerCapture(event.pointerId)) ui.canvas.releasePointerCapture(event.pointerId);
  });
  const cancelPointer = (event) => {
    if (pointer && event.pointerId === pointer.id) void stopInput();
  };
  ui.canvas.addEventListener('pointercancel', cancelPointer);
  ui.canvas.addEventListener('lostpointercapture', cancelPointer);
  ui.canvas.addEventListener('contextmenu', (event) => { if (ui.control.checked) event.preventDefault(); });
  ui.canvas.addEventListener('wheel', (event) => {
    if (!canControl() || document.activeElement !== ui.canvas) return;
    // Leave browser pinch-zoom intact.
    if (event.ctrlKey) return;
    event.preventDefault();
    wheelRemainder += event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? 400 : 1);
    const amount = Math.max(-12, Math.min(12, Math.trunc(wheelRemainder / 80)));
    if (amount) {
      wheelRemainder -= amount * 80;
      if (viewerSession.display.status?.id !== combinedDesktop || move(event)) enqueue({ type: 'wheel', amount });
    }
    wheelRemainder = Math.max(-1600, Math.min(1600, wheelRemainder));
  }, { passive: false });
  ui.canvas.addEventListener('compositionstart', () => { composing = true; void stopInput({ disable: false }); composing = true; });
  ui.canvas.addEventListener('compositionend', () => { composing = false; });
  ui.canvas.addEventListener('keydown', (event) => {
    if (!canControl() || event.isComposing || composing || event.keyCode === 229 || !event.code || event.code === 'Unidentified') return;
    event.preventDefault();
    if (event.repeat || heldKeys.has(event.code)) return;
    if (enqueue({ type: 'key', code: event.code, down: true })) heldKeys.add(event.code);
  });
  ui.canvas.addEventListener('keyup', (event) => {
    if (!heldKeys.has(event.code)) return;
    event.preventDefault();
    heldKeys.delete(event.code);
    if (canControl()) enqueue({ type: 'key', code: event.code, down: false });
    else void stopInput();
  });
  ui.canvas.addEventListener('blur', () => { void stopInput({ disable: false }); });
  window.addEventListener('blur', () => { void stopInput(); });
  document.addEventListener('visibilitychange', () => {
    const scope = viewerSession;
    if (document.hidden) {
      if (scope) {
        detachDesktopVideo(scope, '页面已暂停，高清预览已关闭。')?.();
        if (scope.display.tagged) requireFullFrame(scope);
        else {
          scope.frameEpoch++;
          pollAbort?.abort();
        }
        stopStatusPolling(scope);
        scope.rtt = null;
        scope.samples.length = 0;
      }
      void stopInput();
    } else if (scope) {
      scope.measuredSince = performance.now();
      if (!scope.statusSeen) void checkStatus(scope);
      renderStats(scope);
      syncStatusPolling(scope);
    }
    updateUi();
  });
  ui.text.addEventListener('input', () => {
    ui.count.textContent = `${ui.text.value.length} / ${LIMIT.text}`;
    updateUi();
  });
  ui.send.addEventListener('click', () => {
    const text = ui.text.value;
    if (!text || text.length > LIMIT.text || !canControl()) return;
    if (enqueue({ type: 'text', text })) ui.diagnostic.textContent = '文本已排队：将替换远端剪贴板后粘贴。网络确认不代表目标应用一定已接收。';
  });
  window.addEventListener('pagehide', () => {
    if (!session) return;
    const scope = viewerSession;
    if (scope) {
      const close = detachDesktopVideo(scope);
      if (close) {
        requireFullFrame(scope);
        inputEpoch++;
        resetLocalInput();
        ui.control.checked = false;
        close();
        updateUi();
      }
      scope.post?.close?.();
      scope.display.job?.close?.();
      stopStatusPolling(scope);
    }
    inputQueue.length = 0;
    // Best effort only; a lost request still expires server-side.
    void api('/api/disconnect', { method: 'POST', auth: snapshot(), keepalive: true }).catch(() => {});
  });
  ui.webrtcCheck.hidden = !accountMode || document.documentElement?.dataset?.nativeProbe === 'on';
  const nativeVideoLink = $('nativeVideoCheck');
  if (nativeVideoLink) nativeVideoLink.hidden = !(accountMode && document.documentElement?.dataset?.nativeProbe === 'on');
  if (accountMode) {
    ui.remember.checked = true;
    ui.phoneField.hidden = false;
    ui.phone.required = true;
    ui.accessLabel.textContent = '密码';
    ui.token.placeholder = '输入密码';
    ui.detail.textContent = `${loginPrompt}连接后默认只查看画面。`;
  }
  if (ui.videoQuality && !ui.videoQuality.value) ui.videoQuality.value = 'hd';
  if (ui.videoFps && !ui.videoFps.value) ui.videoFps.value = '30';
  if (ui.videoCustom && !ui.videoCustom.value) ui.videoCustom.value = '8';
  updateUi();
  // Public Funnel serves HTTPS and deliberately exposes no pairing endpoint.
  if (location.protocol === 'http:' && typeof fetch === 'function' && typeof AbortController === 'function') void restorePairing();
})();
