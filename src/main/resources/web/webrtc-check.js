(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const ui = Object.fromEntries(['stop','prepare','send','codeInput','codeCard','code','result','diagnostic','preview','testCard'].map(id => [id,$(id)]));
  const LIMIT = 16384, WIDTH = 640, HEIGHT = 360;
  const endpoint = '/api/webrtc-check';
  const request = {method:'POST',headers:{'Content-Type':'application/json','X-Remote-Browser':'1'},
    credentials:'omit',mode:'same-origin',referrerPolicy:'same-origin',redirect:'error',cache:'no-store'};
  let test = null;
  const message = (text) => { ui.result.textContent = text; };
  const live = (t) => test === t;
  function buttons() {
    ui.stop.disabled = !test;
    ui.prepare.disabled = ui.send.disabled = ui.codeInput.disabled = Boolean(test);
  }
  function clearCode() {
    ui.codeCard.hidden = true;
    ui.code.textContent = '';
  }
  const validKey = (key) => typeof key === 'string' && /^[A-Za-z0-9_-]{32}$/.test(key);
  function closePair(key) {
    if (!validKey(key)) return;
    void fetch(endpoint,{...request,keepalive:true,body:JSON.stringify({op:'close',key})}).catch(() => {});
  }
  function stop(note) {
    const t = test;
    test = null;
    if (t) {
      t.controller.abort();
      clearTimeout(t.deadline);
      clearTimeout(t.pollTimer);
      clearTimeout(t.playDeadline);
      clearInterval(t.paintTimer);
      for (const pc of t.peers) pc.close();
      for (const track of t.tracks) track.stop();
      closePair(t.key);
    }
    if (t) showDiagnostics(t);
    ui.preview.pause();
    // Keep the failed receiver's player and diagnostic text in view; only detach the stream.
    ui.preview.srcObject = null;
    clearCode();
    buttons();
    if (note) message(note);
  }
  function start(kind) {
    if (test) throw new Error('请先停止当前自检。');
    if (typeof RTCPeerConnection !== 'function') throw new Error('此浏览器或私网 HTTP 页面未提供 WebRTC。');
    const t = { kind, peers: [], tracks: [], ticks: 0, controller: new AbortController() };
    test = t;
    t.deadline = setTimeout(() => { if (live(t)) stop('本轮自检已到期。页面保留了上一轮诊断。'); }, 180000);
    ui.preview.hidden = kind !== 'receiver';
    ui.testCard.hidden = true;
    ui.diagnostic.hidden = false;
    showDiagnostics(t);
    buttons();
    return t;
  }
  function assertLive(t) { if (!live(t)) throw new Error('自检已停止。'); }
  function peer(t) {
    const pc = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
    t.peers.push(pc);
    pc.onconnectionstatechange = () => {
      if (!live(t)) return;
      if (pc.connectionState === 'failed') message('媒体连接失败，页面会保留连接状态和收发计数。');
      else if (pc.connectionState === 'connected' && t.kind === 'sender') message('媒体已连接；请在 iPad 看方块是否持续移动。');
    };
    return pc;
  }
  function preferH264(transceiver) {
    const codecs = globalThis.RTCRtpReceiver?.getCapabilities?.('video')?.codecs?.filter(c => c.mimeType?.toLowerCase() === 'video/h264');
    if (codecs?.length && typeof transceiver?.setCodecPreferences === 'function') {
      try { transceiver.setCodecPreferences(codecs); }
      catch (_) { /* Some older implementations expose capabilities but reject this preference. Report the negotiated codec. */ }
    }
  }
  function localAddress(address) {
    const a = address?.toLowerCase();
    if (!a || a.length > 253) return false;
    if (/^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.local$/.test(a) || /^(?:(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):[0-9a-f:]+|::1)$/.test(a)) return true;
    if (!/^[0-9]{1,3}(?:\.[0-9]{1,3}){3}$/.test(a)) return false;
    const bytes = a.split('.').map(Number), [n,m] = bytes;
    return bytes.every(x => x <= 255) && (n === 10 || n === 127 || n === 100 && m >= 64 && m <= 127 ||
      n === 172 && m >= 16 && m <= 31 || n === 192 && m === 168 || n === 169 && m === 254);
  }
  // Only single-direction video, with host candidates for local/private addresses. No data channel or media devices.
  function checkSdp(sdp, direction, filter = false) {
    if (typeof sdp !== 'string' || sdp.length < 32 || sdp.length > LIMIT || /[\u0000-\u0008\u000b\u000c\u000e-\u001f]/.test(sdp)) {
      throw new Error('对方信息为空、太长或格式无效。');
    }
    let lines = sdp.trim().split(/\r?\n/);
    const media = lines.filter(line => line.startsWith('m='));
    const directions = lines.filter(line => /^a=(sendrecv|sendonly|recvonly|inactive)$/.test(line));
    if (lines[0] !== 'v=0' || media.length !== 1 || !/^m=video [1-9][0-9]{0,4} UDP\/TLS\/RTP\/SAVPF [0-9 ]+$/.test(media[0]) ||
        directions.length !== 1 || directions[0] !== `a=${direction}`) throw new Error('只接受预期方向的单路 WebRTC 测试视频。');
    let count = 0;
    lines = lines.filter(line => {
      if (!line.startsWith('a=candidate:')) return true;
      const parts = line.split(/\s+/);
      if (parts[6] === 'typ' && parts[7]?.toLowerCase() === 'host' && localAddress(parts[4])) { count++; return true; }
      if (!filter) throw new Error('对端未提供有效的私网视频地址。');
      return false; // Never send public interface addresses in the browser's candidate list.
    });
    if (count === 0 || count > 32) throw new Error('浏览器没有提供可用的私网视频候选。本轮测不了，PNG 远控不受影响。');
    return lines.join('\r\n') + '\r\n';
  }
  async function remoteDescription(t, pc, type, sdp, direction) {
    assertLive(t);
    const base = [], candidates = [];
    let end = false;
    for (const line of checkSdp(sdp, direction).split('\r\n')) {
      if (line.startsWith('a=candidate:')) candidates.push(line.slice(2));
      else if (line === 'a=end-of-candidates') end = true;
      else base.push(line);
    }
    const progress = t.remoteCandidates = {accepted:0, total:candidates.length};
    try { await pc.setRemoteDescription({type,sdp:base.join('\r\n')}); }
    catch (_) { throw new Error('浏览器未能读取对方的视频协商信息。PNG 远控不受影响。'); }
    assertLive(t);
    for (const candidate of candidates) {
      try { await pc.addIceCandidate({candidate,sdpMLineIndex:0}); }
      catch (_) {
        // A browser can reject a private candidate (e.g. mDNS) yet still discover a peer-reflexive path.
        assertLive(t);
        continue;
      }
      assertLive(t);
      progress.accepted++;
    }
    // Do not signal gathering complete when it was not advertised, or close an empty checklist early.
    if (end && progress.accepted > 0) {
      try { await pc.addIceCandidate(null); }
      catch (_) { /* Older browsers may not implement the global end-of-candidates marker. */ }
      assertLive(t);
    }
  }
  async function localDescription(t, pc, description, direction) {
    assertLive(t);
    await pc.setLocalDescription(description);
    assertLive(t);
    if (pc.iceGatheringState !== 'complete') await new Promise(resolve => {
      const timer = setTimeout(done, 7000);
      function done() {
        clearTimeout(timer);
        pc.removeEventListener('icegatheringstatechange', change);
        t.controller.signal.removeEventListener('abort', done);
        resolve();
      }
      function change() { if (pc.iceGatheringState === 'complete' || !live(t)) done(); }
      pc.addEventListener('icegatheringstatechange', change);
      t.controller.signal.addEventListener('abort', done, {once:true});
      change();
    });
    assertLive(t);
    return checkSdp(pc.localDescription?.sdp, direction, true);
  }
  function animate(t) {
    const ctx = ui.testCard.getContext('2d', {alpha:false});
    if (!ctx || typeof ui.testCard.captureStream !== 'function') throw new Error('这一端不能生成 Canvas 合成媒体。请用 Windows 浏览器作发送端。');
    // Keep the source visible and explicitly request one sample per draw, including on an idle desktop.
    ui.testCard.hidden = false;
    let stream = ui.testCard.captureStream(0);
    let track = stream.getVideoTracks()[0];
    if (!track) throw new Error('这一端未得到合成视频轨。');
    if (typeof track.requestFrame !== 'function') {
      track.stop();
      stream = ui.testCard.captureStream(15);
      track = stream.getVideoTracks()[0];
      if (!track) throw new Error('这一端未得到合成视频轨。');
    }
    t.tracks.push(track);
    const t0 = performance.now();
    const paint = () => {
      const elapsed = (performance.now()-t0)/1000;
      ctx.fillStyle = '#0f192e'; ctx.fillRect(0,0,WIDTH,HEIGHT);
      ctx.fillStyle = '#e7f2ff'; ctx.font = '28px monospace';
      ctx.fillText('giantsRemote — TEST ONLY',32,56);
      ctx.fillText(`video ${(++t.ticks).toString().padStart(5,'0')}`,32,108);
      ctx.fillStyle = '#f9cb54'; ctx.fillRect(32+(elapsed*110)%(WIDTH-130),180,55,55);
    };
    const tick = () => {
      try { paint(); track.requestFrame?.(); }
      catch (_) { if (live(t)) stop('Windows 浏览器没有继续生成测试帧。'); }
    };
    paint(); track.requestFrame?.();
    t.paintTimer = setInterval(tick,67);
    return {track,stream};
  }
  function receiver(t) {
    const pc = peer(t);
    const transceiver = pc.addTransceiver('video', {direction:'recvonly'});
    preferH264(transceiver);
    pc.ontrack = (event) => {
      if (!live(t) || event.track.kind !== 'video') return;
      ui.preview.srcObject = new MediaStream([event.track]);
      ui.preview.muted = true;
      ui.preview.play().catch(() => { if (live(t)) message('视频轨已建立。若未自动播放，请点一下播放器。'); });
    };
    return pc;
  }
  const count = (n) => Number.isSafeInteger(n) && n >= 0 ? n : -1;
  const states = {
    ice: ['new','checking','connected','completed','disconnected','failed','closed'],
    peer: ['new','connecting','connected','disconnected','failed','closed'],
    dtls: ['new','connecting','connected','failed','closed']
  };
  const known = (kind,value) => states[kind].includes(value) ? value : 'unknown';
  function candidateState(pc) {
    return {ice:known('ice',pc.iceConnectionState),peer:known('peer',pc.connectionState),dtls:'unknown'};
  }
  async function measure(t,pc) {
    const sending=t.kind==='sender';
    const read={...candidateState(pc),codec:'-',frames:-1,packets:-1,card:sending ? t.ticks : -1};
    try {
      const stats=await pc.getStats();
      const wanted=sending?'outbound-rtp':'inbound-rtp';
      const packetField=sending?'packetsSent':'packetsReceived';
      let video, transport;
      // Safari provides forEach even on versions without every RTCStatsReport iterator.
      stats.forEach(r => {
        if (r.type==='transport' && (!transport || r.dtlsState==='connected')) transport=r;
        if (r.type===wanted && (r.kind==='video'||r.mediaType==='video') &&
            (!video||count(r[packetField])>count(video[packetField]))) video=r;
      });
      const actualTransport=video?.transportId && stats.get(video.transportId);
      read.dtls=known('dtls',(actualTransport||transport)?.dtlsState);
      const mime=video?.codecId && stats.get(video.codecId)?.mimeType;
      const name=typeof mime==='string' && mime.toLowerCase().startsWith('video/') ? mime.slice(6).toUpperCase() : '-';
      read.codec=['H264','H265','HEVC','VP8','VP9','AV1','AV1X'].includes(name)?name:'-';
      read.frames=count(video?.[sending?'framesEncoded':'framesDecoded']);
      read.packets=count(video?.[packetField]);
    } catch (_) { /* Older browsers may not expose all measurements. */ }
    if (!live(t)) return;
    t.localStats=read;
    if (!sending) {
      t.playTime=Number.isFinite(ui.preview.currentTime)?ui.preview.currentTime:null;
      if (ui.preview.readyState>=2 && ui.preview.videoWidth>0 && !ui.preview.paused) {
        const presented=ui.preview.getVideoPlaybackQuality?.()?.totalVideoFrames ?? ui.preview.webkitDecodedFrameCount;
        const shown=count(presented)>0 ? presented : read.frames, now=performance.now();
        if (shown>1 && shown!==t.lastCount) t.lastAdvance=now;
        t.lastCount=shown;
        const moving=now-(t.lastAdvance??-Infinity)<2500;
        if (moving || t.playTime>0.25) clearTimeout(t.playDeadline);
        message(`${moving?'正在收帧':'已连接，请观察方块是否持续移动'} · ${read.codec==='-'?'编码待确认':read.codec} · ${ui.preview.videoWidth}×${ui.preview.videoHeight}` +
          (read.frames<0?'':` · 已解码 ${read.frames} 帧`));
      }
    }
    showDiagnostics(t);
    return read;
  }
  function showDiagnostics(t) {
    const fmt=n=>count(n)<0?'—':String(n);
    const line=(s,frames)=>s ? `ICE ${s.ice} / 媒体 ${s.peer} / DTLS ${s.dtls} · ${s.codec==='-'?'编码未知':s.codec} · ${frames}` : '等待数据';
    const send=t.kind==='sender'?t.localStats:t.senderStats;
    const recv=t.kind==='receiver'?t.localStats:null;
    const phrases=[`Windows：${line(send, `测试卡 ${fmt(send?.card)} 次 / 编码 ${fmt(send?.frames)} 帧 / 发出 ${fmt(send?.packets)} 包`)}`];
    if(t.kind==='receiver') {
      phrases.push(`iPad：${line(recv,`收到 ${fmt(recv?.packets)} 包 / 解码 ${fmt(recv?.frames)} 帧 · 播放 ${t.playTime==null?'—':t.playTime.toFixed(1)} 秒`)}`);
      if (t.candidatePath==='tailnet_verified') phrases.push('Windows 路径：已转发经核验的私网 UDP 候选');
      else if (t.candidatePath==='tailnet_unverified') phrases.push('Windows 路径：未核验到私网 UDP 候选，使用浏览器原候选');
      if (t.remoteCandidates) {
        const {accepted,total}=t.remoteCandidates;
        phrases.push(`远端候选：浏览器已接纳 ${accepted} / ${total} 个（不代表 ICE 已选中候选对）`);
      }
    }
    const text=phrases.join('\n');
    if(ui.diagnostic.textContent!==text)ui.diagnostic.textContent=text;
  }
  function noPlayback(t) {
    if (ui.preview.readyState>=2 && ui.preview.videoWidth>0 && ui.preview.paused) {
      message('iPad 已收到画面但播放器未开始。请点一下播放器的播放键。');
      return;
    }
    const local=t.localStats||{}, remote=t.senderStats||{};
    const ice=local.ice, connected=local.peer==='connected'||local.dtls==='connected';
    let reason='短码配对成功，但没有可播放的画面。';
    if (!connected && ['new','checking','failed','disconnected'].includes(ice)) reason='短码配对成功，但两台浏览器未建立媒体连接。';
    else if (local.frames>0) reason='iPad 已解码视频帧，但没有开始呈现。';
    else if (local.packets>0 && local.frames===0) reason='iPad 收到了视频包，但没有解码出画面。';
    else if (remote.packets>0 && local.packets===0) reason='Windows 已发视频包，但 iPad 还没有收到。';
    else if (connected && remote.packets===0) reason='媒体连接已建立，但 Windows 没有发出视频包。';
    if (t.candidatePath==='tailnet_verified') reason += ' 本轮尝试接入 Windows 已核验的私网候选，不代表 ICE 选中此路径。';
    else if (t.candidatePath==='tailnet_unverified') reason += ' 本轮未核验到 Windows 私网候选；条件不变无需反复重试。';
    stop(`${reason} 诊断已保留，PNG 远控不受影响。`);
  }
  async function sender(t, offer) {
    const pc = peer(t);
    const {track,stream} = animate(t);
    await remoteDescription(t,pc,'offer',offer,'recvonly');
    assertLive(t);
    const transceiver = pc.getTransceivers()[0];
    if (!transceiver) throw new Error('发送端没有匹配的视频通道。');
    transceiver.direction = 'sendonly';
    transceiver.sender.setStreams?.(stream);
    await transceiver.sender.replaceTrack(track);
    assertLive(t);
    return localDescription(t,pc,await pc.createAnswer(),'sendonly');
  }
  function run(action) {
    // An old operation must not clear a fresh test after the person presses Stop.
    const before = test;
    const operation = action();
    const owner = test || before;
    operation.catch(error => {
      if (test !== owner) return;
      const hint = error instanceof Error && error.name === 'Error' ? error.message : '该浏览器未能完成本轮 WebRTC 协商。使用 PNG 档不受影响。';
      stop(hint);
    });
  }
  async function signal(t, payload) {
    assertLive(t);
    let response;
    try {
      response = await fetch(endpoint,{...request,body:JSON.stringify(payload),signal:t.controller.signal});
    } catch (_) {
      throw new Error('自检页没有连上 Windows。请保持新版远控服务运行，两端打开同一网址。');
    }
    const value = await response.json().catch(() => null);
    if (!live(t)) { closePair(value?.key); assertLive(t); }
    if (response.status === 404 && payload.op === 'open') throw new Error('Windows 可能还在运行旧版，请启动短码自检版并刷新。');
    if (!response.ok || !value) throw new Error(value?.error || '自检信令失败，PNG 远控不受影响。');
    return value;
  }
  function watchPair(t) {
    t.pollTimer = setTimeout(() => run(async () => {
      if (!live(t)) return;
      if(t.kind==='sender') {
        const stats=await measure(t,t.peers[0]);
        if(live(t))await signal(t,{op:'poll',key:t.key,stats});
      }else{
        const value=await signal(t,{op:'poll',key:t.key});
        if(value.sender)t.senderStats=value.sender;
        if(t.awaitingAnswer && value.sdp){
          if (value.candidatePath==='tailnet_verified'||value.candidatePath==='tailnet_unverified') t.candidatePath=value.candidatePath;
          t.awaitingAnswer=false;
          clearCode();
          message('已配对，正在建立视频连接…');
          t.playDeadline=setTimeout(()=>{if(live(t))noPlayback(t);},20000);
          await remoteDescription(t,t.receiver,'answer',value.sdp,'sendonly');
        }
        if(live(t))await measure(t,t.receiver);
      }
      if(live(t))watchPair(t);
    }),900);
  }
  ui.prepare.addEventListener('click', () => run(async () => {
    const t = start('receiver');
    message('正在准备接收，几秒后显示 6 位码…');
    const pc = t.receiver = receiver(t);
    const offer = await localDescription(t,pc,await pc.createOffer(),'recvonly');
    const value = await signal(t,{op:'open',sdp:offer});
    if (!validKey(value.key)) throw new Error('自检返回的接收信息无效。');
    t.key = value.key;
    if (typeof value.code !== 'string' || !/^[0-9]{6}$/.test(value.code)) throw new Error('自检短码无效。');
    t.awaitingAnswer = true;
    ui.code.textContent = value.code;
    ui.codeCard.hidden = false;
    message('把上方的 6 位码输入 Windows 自检页；iPad 停在这里即可。');
    watchPair(t);
  }));
  function send() {
    if (test) return;
    run(async () => {
      const code = ui.codeInput.value.trim();
      if (!/^[0-9]{6}$/.test(code)) throw new Error('请先输入 iPad 页面显示的 6 位码。');
      const t = start('sender');
      message('正在和 iPad 配对…');
      const value = await signal(t,{op:'join',code});
      if (!validKey(value.key)) throw new Error('自检返回的发送信息无效。');
      t.key = value.key;
      const answer = await sender(t,value.sdp);
      await signal(t,{op:'answer',key:t.key,sdp:answer});
      if (!t.peers.some(pc => pc.connectionState === 'connected')) message('配对成功，请看 iPad 上的测试画面。');
      ui.codeInput.value = '';
      watchPair(t);
    });
  }
  ui.send.addEventListener('click', send);
  ui.codeInput.addEventListener('keydown', event => {
    if (event.key === 'Enter') { event.preventDefault(); send(); }
  });
  ui.stop.addEventListener('click', () => stop('本轮测试已停止。'));
  window.addEventListener('pagehide', () => stop('本轮测试已停止。'));
})();
