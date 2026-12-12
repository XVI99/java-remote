(() => {
  'use strict';

  // Integrated desktop media is independent of the synthetic native-video check.
  const SDP_LIMIT = 16384;
  const POLL_MS = 750, POLL_LEASE_MS = 5000, POLL_RETRY_MS = [250, 500];
  const FIRST_VIEW_MS = 25000, PRESENT_STALE_MS = 1500, RECOVERY_MAX_MS = 8000, RATE_MS = 5000;
  const QUALITY = Object.freeze(['economy', 'clear', 'hd', 'original', 'auto', 'custom']);
  const LABELS = Object.freeze({ economy: '省流', clear: '清晰', hd: '高清', original: '原画', auto: '自动', custom: '自定义' });
  const FPS = Object.freeze([30, 60, 90, 144]);
  const BITRATES = Object.freeze({ economy: [1500000, 1000000, 750000], clear: [2000000], hd: [8000000],
    original: [30000000], auto: [4000000, 2000000, 1000000] });
  const targetFor = (settings) => settings.quality === 'custom' ? settings.bitrateMbps * 1000000 :
    BITRATES[settings.quality]?.[settings.tier ?? 0];
  // This is a request contract, not proof that an encoder/browser can sustain it.
  function limitsFor(value) {
    const validLadder = (items) => Array.isArray(items) && items.length > 0 && items.length <= 8 &&
      items.every((n, i) => Number.isSafeInteger(n) && n >= 250000 && n <= 30000000 && (!i || n < items[i - 1]));
    const validInitial = (n, items) => Number.isSafeInteger(n) && n >= 0 && n < items.length;
    const v2 = value?.protocolVersion === 2 && value.liveAdaptation === true &&
      validLadder(value.autoBitratesBps) && validLadder(value.economyBitratesBps) &&
      validInitial(value.autoInitialTier, value.autoBitratesBps) && validInitial(value.economyInitialTier, value.economyBitratesBps);
    const auto = v2 ? Object.freeze([...value.autoBitratesBps]) : BITRATES.auto;
    const economy = v2 ? Object.freeze([...value.economyBitratesBps]) : BITRATES.economy;
    return Object.freeze({ maxCustomMbps: value?.maxCustomMbps === undefined ? 30 :
      Number.isSafeInteger(value.maxCustomMbps) && value.maxCustomMbps > 0 ? Math.min(30, value.maxCustomMbps) : 0,
      productMaxCustomMbps: 500, liveAdaptation: v2, adaptiveAvailable: value?.protocolVersion === undefined || v2,
      physicalMaxFps: FPS.includes(value?.physicalMaxFps) ? value.physicalMaxFps : null,
      highFpsHardwareVerified: value?.highFpsHardwareVerified === true, auto, economy,
      autoInitialTier: v2 ? value.autoInitialTier : 0,
      economyInitialTier: v2 ? value.economyInitialTier : 0 });
  }
  function settingsFor(value, limits = limitsFor()) {
    if (!value || !QUALITY.includes(value.quality) || !FPS.includes(value.fps)) return null;
    const result = { quality: value.quality, fps: value.fps };
    if (value.quality === 'custom') {
      if (!Number.isSafeInteger(value.bitrateMbps) || value.bitrateMbps < 1 || value.bitrateMbps > limits.maxCustomMbps) return null;
      result.bitrateMbps = value.bitrateMbps;
    } else if (['auto', 'economy'].includes(value.quality)) {
      if (limits.adaptiveAvailable === false) return null;
      const tier = value.tier ?? limits[`${value.quality}InitialTier`];
      if (!Number.isSafeInteger(tier) || tier < 0 || tier >= limits[value.quality].length) return null;
      result.tier = tier;
    }
    return Object.freeze(result);
  }
  const states = ['starting', 'connecting', 'connected', 'disconnected', 'finished', 'failed'];
  const reasons = new Map([
    ['ice_timeout', '私网视频连接超时。'], ['encode_failed', 'Windows 未能编码桌面。'],
    ['capture_failed', 'Windows 未能采集桌面。'], ['invalid_offer', 'Windows 未接受 H.264 协商。'],
    ['child_start_failed', 'Windows 未能启动高清发送器。'], ['protocol_error', 'Windows 高清发送器响应无效。'],
    ['expired', '高清会话已过期。'], ['display_changed', '显示器已更新。'], ['privacy_changed', '隐私屏状态已更新。'],
    ['desktop_source_changed', '当前显示器画面已更新，请确认新画面后再开启高清。'],
    ['video_stalled', '高清画面停止更新。'], ['viewer_gone', '高清会话未收到浏览器的状态确认。'],
    ['privacy_requested', '隐私屏切换期间仅使用 PNG。'], ['preview_limit', '已到本轮高清预览时限。'],
    ['first_frame_timeout', '等待浏览器呈现并确认首帧超时。'], ['sender_stalled', 'Windows 发送器停止提交新视频帧。'],
    ['send_budget_exceeded', '当前画面超出该档发送预算，请提高码率或降低输出负载。'],
    ['configuration_timeout', 'Windows 未在时限内确认编码器配置；已停止视频，继续使用 PNG。'],
    ['control_failed', 'Windows 视频控制通道失败；已停止视频，继续使用 PNG。'],
    ['unsupported_preset', 'Windows 编码器或浏览器协商不支持这组画质和帧率；请选择其他档位或帧率后手动开启。']
  ]);
  const stalledBy = Object.freeze({ frames: '浏览器约 1.5 秒未呈现新帧', view: 'Windows 暂未确认画面呈现进度',
    poll: '视频状态请求短暂中断', input: 'Windows 未确认当前视频输入代次' });
  const count = (value) => Number.isSafeInteger(value) && value >= 0 ? value : null;
  const transientPoll = (error, status) => error?.status === 503 ||
    (error?.status === undefined && (status === undefined || status === 200) &&
      ['TypeError', 'NetworkError', 'AbortError', 'TimeoutError'].includes(error?.name));
  const validKey = (key) => typeof key === 'string' && /^[A-Za-z0-9_-]{32}$/.test(key);
  const known = (value, allowed) => allowed.includes(value) ? value : '—';
  const fmt = (value) => value ?? '—';
  const sourceChanged = (error) => error?.status === 412 ? reasons.get('desktop_source_changed') : null;
  const serialize = (lines) => lines.join('\r\n') + '\r\n';

  function privateHost(host) {
    if (typeof host !== 'string' || !/^100\.(?:0|[1-9][0-9]{0,2})(?:\.(?:0|[1-9][0-9]{0,2})){2}$/.test(host)) return false;
    const bytes = host.split('.').map(Number);
    return bytes[1] >= 64 && bytes[1] <= 127 && bytes.every(n => n <= 255);
  }

  // RFC 6184 constrained baseline, non-interleaved packetization. Compare
  // genuine advertised levels; never edit an SDP to claim receiver capability.
  function h264Level(fmtp) {
    if (typeof fmtp !== 'string') return null;
    const params = new Map();
    for (const part of fmtp.trim().toLowerCase().split(';')) {
      const pair = /^([\w-]+)\s*=\s*(\S+)$/.exec(part.trim());
      if (!pair || params.has(pair[1])) return null;
      params.set(pair[1], pair[2]);
    }
    const profile = params.get('profile-level-id') ?? '42e01f';
    if (params.get('packetization-mode') !== '1' || !/^[\da-f]{6}$/.test(profile)) return null;
    const id = parseInt(profile.slice(0, 2), 16), flags = parseInt(profile.slice(2, 4), 16);
    const level = parseInt(profile.slice(4), 16);
    const baseline = (id === 0x42 && (flags & 0x4f) === 0x40) ||
      (id === 0x4d && (flags & 0x8f) === 0x80) || (id === 0x58 && (flags & 0xcf) === 0xc0);
    if (!baseline || ![10, 11, 12, 13, 20, 21, 22, 30, 31, 32, 40, 41, 42, 50, 51, 52, 60, 61, 62].includes(level)) return null;
    return level === 11 && (flags & 0x10) ? 10.5 : level; // Level 1b sorts between 1 and 1.1.
  }

  function preferH264(transceiver) {
    try {
      const codecs = globalThis.RTCRtpReceiver?.getCapabilities?.('video')?.codecs ?? [];
      const preferred = codecs.filter(c => c.mimeType?.toLowerCase() === 'video/h264' && h264Level(c.sdpFmtpLine) !== null)
        .sort((a, b) => h264Level(b.sdpFmtpLine) - h264Level(a.sdpFmtpLine));
      if (preferred.length) transceiver.setCodecPreferences?.(preferred);
    } catch (_) { /* Safari may reject this hint; the SDP is still filtered below. */ }
  }

  function videoFormat(sdp, direction) {
    if (typeof sdp !== 'string' || sdp.length > SDP_LIMIT || /[^\x20-\x7e\r\n]/.test(sdp)) return null;
    const lines = sdp.trim().split(/\r?\n/);
    const index = lines.findIndex(line => line.startsWith('m='));
    const origin = /^o=[^ ]+ ([0-9]{1,20}) ([0-9]{1,20}) IN IP[46] [^ ]+$/.exec(lines[1]);
    if (lines[0] !== 'v=0' || !origin || index < 2 || !lines.every(line => /^[a-z]=[ -~]*$/.test(line)) ||
        lines.slice(index + 1).some(line => line.startsWith('m='))) return null;
    const m = /^m=video +([1-9][0-9]{0,4}) +UDP\/TLS\/RTP\/SAVPF +(\d{1,3}(?: +\d{1,3})*)$/i.exec(lines[index]);
    if (!m || Number(m[1]) > 65535) return null;
    const pts = m[2].split(/ +/);
    if (pts.some(pt => String(Number(pt)) !== pt || Number(pt) > 127) || new Set(pts).size !== pts.length) return null;
    const media = lines.slice(index + 1);
    if (lines.filter(line => /^a=(?:sendrecv|recvonly|sendonly|inactive)$/i.test(line)).length !== 1 ||
        !media.includes(`a=${direction}`) || !media.includes('a=rtcp-mux')) return null;
    const h264 = new Map();
    for (const pt of pts) {
      if (Number(pt) < 96) continue;
      const rtpmap = media.filter(line => new RegExp(`^a=rtpmap:${pt} `, 'i').test(line));
      const fmtp = media.filter(line => new RegExp(`^a=fmtp:${pt} `, 'i').test(line));
      if (rtpmap.length !== 1 || !new RegExp(`^a=rtpmap:${pt} +H264/90000$`, 'i').test(rtpmap[0]) || fmtp.length !== 1) continue;
      const level = h264Level(fmtp[0].slice(`a=fmtp:${pt}`.length).trim());
      if (level !== null) h264.set(pt, level);
    }
    return { lines, index, origin, media, pts, h264 };
  }

  function wireSdp(format, pts) {
    // No SDP default destination, ICE candidates, RTCP endpoint, related
    // address, origin IP, or unrecognized transport attributes cross the wire.
    return serialize(format.lines.flatMap((line, i) => {
      if (i === 1) return [`o=- ${format.origin[1]} ${format.origin[2]} IN IP4 0.0.0.0`];
      if (i === format.index) return [`m=video 9 UDP/TLS/RTP/SAVPF ${pts.join(' ')}`];
      if (line.startsWith('c=')) return ['c=IN IP4 0.0.0.0'];
      if (line.startsWith('s=')) return ['s=-'];
      if (line === 'v=0' || /^t=\d+ \d+$/.test(line)) return [line];
      const codecAttr = /^a=(rtpmap|fmtp|rtcp-fb):(\d{1,3}|\*) /i.exec(line);
      if (codecAttr) return pts.includes(codecAttr[2]) || codecAttr[1] === 'rtcp-fb' && codecAttr[2] === '*' ? [line] : [];
      return /^a=(?:(?:group:BUNDLE|mid:|ice-ufrag:|ice-pwd:|fingerprint:|setup:|msid-semantic:|msid:|ssrc:|extmap:).+|ice-lite|rtcp-mux|rtcp-rsize|extmap-allow-mixed|recvonly|sendonly)$/i.test(line) ? [line] : [];
    }));
  }

  function hostCandidates(format, host) {
    const candidates = new Map();
    for (const line of format.media) {
      const m = /^a=candidate:([A-Za-z0-9+/_-]{1,32}) +1 +udp +(\d{1,10}) +([^ ]+) +(\d{1,5}) +typ +host(?: +.*)?$/i.exec(line);
      if (!m || m[3] !== host || !privateHost(m[3]) || +m[2] < 1 || +m[2] > 0xffffffff || +m[4] < 1 || +m[4] > 65535) continue;
      if (!candidates.has(+m[4])) candidates.set(+m[4], `candidate:${m[1]} 1 udp ${+m[2]} ${host} ${+m[4]} typ host`);
    }
    return candidates.size <= 8 ? [...candidates.values()] : [];
  }

  const supported = (video, host) => privateHost(host) && typeof RTCPeerConnection === 'function' &&
    typeof MediaStream === 'function' && typeof video?.requestVideoFrameCallback === 'function';

  class Attempt {
    constructor({ video, host, displayGeneration, width, height, settings, limits = limitsFor(), request, onUpdate, onFailure }) {
      Object.assign(this, { video, host, displayGeneration, sourceWidth: width, sourceHeight: height, limits,
        settings: settingsFor(settings, limits), request, onUpdate, onFailure });
      this.tier = this.settings?.tier;
      this.pollAbort = new AbortController();
      this.byteSamples = [];
      this.inputEpoch = 0;
      this.recoveryFloor = -1;
      this.presented = 0;
      this.state = 'starting';
      this.viewReady = false;
      this.samples = [];
      this.pollErrors = 0;
      this.visibleMs = this.visibleFrames = 0;
    }

    async start() {
      if (this.stopped || this.pc) return;
      if (!this.settings) return this.fail('视频设置无效；自定义仅支持本次运行上限内的整数 Mbps。');
      this.started = performance.now();
      this.watch();
      try {
        const pc = this.pc = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
        this.transceiver = pc.addTransceiver('video', { direction: 'recvonly' });
        preferH264(this.transceiver);
        pc.ontrack = ({ track }) => this.attachTrack(track);
        pc.onconnectionstatechange = pc.oniceconnectionstatechange = () => this.connectionChanged();
        const offer = await pc.createOffer();
        if (this.stopped) return;
        await pc.setLocalDescription(offer);
        if (this.stopped) return;
        // The sender learns the client's peer-reflexive Tailnet route from
        // authenticated ICE checks. No gathering wait or local candidate signal.
        const format = videoFormat(pc.localDescription?.sdp, 'recvonly');
        const pts = format && [...format.h264.keys()].sort((a, b) => format.h264.get(b) - format.h264.get(a));
        if (!pts?.length) return this.fail('浏览器未提供 H.264 受限基线格式（分包模式 1）。');
        this.offered = format.h264;
        const receipt = {};
        // A stopped attempt must still collect and close a late start key.
        this.lastPollContact = performance.now();
        const data = await this.request({ op: 'start', displayGeneration: this.displayGeneration,
          sdp: wireSdp(format, pts), ...this.settings }, { receipt });
        if (validKey(data?.key)) this.key = data.key;
        if (this.stopped) { this.flushClose(); return; }
        if (receipt.status !== 202 || !this.key || data?.state !== 'starting' || data.displayGeneration !== this.displayGeneration) {
          return this.fail('Windows 返回的高清会话或显示器版本无效。');
        }
        void this.poll();
      } catch (error) {
        this.fail(sourceChanged(error) ?? (error?.status === 422 ? reasons.get('unsupported_preset') :
          '无法启动高清预览，请确认私网连接和浏览器的 H.264 支持。'), { status: error?.status });
      }
    }

    async poll() {
      if (this.stopped) return;
      const receipt = {}, sentAt = performance.now(), presented = this.presented;
      try {
        const data = await this.request({ op: 'poll', key: this.key, presented }, { signal: this.pollAbort.signal, receipt });
        if (this.stopped) return;
        if (receipt.status !== 200 || !states.includes(data?.state) || typeof data.viewReady !== 'boolean' ||
            typeof data.recovering !== 'boolean' || count(data.inputEpoch) === null ||
            data.viewReady !== (data.inputEpoch > 0) ||
            [data.captured, data.encoded, data.submitted].some(value => count(value) === null)) {
          return this.fail('Windows 返回的高清状态或输入代次无效。');
        }
        if (data.displayGeneration !== this.displayGeneration) return this.fail('高清显示器已更新。');
        const { state, viewReady, captured, encoded, submitted, width, height, fps, bitrate, sdp, reason } = data;
        Object.assign(this, { state, captured, encoded, submitted });
        if (['disconnected', 'finished', 'failed'].includes(state)) {
          return this.fail(reasons.get(reason) ?? (state === 'disconnected' ? '高清媒体连接中断。' : 'Windows 已停止高清预览。'), { reason });
        }
        this.pollErrors = 0;
        this.lastPollContact = sentAt; // A delayed response does not prove a fresh acknowledgement.
        if (width !== undefined || height !== undefined) {
          if (!this.acceptSize(width, height)) return this.fail('Windows 返回了与当前桌面不匹配的高清尺寸。');
        }
        const adaptive = ['auto', 'economy'].includes(this.settings.quality);
        if (fps !== undefined && (!FPS.includes(fps) || fps !== this.settings.fps)) {
          return this.fail('当前组合不支持所请求的固定帧率；未自动降级，请改选 90 / 60 / 30 fps。');
        }
        if (data.quality !== undefined && data.quality !== this.settings.quality) return this.fail('Windows 更改了所请求的画质。');
        if (data.tier !== undefined && adaptive) {
          if (count(data.tier) === null || data.tier >= this.limits[this.settings.quality].length) return this.fail('Windows 返回了无效的自动画质档位。');
          this.tier = data.tier;
        }
        const expected = adaptive ? this.limits[this.settings.quality][this.tier] : targetFor(this.settings);
        if (bitrate !== undefined && (count(bitrate) === null || bitrate !== expected)) return this.fail('Windows 未按所请求的编码目标批准此组合；继续使用 PNG。');
        if (fps !== undefined) this.targetFps = fps;
        if (bitrate !== undefined) this.targetBitrate = bitrate;
        // Only the current media's ENGINE report proves the selected encoder;
        // packaged capability labels are not evidence of actual use.
        this.encoder = data.encoder === 'software-mf' ? '软件MF' : data.encoder === 'hardware-mf' ? '硬件MF' : null;
        this.queueAgeMs = Number.isFinite(data.queueAgeMs) && data.queueAgeMs >= 0 ? data.queueAgeMs : null;
        this.configState = known(data.configState, ['pending', 'applied', 'rejected']);
        this.pendingTier = count(data.pendingTier);
        this.configRevision = count(data.configRevision);
        if (this.adaptPending && this.adaptRevision !== undefined && this.configRevision !== null &&
            this.configRevision >= this.adaptRevision && ['applied', 'rejected'].includes(this.configState)) {
          if (this.configState === 'rejected') (this.rejectedTiers ??= new Set()).add(this.requestedAdaptTier);
          this.adaptPending = false;
          this.adaptRevision = undefined;
        }
        for (const field of ['freshSourceFrames', 'encodedBytes', 'sentRtpBytes', 'droppedAus']) this[field] = count(data[field]);
        if (sdp !== undefined && sdp !== this.answer) {
          if (this.answer) return this.fail('Windows 更改了本轮高清协商。');
          await this.attachAnswer(sdp);
          if (this.stopped) return;
        }
        const fresh = this.lastPresented !== undefined && performance.now() - this.lastPresented < PRESENT_STALE_MS &&
          performance.now() - sentAt < PRESENT_STALE_MS;
        const resumed = viewReady && !data.recovering && presented > this.recoveryFloor && presented > 0 && fresh && !this.transportInterrupted();
        if (resumed) {
          this.viewReady = true;
          this.inputEpoch = data.inputEpoch;
          this.recovering = false;
          this.recoveryReason = '';
        } else if (this.presented > 0) {
          this.pause(!fresh ? 'frames' : data.recovering || !viewReady ? 'view' : 'input');
        }
        this.recordRate(performance.now());
        this.onUpdate();
        this.pollTimer = setTimeout(() => void this.poll(), POLL_MS);
        void this.readStats();
      } catch (error) {
        if (this.stopped) return;
        this.pause('poll');
        if (transientPoll(error, receipt.status) && this.pollErrors < POLL_RETRY_MS.length &&
            performance.now() - this.lastPollContact < POLL_LEASE_MS) {
          this.pollTimer = setTimeout(() => void this.poll(), POLL_RETRY_MS[this.pollErrors++]);
          return;
        }
        this.fail(sourceChanged(error) ?? '无法继续读取 Windows 高清状态；已暂停视频，请手动重试。', { status: error?.status });
      }
    }

    async attachAnswer(sdp) {
      const format = videoFormat(sdp, 'sendonly');
      const pt = format?.pts[0], level = format?.h264.get(pt);
      if (format?.pts.length !== 1 || level === undefined || !this.offered.has(pt) || level > this.offered.get(pt)) {
        return this.fail('Windows 返回的视频协商不符合浏览器的单路 H.264 格式。');
      }
      const candidates = hostCandidates(format, this.host);
      if (!candidates.length) return this.fail('Windows 未提供与本页私网地址一致的 UDP 候选。');
      try {
        await this.pc.setRemoteDescription({ type: 'answer', sdp: wireSdp(format, [pt]) });
        let accepted = 0;
        for (const candidate of candidates) {
          if (this.stopped) return;
          try { await this.pc.addIceCandidate({ candidate, sdpMLineIndex: 0 }); accepted++; }
          catch (_) { /* A different valid candidate may still be accepted. */ }
        }
        if (this.stopped) return;
        if (!accepted) return this.fail('浏览器未能装载私网 UDP 候选。');
        try { await this.pc.addIceCandidate(null); } catch (_) { /* Older WebKit may reject the global end marker. */ }
        if (!this.stopped) this.answer = sdp;
      } catch (_) { this.fail('浏览器未能应用 Windows 的 H.264 协商。'); }
    }

    attachTrack(track) {
      if (this.stopped || track?.kind !== 'video' || this.stream) return;
      try {
        this.track = track;
        this.stream = new MediaStream([track]);
        track.onended = () => this.fail('Windows 视频轨已结束。');
        this.video.muted = true;
        this.video.srcObject = this.stream;
        this.decodeBase = count(this.video.webkitDecodedFrameCount) ?? 0;
        this.video.addEventListener('error', this.onVideoError = () => {
          if (this.video.srcObject === this.stream && this.video.error) this.fail('浏览器无法播放高清桌面。');
        });
        this.watchFrames();
        this.play();
      } catch (_) { this.fail('浏览器无法接收高清桌面视频轨。'); }
    }

    play() {
      if (this.stopped || !this.stream) return;
      const token = this.playToken = {};
      this.autoplayBlocked = false;
      const rejected = (error) => {
        if (this.stopped || this.playToken !== token) return;
        if (error?.name !== 'NotAllowedError') return this.fail('浏览器无法播放高清桌面。');
        this.autoplayBlocked = true;
        this.onUpdate();
      };
      try { Promise.resolve(this.video.play()).catch(rejected); }
      catch (error) { rejected(error); }
      this.onUpdate();
    }

    watchFrames() {
      if (this.stopped) return;
      try {
        this.frameCallback = this.video.requestVideoFrameCallback((_now, metadata) => {
          if (this.stopped || document.hidden || this.video.srcObject !== this.stream) return;
          // A callback from the playing stream proves composition. A paused
          // poster, decoded counters, readyState and currentTime do not.
          if (this.video.paused) { this.watchFrames(); return; }
          const n = count(metadata?.presentedFrames);
          const delta = n !== null && this.lastFrameNumber != null && n >= this.lastFrameNumber ? n - this.lastFrameNumber : 1;
          this.lastFrameNumber = n;
          const w = this.video.videoWidth || metadata?.width, h = this.video.videoHeight || metadata?.height;
          if (!this.acceptSize(w, h)) return this.fail('浏览器收到的高清尺寸与当前桌面不匹配。');
          if (delta > 0) {
            const first = this.presented === 0;
            // Count gaps only within this stream.
            this.presented = Math.min(Number.MAX_SAFE_INTEGER, this.presented + delta);
            this.lastPresented = performance.now();
            if (first) { this.recordRate(this.lastPresented); this.onUpdate(); }
          }
          this.watchFrames();
        });
      } catch (_) { this.fail('浏览器无法确认高清画面已呈现。'); }
    }

    acceptSize(w, h) {
      if (!Number.isInteger(w) || !Number.isInteger(h) || w < 2 || h < 2 || w % 2 || h % 2 ||
          w > Math.min(1920, this.sourceWidth) || h > Math.min(1080, this.sourceHeight) ||
          Math.abs(w * this.sourceHeight - h * this.sourceWidth) > 2 * Math.max(this.sourceWidth, this.sourceHeight) ||
          this.width !== undefined && (w !== this.width || h !== this.height)) return false;
      this.width = w;
      this.height = h;
      return true;
    }

    ready() {
      const now = performance.now();
      return !this.stopped && !this.recovering && this.key && this.answer && this.viewReady && this.inputEpoch > 0 && this.presented > 0 &&
        !document.hidden && !this.transportInterrupted() && this.video.srcObject === this.stream && !this.video.paused &&
        now - this.lastPresented < PRESENT_STALE_MS && now - this.lastPollContact < 2000;
    }

    pause(reason) {
      if (this.stopped) return;
      if (!this.recovering) {
        this.recovering = true;
        this.recoveryStarted = performance.now();
        this.recoveryFloor = this.presented;
      }
      this.recoveryReason = stalledBy[reason];
      this.inputEpoch = 0;
      this.viewReady = false;
      this.onUpdate(); // Input is fenced immediately, independently of stream recovery.
    }

    watch() {
      if (this.stopped) return;
      const now = performance.now();
      if (!this.presented && now - this.started >= FIRST_VIEW_MS) return this.fail(reasons.get('first_frame_timeout'));
      if (this.key && now - this.lastPollContact >= POLL_LEASE_MS) return this.fail(reasons.get('viewer_gone'));
      if (this.recovering && now - this.recoveryStarted >= RECOVERY_MAX_MS) return this.fail('高清恢复窗口已结束，请确认 PNG 后手动开启。');
      if (this.lastPresented !== undefined) {
        const age = now - this.lastPresented;
        if (age >= RECOVERY_MAX_MS) return this.fail(reasons.get('video_stalled'), { reason: 'video_stalled' });
        if (age >= PRESENT_STALE_MS || this.video.paused) this.pause('frames');
        else if (now - this.lastPollContact >= 2000) this.pause('poll');
      }
      this.watchTimer = setTimeout(() => this.watch(), 250);
    }

    connection() {
      return {
        ice: known(this.pc?.iceConnectionState, ['new', 'checking', 'connected', 'completed', 'disconnected', 'failed', 'closed']),
        dtls: known(this.transceiver?.receiver?.transport?.state ?? this.dtls, ['new', 'connecting', 'connected', 'failed', 'closed']),
        peer: known(this.pc?.connectionState, ['new', 'connecting', 'connected', 'disconnected', 'failed', 'closed'])
      };
    }

    transportInterrupted() { return Object.values(this.connection()).includes('disconnected'); }

    connectionChanged() {
      if (this.stopped) return;
      if (Object.values(this.connection()).some(value => ['failed', 'closed'].includes(value))) return this.fail('高清媒体连接中断。');
      // A short ICE interruption retains the receiver, but never retains input permission.
      if (this.transportInterrupted()) this.pause('view');
      else this.onUpdate();
    }

    async readStats() {
      if (this.stopped || this.readingStats) return;
      this.readingStats = true;
      try {
        const stats = await this.pc.getStats();
        if (this.stopped) return;
        let inbound, transport;
        stats.forEach(report => {
          if (report.type === 'transport' && (!transport || report.dtlsState === 'connected')) transport = report;
          if (report.type === 'inbound-rtp' && (report.kind ?? report.mediaType) === 'video' &&
              (!inbound || (count(report.packetsReceived) ?? -1) > (count(inbound.packetsReceived) ?? -1))) inbound = report;
        });
        const receiver = inbound?.transportId && stats.get?.(inbound.transportId);
        const mime = inbound?.codecId && stats.get?.(inbound.codecId)?.mimeType;
        this.dtls = (receiver || transport)?.dtlsState ?? this.dtls;
        this.packets = count(inbound?.packetsReceived) ?? this.packets;
        this.decoded = count(inbound?.framesDecoded) ?? this.decoded;
        this.codecConfirmed ||= typeof mime === 'string' && mime.toLowerCase() === 'video/h264';
        const now = performance.now(), bytes = count(inbound?.bytesReceived);
        if (bytes !== null) {
          const previous = this.byteSamples[this.byteSamples.length - 1];
          if (previous && bytes < previous.bytes) this.byteSamples.length = 0;
          this.byteSamples.push({ now, bytes });
          while (this.byteSamples.length > 2 && this.byteSamples[1].now <= now - RATE_MS) this.byteSamples.shift();
          if (this.byteSamples.length > 60) this.byteSamples.shift();
        }
        this.evaluateAdaptation(now, inbound);
        this.connectionChanged();
      } catch (_) { /* Missing browser stats must not block the next lease poll. */ }
      finally { this.readingStats = false; }
    }

    evaluateAdaptation(now, inbound) {
      if (!this.limits.liveAdaptation || !['auto', 'economy'].includes(this.settings.quality)) return;
      if (this.adaptSample && now - this.adaptSample.now < 1000) return;
      const next = { now, packets: count(inbound?.packetsReceived), lost: count(inbound?.packetsLost),
        decoded: count(inbound?.framesDecoded), presented: this.presented, fresh: this.freshSourceFrames };
      const previous = this.adaptSample;
      this.adaptSample = next;
      if (!previous || now - previous.now > 3000 || !this.ready()) { this.goodSince = undefined; this.adverseSamples = 0; return; }
      const delta = (field) => previous[field] !== null && next[field] !== null && next[field] >= previous[field] ? next[field] - previous[field] : null;
      const packets = delta('packets'), lost = delta('lost'), decoded = delta('decoded'), fresh = delta('fresh');
      const loss = packets !== null && lost !== null && packets + lost > 0 ? lost / (packets + lost) : null;
      const slowDecode = decoded !== null && decoded * 1000 / (now - previous.now) < this.settings.fps * .75;
      // An intentionally paced IDR can age in the bounded send queue on a healthy link.
      // Queue age alone is not network-capacity evidence: require corroborating loss or decode pressure.
      const highLoss = loss !== null && loss >= .03;
      const adverse = (this.queueAgeMs !== null && this.queueAgeMs >= 150 && (highLoss || slowDecode)) ||
        (packets > 0 && highLoss && slowDecode);
      const progressing = decoded !== null && decoded * 1000 / (now - previous.now) >= this.settings.fps * .9 &&
        (next.presented - previous.presented) * 1000 / (now - previous.now) >= this.settings.fps * .8;
      const good = !adverse && fresh > 0 && progressing &&
        (this.queueAgeMs !== null && this.queueAgeMs <= 30 || loss !== null && loss < .01);
      this.adverseSamples = adverse ? (this.adverseSamples ?? 0) + 1 : 0;
      if (!good) this.goodSince = undefined;
      else this.goodSince ??= now;
      if (this.adaptPending || this.configState === 'pending') return;
      const elapsed = now - (this.lastAdaptAt ?? this.started);
      const ladder = this.limits[this.settings.quality];
      if (this.adverseSamples >= 2 && elapsed >= 5000 && this.tier + 1 < ladder.length) void this.adapt(this.tier + 1, now);
      else if (good && now - this.goodSince >= 15000 && elapsed >= 10000 && this.tier > 0) void this.adapt(this.tier - 1, now);
    }

    async adapt(tier, now) {
      if (this.stopped || this.rejectedTiers?.has(tier)) return;
      this.adaptPending = true;
      this.requestedAdaptTier = tier;
      this.lastAdaptAt = now;
      this.adverseSamples = 0;
      this.goodSince = undefined;
      const receipt = {};
      try {
        const data = await this.request({ op: 'adapt', key: this.key, tier }, { signal: this.pollAbort.signal, receipt });
        if (this.stopped) return;
        if (![200, 202].includes(receipt.status) || count(data?.configRevision) === null ||
            (data.requestedTier ?? (receipt.status === 200 ? data.tier : undefined)) !== tier) {
          this.adaptPending = false;
        } else this.adaptRevision = data.configRevision;
        // Only a later poll carrying native's CONFIG acknowledgement changes the displayed target/tier.
      } catch (error) {
        this.adaptPending = false;
        if (this.stopped) return;
        if ([401, 403, 410, 412].includes(error?.status)) this.fail('自动画质调整的会话确认失效，已切回 PNG。', { status: error.status });
        else if ([400, 422].includes(error?.status)) {
          (this.rejectedTiers ??= new Set()).add(tier);
          this.configState = 'rejected';
          this.onUpdate();
        }
        // A 409 cooldown/busy response or transient failure does not alter a valid stream.
      }
    }

    recordRate(now) {
      if (!this.presented) return;
      this.samples.push({ now, count: this.presented });
      while (this.samples.length > 1 && this.samples[0].now < now - RATE_MS) this.samples.shift();
    }

    markDisplayed() {
      // The PNG canvas was covering the player through startup. Only count
      // progress after the app exposes the acknowledged HD view.
      this.visibleStart = performance.now();
      this.visibleBase = this.presented;
    }

    visiblePlayback() {
      if (this.visibleStart === undefined) return null;
      // End at the most recent real frame, not at a hidden event, stalled
      // timeout or close response. This is presentation, not input latency.
      const ms = Math.max(0, this.lastPresented - this.visibleStart);
      const rate = ms >= 250 ? (this.presented - this.visibleBase) * 1000 / ms : null;
      return `高清已显示 ${(ms / 1000).toFixed(1)} 秒 · 本轮平均呈现 ${rate?.toFixed(1) ?? '—'} fps（不含准备时间）`;
    }

    metrics() {
      const { ice, dtls, peer } = this.connection();
      const first = this.samples[0], last = this.samples[this.samples.length - 1];
      const rate = first && last.now - first.now >= 250 ? (last.count - first.count) * 1000 / (last.now - first.now) : null;
      const webkit = this.stream && this.video.srcObject === this.stream ? count(this.video.webkitDecodedFrameCount) : null;
      const decoded = this.decoded ?? (webkit === null ? null : Math.max(0, webkit - this.decodeBase));
      const codec = this.codecConfirmed || this.presented && this.answer ? 'H.264' : '—';
      const firstByte = this.byteSamples[0], lastByte = this.byteSamples[this.byteSamples.length - 1];
      const receiveMbps = firstByte && performance.now() - lastByte.now <= 2000 && lastByte.now - firstByte.now >= 250 ?
        (lastByte.bytes - firstByte.bytes) * 8 / ((lastByte.now - firstByte.now) * 1000) : null;
      return { ice, dtls, peer, rate, decoded, codec, receiveMbps, presented: this.presented,
        output: this.presented && this.width ? `${this.width}×${this.height}` : '—',
        target: this.targetBitrate ? `${this.targetBitrate / 1000000} Mbps` : '—' };
    }

    diagnostics() {
      const m = this.metrics();
      const requestedBps = ['auto', 'economy'].includes(this.settings?.quality) ? this.limits[this.settings.quality][this.settings.tier] :
        this.settings ? targetFor(this.settings) : null;
      return [
        `实际输出 ${m.output} · 实际编码 ${m.codec} · ICE ${m.ice} / DTLS ${m.dtls} / 媒体 ${m.peer}`,
        this.encoder ? `本轮实际编码器 ${this.encoder}（Windows 原生确认，不代表目标帧率已达标）` : null,
        `Windows ${this.state} · 采集 ${fmt(this.captured)} / 编码 ${fmt(this.encoded)} / 提交 ${fmt(this.submitted)} 帧`,
        `浏览器接收 ${fmt(this.packets)} 包 / 解码 ${fmt(m.decoded)} 帧 / 呈现 ${m.presented} 帧 · ${m.rate?.toFixed(1) ?? '—'} fps（近 5 秒）`,
        this.visiblePlayback(),
        `请求 ${LABELS[this.settings?.quality] ?? '—'} · ${requestedBps ? requestedBps / 1000000 : '—'} Mbps · ${this.settings?.fps ?? '—'} fps（目标，未作达标承诺）`,
        `当前编码目标 ${fmt(this.targetFps)} fps · 目标码率 ${m.target}（不是实测速率）`,
        `实测 RTP 接收 ${m.receiveMbps?.toFixed(2) ?? '未知'} Mbps（近 5 秒；非链路容量，不含隧道开销）`,
        this.freshSourceFrames !== null && this.freshSourceFrames !== undefined ? `新源帧 ${this.freshSourceFrames} · 编码字节 ${fmt(this.encodedBytes)} · RTP 发送字节 ${fmt(this.sentRtpBytes)} · 丢弃 AU ${fmt(this.droppedAus)} · 队列年龄 ${fmt(this.queueAgeMs)} ms` : null,
        this.configState === 'pending' ? '自动码率调整待编码器确认；仍显示上次实际批准目标。' :
          this.configState === 'rejected' ? '编码器拒绝自动档位调整；保留上次批准目标。' : null,
        this.recovering ? `恢复中：${this.recoveryReason}；输入已释放，恢复后须手动开启控制。` : null
      ].filter(Boolean).join('\n');
    }

    fail(message, detail = {}) {
      if (this.stopped || this.failed) return;
      this.failed = true;
      this.onFailure(message, detail);
    }

    stop() {
      if (!this.stopped) {
        this.stopped = true;
        this.pollAbort.abort();
        clearTimeout(this.pollTimer);
        clearTimeout(this.watchTimer);
        if (this.frameCallback != null) this.video.cancelVideoFrameCallback?.(this.frameCallback);
        if (this.onVideoError) this.video.removeEventListener('error', this.onVideoError);
        if (this.track) this.track.onended = null;
        if (this.pc) {
          this.pc.ontrack = this.pc.onconnectionstatechange = this.pc.oniceconnectionstatechange = null;
          this.pc.close();
        }
        if (this.stream && this.video.srcObject === this.stream) {
          this.video.pause();
          this.video.srcObject = null;
        }
      }
      // The app may defer close until after a display/privacy POST. Until then,
      // a late start reply cannot close a key ahead of the mutation.
      return () => { this.closeAllowed = true; return this.flushClose(); };
    }

    flushClose() {
      if (!this.closeAllowed || !this.key) return null;
      return this.closeRequest ??= this.request({ op: 'close', key: this.key }).catch(() => {});
    }
  }

  globalThis.DesktopVideo = Object.freeze({ privateHost, supported, limitsFor, settingsFor, Attempt });
})();
