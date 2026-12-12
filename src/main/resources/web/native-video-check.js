(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const ui = Object.fromEntries(['receive', 'code', 'start', 'stop', 'play', 'result', 'preview', 'details', 'diagnostic'].map(id => [id, $(id)]));
  const video = ui.preview;
  const ENDPOINT = '/api/native-video-check';
  const REQUEST = {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Remote-Browser': '1' },
    mode: 'same-origin', credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'same-origin'
  };
  const GATHER_MS = 1200, POLL_MS = 900, SAMPLE_MS = 750, FIRST_FRAME_MS = 30000, SESSION_MS = 95000;
  const nativeStates = new Set(['starting', 'connecting', 'connected', 'disconnected', 'finished', 'failed']);
  const notes = new Map([
    ['ice_timeout', 'Windows 原生发送器等待媒体连接超时。'],
    ['encode_failed', 'Windows 原生发送器未能编码合成画面。'],
    ['invalid_offer', 'Windows 原生发送器不接受本次 H.264 视频协商。'],
    ['internal_error', 'Windows 原生发送器遇到内部错误。'],
    ['stopped', 'Windows 已停止原生发送。'],
    ['expired', '本轮原生视频自检已过期。'],
    ['child_start_failed', 'Windows 未能启动原生发送器。'],
    ['protocol_error', 'Windows 原生发送器未返回有效的协商信息。']
  ]);
  let active = null;
  const live = (t) => active === t;
  const validKey = (key) => typeof key === 'string' && /^[A-Za-z0-9_-]{32}$/.test(key);
  const count = (n) => Number.isSafeInteger(n) && n >= 0 ? n : null;
  const fmt = (n) => n ?? '—';
  const show = (el, text) => { if (el.textContent !== text) el.textContent = text; };

  function post(payload, options) {
    return fetch(ENDPOINT, { ...REQUEST, ...options, body: JSON.stringify(payload) });
  }

  function closeKey(key) {
    if (validKey(key)) void post({ op: 'close', key }, { keepalive: true }).catch(() => {});
  }

  function httpMessage(status) {
    switch (status) {
      case 400: return 'Windows 未接受本次视频协商，可能不兼容所需的 H.264 格式。';
      case 404: return '测试码无效、已使用，或 Windows 不支持此自检。请从启动器重新生成测试码。';
      case 410: return '测试码或本轮自检已过期。请从 Windows 启动器重新生成。';
      case 429: return '尝试过于频繁，请稍等再试。';
      default: return '未收到有效的自检响应。请确认 Windows 新版 giantsRemote 服务正在运行。';
    }
  }

  function tailnetV4(address) {
    if (!/^(?:0|[1-9][0-9]{0,2})(?:\.(?:0|[1-9][0-9]{0,2})){3}$/.test(address)) return false;
    const bytes = address.split('.').map(Number);
    return bytes.every(n => n <= 255) && bytes[0] === 100 && bytes[1] >= 64 && bytes[1] <= 127;
  }

  // Strip extensions (such as raddr) as well as any non-UDP, non-host, or non-RTP candidates.
  function hostCandidate(line) {
    if (!/^a=candidate:/i.test(line)) return null;
    const [id, component, protocol, priority, address, port, attr, kind] = line.slice(2).split(/ +/);
    if (!/^candidate:[A-Za-z0-9+/_-]{1,32}$/i.test(id) || component !== '1' || protocol?.toLowerCase() !== 'udp' ||
        !/^[0-9]{1,10}$/.test(priority) || Number(priority) > 0xffffffff || !/^[0-9]{1,5}$/.test(port) ||
        Number(port) < 1 || Number(port) > 65535 || attr?.toLowerCase() !== 'typ' || kind?.toLowerCase() !== 'host') return null;
    return { address, candidate: `candidate:${id.slice(10)} 1 udp ${priority} ${address} ${port} typ host` };
  }

  function baseLine(line) {
    // No default network destinations from SDP; all remote ICE candidates are added explicitly.
    if (/^a=(?:candidate:|end-of-candidates(?:$|:)|remote-candidates:|rtcp:)/i.test(line)) return [];
    return [line.startsWith('c=') ? 'c=IN IP4 0.0.0.0' : line];
  }
  const serialize = (lines) => lines.join('\r\n') + '\r\n';

  function videoFormat(sdp, direction) {
    if (typeof sdp !== 'string' || sdp.length > 16384 || /[^\x20-\x7e\r\n]/.test(sdp)) return null;
    const lines = sdp.trim().split(/\r?\n/);
    const media = lines.filter(line => line.startsWith('m='));
    if (lines[0] !== 'v=0' || !lines.every(line => /^[a-z]=[ -~]*$/.test(line)) || media.length !== 1) return null;
    const format = /^m=video +([1-9][0-9]{0,4}) +UDP\/TLS\/RTP\/SAVPF +([0-9]{1,3}(?: +[0-9]{1,3})*)$/.exec(media[0]);
    if (!format || Number(format[1]) > 65535) return null;
    const payloads = format[2].split(/ +/);
    if (payloads.some(pt => Number(pt) > 127) || new Set(payloads).size !== payloads.length) return null;
    const mediaLines = lines.slice(lines.indexOf(media[0]) + 1);
    const directions = lines.filter(line => /^a=(?:sendrecv|recvonly|sendonly|inactive)$/.test(line));
    if (directions.length !== 1 || !mediaLines.includes(`a=${direction}`)) return null;
    const h264 = new Set(mediaLines.map(line => /^a=rtpmap:([0-9]{1,3}) +H264\/90000$/i.exec(line)?.[1]).filter(Boolean));
    return { lines, mediaLines, payloads, h264 };
  }

  function compatibleH264(fmtp) {
    const params = new Map((fmtp ?? '').toLowerCase().split(';').map(part => part.trim().split(/\s*=\s*/, 2)));
    const profile = params.get('profile-level-id') ?? '42e01f';
    if (params.get('packetization-mode') !== '1' || !/^[a-f0-9]{6}$/.test(profile)) return false;
    const id = parseInt(profile.slice(0, 2), 16), flags = parseInt(profile.slice(2, 4), 16);
    return parseInt(profile.slice(4), 16) >= 0x16 && ((id === 0x42 && (flags & 0x4f) === 0x40) ||
      (id === 0x4d && (flags & 0x8f) === 0x80) || (id === 0x58 && (flags & 0xcf) === 0xc0));
  }

  function preferNativeH264(transceiver) {
    if (typeof transceiver.setCodecPreferences !== 'function') return;
    try {
      const h264 = globalThis.RTCRtpReceiver?.getCapabilities?.('video')?.codecs?.filter(codec => codec.mimeType.toLowerCase() === 'video/h264');
      if (!h264?.length) return;
      const preferred = h264.filter(codec => compatibleH264(codec.sdpFmtpLine));
      transceiver.setCodecPreferences(preferred.length ? preferred : h264);
    } catch (_) { /* Some Safari versions expose the API but reject receiver capability preferences. */ }
  }

  function localOffer(sdp, t) {
    const format = videoFormat(sdp, 'recvonly');
    if (!format) return null;
    const fmtp = new Map(format.mediaLines.map(line => /^a=fmtp:([0-9]{1,3}) +(.+)$/i.exec(line))
      .filter(Boolean).map(([, pt, parameters]) => [pt, parameters]));
    t.offered = new Set(format.payloads.filter(pt => Number(pt) >= 96 && format.h264.has(pt) && compatibleH264(fmtp.get(pt))));
    // Safari may expose no literal candidate on iPad. The native side can learn a
    // peer-reflexive candidate from iPad's incoming ICE checks, so an empty list is OK.
    return serialize(format.lines.flatMap(line => {
      if (!/^a=candidate:/i.test(line)) return baseLine(line);
      const host = hostCandidate(line);
      return host && (tailnetV4(host.address) || t.host === '127.0.0.1' && host.address === t.host) ? [`a=${host.candidate}`] : [];
    }));
  }

  function waitForGather(t) {
    const pc = t.pc, signal = t.pollAbort.signal;
    if (pc.iceGatheringState === 'complete') return Promise.resolve();
    return new Promise(resolve => {
      const timer = setTimeout(done, GATHER_MS);
      function done() {
        clearTimeout(timer);
        signal.removeEventListener('abort', done);
        pc.removeEventListener('icegatheringstatechange', check);
        resolve();
      }
      function check() { if (!live(t) || pc.iceGatheringState === 'complete') done(); }
      signal.addEventListener('abort', done, { once: true });
      pc.addEventListener('icegatheringstatechange', check);
      check();
    });
  }

  async function attachAnswer(t, sdp) {
    const format = videoFormat(sdp, 'sendonly');
    if (!format || format.payloads.length !== 1 || !format.h264.has(format.payloads[0]) || !t.offered.has(format.payloads[0])) {
      finish(t, 'Windows 返回的视频协商不符合单路 H.264 自检格式。');
      return;
    }
    const candidates = [...new Set(format.mediaLines.map(hostCandidate)
      .filter(host => host && host.address === t.host).map(host => host.candidate))];
    t.candidates = { accepted: 0, total: candidates.length };
    if (!candidates.length) {
      finish(t, 'Windows 未提供与本页地址一致的私网 UDP 候选。');
      return;
    }
    try {
      await t.pc.setRemoteDescription({ type: 'answer', sdp: serialize(format.lines.flatMap(baseLine)) });
    } catch (_) {
      if (live(t)) finish(t, 'iPad 未能应用 Windows 的 H.264 视频协商。');
      return;
    }
    if (!live(t)) return;
    for (const candidate of candidates) {
      try { await t.pc.addIceCandidate({ candidate, sdpMLineIndex: 0 }); }
      catch (_) { if (!live(t)) return; continue; }
      if (!live(t)) return;
      t.candidates.accepted++;
    }
    // Native only publishes its answer after gathering completes. Do not end an
    // empty checklist, and do not confuse a successful add with a selected pair.
    if (t.candidates.accepted > 0) {
      try { await t.pc.addIceCandidate(null); }
      catch (_) { /* Older Safari may not implement the global end marker. */ }
    }
    if (live(t)) t.answer = sdp;
  }

  const known = (value, states) => states.includes(value) ? value : '—';
  function connection(t) {
    return {
      ice: known(t.pc?.iceConnectionState, ['new', 'checking', 'connected', 'completed', 'disconnected', 'failed', 'closed']),
      peer: known(t.pc?.connectionState, ['new', 'connecting', 'connected', 'disconnected', 'failed', 'closed']),
      dtls: known(t.transceiver?.receiver?.transport?.state ?? t.dtls, ['new', 'connecting', 'connected', 'failed', 'closed'])
    };
  }
  const codecs = new Map([['video/h264', 'H.264'], ['video/h265', 'H.265'], ['video/vp8', 'VP8'], ['video/vp9', 'VP9'], ['video/av1', 'AV1']]);

  async function sample(t) {
    if (!live(t)) return;
    try {
      const stats = await t.pc.getStats();
      if (!live(t)) return;
      let inbound, transport;
      stats.forEach(report => {
        if (report.type === 'transport' && (!transport || report.dtlsState === 'connected')) transport = report;
        if (report.type === 'inbound-rtp' && (report.kind ?? report.mediaType) === 'video' &&
            (!inbound || (count(report.packetsReceived) ?? -1) > (count(inbound.packetsReceived) ?? -1))) inbound = report;
      });
      const receiverTransport = inbound?.transportId && stats.get?.(inbound.transportId);
      const mime = inbound?.codecId && stats.get?.(inbound.codecId)?.mimeType;
      t.dtls = (receiverTransport || transport)?.dtlsState ?? t.dtls;
      t.codec = (typeof mime === 'string' && codecs.get(mime.toLowerCase())) || t.codec;
      t.packets = count(inbound?.packetsReceived) ?? t.packets;
      t.frames = count(inbound?.framesDecoded) ?? t.frames;
    } catch (_) { /* Missing Safari stats are shown as unavailable, not as zero. */ }
    if (!live(t)) return;
    publish(t);
    t.sampleTimer = setTimeout(() => void sample(t), SAMPLE_MS);
  }

  function readPlayer(t) {
    if (!t.stream || video.srcObject !== t.stream) return;
    const ready = video.readyState >= 2 && video.videoWidth > 0;
    const time = Number.isFinite(video.currentTime) && video.currentTime >= 0 ? video.currentTime : null;
    const fallback = ready ? count(video.webkitDecodedFrameCount) : null;
    t.mediaDecoded = fallback ?? t.mediaDecoded;
    if (ready || t.frames > 0 || t.mediaDecoded > 0) t.decoded = true;
    if (!t.frameCallbacks && ready && !video.paused && time !== null && time > (t.playTime ?? 0)) {
      t.lastPresented = performance.now();
    }
    t.playTime = time;
  }

  function watchFrames(t) {
    if (typeof video.requestVideoFrameCallback !== 'function') return;
    try {
      t.frameCallback = video.requestVideoFrameCallback((_now, metadata) => {
        if (!live(t)) return;
        t.presented = count(metadata?.presentedFrames) ?? (t.presented ?? 0) + 1;
        t.decoded = true;
        t.lastPresented = performance.now();
        watchFrames(t);
      });
      t.frameCallbacks = true;
    } catch (_) { t.frameCallbacks = false; }
  }

  function play(t) {
    const attempt = ++t.playAttempt;
    t.autoplayBlocked = false;
    const rejected = (error) => {
      if (!live(t) || t.playAttempt !== attempt) return;
      if (error?.name === 'NotSupportedError') {
        finish(t, 'iPad 播放器不支持本次视频流。');
        return;
      }
      t.autoplayBlocked = error?.name === 'NotAllowedError';
      publish(t);
    };
    try {
      Promise.resolve(video.play()).then(() => {
        if (live(t) && t.playAttempt === attempt) publish(t);
      }, rejected);
    } catch (error) { rejected(error); }
  }

  function noPicture(t, c) {
    if (t.lastPresented !== undefined) return 'iPad 曾显示测试画面。';
    if (t.decoded) return 'iPad 已解码视频帧，但未看到播放进展。';
    if (t.packets > 0) return 'iPad 已收到视频包，但还没有解码出画面。';
    if (!t.answer && !t.candidates) return 'iPad 尚未收到 Windows 的视频协商。';
    if (!['connected', 'completed'].includes(c.ice) && c.peer !== 'connected') return 'iPad 尚未建立 ICE 媒体连接。';
    if (c.peer !== 'connected' && c.dtls !== 'connected') return 'ICE 已连通，但 DTLS 未确认连接。';
    if (t.submitted > 0) return 'Windows 已提交视频帧，但 iPad 尚未确认收到视频包。';
    return '媒体已连接，但 iPad 尚未确认收到视频包。';
  }

  function showDiagnostics(t, c) {
    const candidateText = t.candidates ? `远端合规候选：浏览器接纳 ${t.candidates.accepted} / ${t.candidates.total} 个（不代表 ICE 已选中路径）。` : '';
    show(ui.diagnostic, [
      `Windows 原生：${fmt(t.nativeState)} · 编码 ${fmt(t.encoded)} 帧 / 提交 ${fmt(t.submitted)} 帧`,
      `iPad：ICE ${c.ice} / DTLS ${c.dtls} / 媒体 ${c.peer} · 实际编码 ${fmt(t.codec)}`,
      `接收 ${fmt(t.packets)} 包 / 解码 ${fmt(t.frames ?? t.mediaDecoded)} 帧 / 呈现 ${fmt(t.presented)} 帧`,
      `播放 ${t.playTime == null ? '—' : t.playTime.toFixed(1)} 秒 · 已用时 ${((performance.now() - t.started) / 1000).toFixed(1)} 秒`,
      candidateText
    ].filter(Boolean).join('\n'));
  }

  function publish(t) {
    if (!live(t)) return;
    readPlayer(t);
    const c = connection(t);
    showDiagnostics(t, c);
    ui.play.hidden = !t.stream || !video.paused && !t.autoplayBlocked;
    let message;
    if (!t.key) message = '正在准备 iPad 的只收视频连接…';
    else if (t.lastPresented !== undefined && !video.paused && performance.now() - t.lastPresented < 2500) {
      message = '正在播放原生测试画面。请确认图案持续移动。';
    } else if (t.autoplayBlocked || t.decoded && video.paused) {
      message = t.decoded ? 'iPad 已解码，但尚未播放。请点「点按播放」。' : 'Safari 未自动播放。可点「点按播放」。';
    } else if (t.lastPresented !== undefined) message = '曾显示原生测试画面，当前没有看到画面继续更新。';
    else if (t.nativeState === 'disconnected') message = 'Windows 原生发送端连接中断，正在等候恢复。';
    else if (!t.answer) message = t.candidates ? '正在应用 Windows 原生发送器的连接信息…' : '测试码已接受，等待 Windows 原生发送器…';
    else message = noPicture(t, c);
    show(ui.result, message);
  }

  function controls() {
    ui.stop.disabled = !active;
    ui.start.disabled = ui.code.disabled = Boolean(active);
  }

  function finish(t, note) {
    if (!live(t)) return;
    readPlayer(t);
    showDiagnostics(t, connection(t));
    active = null;
    t.pollAbort?.abort();
    for (const timer of [t.pollTimer, t.sampleTimer, t.firstTimer, t.sessionTimer]) clearTimeout(timer);
    if (t.frameCallback != null) video.cancelVideoFrameCallback?.(t.frameCallback);
    if (t.pc) {
      t.pc.ontrack = t.pc.oniceconnectionstatechange = t.pc.onconnectionstatechange = null;
      t.pc.close();
    }
    closeKey(t.key);
    video.pause();
    video.srcObject = null;
    ui.play.hidden = true;
    ui.code.value = '';
    controls();
    show(ui.result, `${note} 诊断已保留。`);
  }

  async function poll(t) {
    if (!live(t)) return;
    try {
      const response = await post({ op: 'poll', key: t.key }, { signal: t.pollAbort.signal });
      if (!live(t)) return;
      if (response.status !== 200) return finish(t, httpMessage(response.status));
      const data = await response.json();
      if (!live(t)) return;
      if (!nativeStates.has(data?.state) || count(data.encoded) === null || count(data.submitted) === null) {
        return finish(t, 'Windows 返回的自检状态格式无效。');
      }
      t.nativeState = data.state;
      t.encoded = data.encoded;
      t.submitted = data.submitted;
      if (data.state === 'finished' || data.state === 'failed') {
        readPlayer(t);
        const note = notes.get(data.reason) ?? (data.state === 'finished' ? 'Windows 原生发送已结束。' : 'Windows 原生自检失败。');
        return finish(t, `${note} ${noPicture(t, connection(t))}`);
      }
      if (data.sdp !== undefined) {
        if (!t.answer) await attachAnswer(t, data.sdp);
        else if (t.answer !== data.sdp) return finish(t, 'Windows 返回的视频协商在自检中发生变化。');
      }
      if (!live(t)) return;
      publish(t);
      t.pollTimer = setTimeout(() => void poll(t), POLL_MS);
    } catch (_) {
      if (live(t)) finish(t, '读取 Windows 原生自检状态失败。请确认私网页面仍可访问。');
    }
  }

  async function begin(t, code) {
    let sdp;
    try {
      const pc = t.pc = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
      t.transceiver = pc.addTransceiver('video', { direction: 'recvonly' });
      preferNativeH264(t.transceiver);
      pc.oniceconnectionstatechange = pc.onconnectionstatechange = () => publish(t);
      pc.ontrack = ({ track }) => {
        if (!live(t) || track.kind !== 'video' || t.stream) return;
        try {
          t.stream = new MediaStream([track]);
          video.muted = true;
          video.srcObject = t.stream;
        } catch (_) {
          finish(t, 'iPad 无法将接收的视频轨交给播放器。');
          return;
        }
        watchFrames(t);
        play(t);
        publish(t);
      };
      const offer = await pc.createOffer();
      if (!live(t)) return;
      await pc.setLocalDescription(offer);
      if (!live(t)) return;
      await waitForGather(t);
      if (!live(t)) return;
      sdp = localOffer(pc.localDescription?.sdp, t);
    } catch (_) {
      if (live(t)) finish(t, 'iPad 无法建立只收视频的 WebRTC 协商。');
      return;
    }
    if (!sdp || !t.offered?.size) {
      finish(t, '此 iPad 未提供原生自检所需的 H.264 受限基线格式（分包模式 1）。');
      return;
    }
    try {
      // A stopped request still needs its late 202 key for cleanup. Do not abort
      // start after dispatch; only its still-live generation may claim the key.
      const response = await post({ op: 'start', code, sdp });
      if (response.status !== 202) {
        if (live(t)) finish(t, httpMessage(response.status));
        return;
      }
      if (live(t)) ui.code.value = '';
      const data = await response.json();
      if (!live(t)) { closeKey(data?.key); return; }
      if (!validKey(data?.key)) return finish(t, 'Windows 返回的自检会话格式无效。');
      t.key = data.key;
      if (data.state !== 'starting') return finish(t, 'Windows 返回的自检状态格式无效。');
      t.nativeState = data.state;
      publish(t);
      void poll(t);
    } catch (_) {
      if (live(t)) finish(t, '无法启动 Windows 原生自检。请确认同一私网地址上的服务正常。');
    }
  }

  ui.receive.addEventListener('submit', (event) => {
    event.preventDefault();
    if (active) return;
    const code = ui.code.value;
    if (!/^[0-9]{6}$/.test(code)) return show(ui.result, '请输入 Windows 启动器显示的 6 位数字。');
    const host = location.hostname;
    if (!tailnetV4(host) && host !== '127.0.0.1') return show(ui.result, '请用 Windows 的 Tailscale IPv4 地址重新打开本页。');
    if (typeof RTCPeerConnection !== 'function') return show(ui.result, '此 Safari 或当前私网页面无法使用 WebRTC。');
    const t = active = { host, started: performance.now(), pollAbort: new AbortController(), playAttempt: 0 };
    video.hidden = ui.details.hidden = false;
    controls();
    publish(t);
    t.sampleTimer = setTimeout(() => void sample(t), SAMPLE_MS);
    t.firstTimer = setTimeout(() => {
      if (!live(t)) return;
      readPlayer(t);
      if (!t.decoded && !(t.frames > 0)) finish(t, `等待首帧超时。${noPicture(t, connection(t))}`);
    }, FIRST_FRAME_MS);
    t.sessionTimer = setTimeout(() => { if (live(t)) finish(t, '本轮原生视频自检达到总时限。'); }, SESSION_MS);
    void begin(t, code);
  });
  ui.stop.addEventListener('click', () => { if (active) finish(active, '已停止原生视频自检。'); });
  ui.play.addEventListener('click', () => { if (active?.stream) play(active); });
  for (const event of ['playing', 'pause', 'loadeddata']) video.addEventListener(event, () => {
    if (active?.stream === video.srcObject && active?.stream) publish(active);
  });
  video.addEventListener('error', () => {
    const t = active;
    if (!t?.stream || t.stream !== video.srcObject) return;
    if (video.error?.code === 3) finish(t, 'iPad 播放器报告视频解码失败。');
    else if (video.error?.code === 4) finish(t, 'iPad 播放器不支持本次视频流。');
  });
  window.addEventListener('pagehide', () => {
    if (active) finish(active, '已离开页面，原生视频自检已停止。');
    ui.code.value = '';
  });
  controls();
})();
