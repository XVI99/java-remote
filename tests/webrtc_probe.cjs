'use strict';
// Fake browser primitives only. This checks both clicks without packets, a clipboard or a desktop.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = path.join(__dirname, '../src/main/resources/web');
const source = fs.readFileSync(path.join(dir,'webrtc-check.js'), 'utf8');
const html = fs.readFileSync(path.join(dir,'webrtc-check.html'), 'utf8');
assert.doesNotMatch(html, /<textarea|生成接收信息|进阶/);
const ids = ['stop','prepare','send','codeInput','codeCard','code','result','diagnostic','preview','testCard'];
const candidate = (id, remote, type = 'host', transport = 'udp', port = 54000) =>
  `candidate:${id} 1 ${transport} 1 ${remote} ${port} typ ${type}`;
const candidateLine = (value) => `a=${value}\r\n`;
const endMarker = 'a=end-of-candidates\r\n';
const sdp = (direction, candidateType = 'host', remote = '192.168.10.3') => [
  'v=0','o=- 1 1 IN IP4 127.0.0.1','s=-','t=0 0','m=video 9 UDP/TLS/RTP/SAVPF 102',
  'c=IN IP4 0.0.0.0','a='+direction,'a=rtpmap:102 H264/90000',
  'a='+candidate(1,remote,candidateType),''
].join('\r\n');

function hub({candidatePath, forwardAnswer = text => text} = {}) {
  const receiver = 'R'.repeat(32), sender = 'W'.repeat(32), code = '077285', calls = [];
  let offer, answer, report, joined = false;
  const pathStatus = candidatePath === undefined ? {} : {candidatePath};
  return {calls, async fetch(url, options) {
    assert.equal(url,'/api/webrtc-check');
    assert.equal(options.method,'POST');
    assert.equal(options.headers['X-Remote-Browser'],'1');
    assert.equal(options.mode,'same-origin');
    assert.equal(options.credentials,'omit');
    const body = JSON.parse(options.body);
    calls.push(body.op);
    const result = (status, value) => ({status,ok:status<400,json:async()=>value});
    switch (body.op) {
      case 'open':
        offer=body.sdp; assert.match(offer,/a=recvonly/); assert.doesNotMatch(offer,/203\.0\.113/);
        joined=false; report=undefined;
        return result(201,{code,key:receiver});
      case 'join':
        if (body.code !== code || !offer || joined) return result(404,{error:'短码无效'});
        joined=true; return result(200,{sdp:offer,key:sender});
      case 'answer':
        assert.equal(body.key,sender); assert.match(body.sdp,/a=sendonly/);
        answer=forwardAnswer(body.sdp);
        return result(200,{ok:true,...pathStatus});
      case 'poll':
        if (!offer) return result(410,{error:'已停止'});
        if(body.key===sender && body.stats) report=body.stats;
        return result(200,body.key===receiver ? {...(answer ? {sdp:answer,...pathStatus} : {pending:true}),sender:report} : {ok:true});
      case 'close':
        assert.ok([receiver,sender].includes(body.key)); offer=answer=null; return result(200,{ok:true});
      default: throw new Error('unexpected request');
    }
  }};
}

function setup({network = hub(), RTC = true, offer = sdp('recvonly'), answer = sdp('sendonly'),
  ice = 'connected', noFrames = false, onCandidate = () => {}} = {}) {
  const handlers = new Map(), widgets = {}, peers = [], timeouts = new Map(), intervals = new Map(), events = {};
  let seq = 0, drawn = 0, stopped = 0, requested = 0, now = 0, count = 0;
  for (const id of ids) widgets[id] = {value:'',disabled:false,textContent:'',hidden:true,
    addEventListener(type,fn) { handlers.set(id+'-'+type,fn); }};
  const screen = {fillRect() {}, fillText() { drawn++; }};
  const track = {kind:'video',stop() { stopped++; },requestFrame() { requested++; }};
  Object.assign(widgets.testCard,{getContext:()=>screen,captureStream:fps => {
    assert.equal(fps,0); assert.equal(widgets.testCard.hidden,false);
    return {getVideoTracks:()=>[track]};
  }});
  Object.assign(widgets.preview,{readyState:noFrames?0:3,videoWidth:noFrames?0:640,videoHeight:360,paused:true,currentTime:0,
    play() { this.paused=false; return Promise.resolve(); }, pause() { this.paused=true; },
    getVideoPlaybackQuality() { return {totalVideoFrames:count}; }});
  class Connection {
    constructor(options) {
      assert.equal(options.iceServers.length,0); peers.push(this); this.iceGatheringState='complete';
      this.iceConnectionState=ice; this.connectionState=ice==='checking'?'connecting':ice;
      this.candidates=[];
    }
    addTransceiver(kind,{direction}) {
      assert.equal(kind,'video'); assert.equal(direction,'recvonly');
      return {setCodecPreferences: codecs => assert.equal(codecs[0].mimeType,'video/H264')};
    }
    async createOffer() { return {type:'offer',sdp:offer}; }
    async createAnswer() { return {type:'answer',sdp:answer}; }
    async setLocalDescription(description) { this.localDescription=description; }
    async setRemoteDescription(description) {
      assert.doesNotMatch(description.sdp,/a=(candidate:|end-of-candidates)/);
      assert.equal((description.sdp.match(/^m=/gm)||[]).length,1);
      this.remoteDescription=description;
      if (description.type==='answer') this.ontrack?.({track:{kind:'video'}});
    }
    async addIceCandidate(init) {
      assert.ok(this.remoteDescription && !this.closed);
      if (init !== null) {
        assert.equal(init.sdpMLineIndex,0);
        assert.match(init.candidate,/^candidate:/);
      }
      this.candidates.push(init === null ? null : init.candidate);
      await onCandidate(init);
    }
    getTransceivers() { return [this.video ||= {direction:'recvonly',sender:{replaceTrack:t => assert.equal(t,track)}}]; }
    async getStats() {
      const sending=this.remoteDescription?.type==='offer';
      const media=sending ? {type:'outbound-rtp',framesEncoded:noFrames?0:8,packetsSent:noFrames?0:15} :
        {type:'inbound-rtp',framesDecoded:count,packetsReceived:count*2};
      return new Map([['x',{...media,kind:'video',codecId:'y',transportId:'transport'}],['y',{mimeType:'video/H264'}],
        ['transport',{type:'transport',dtlsState:ice==='connected'?'connected':'new'}]]);
    }
    close() { this.closed=true; }
  }
  vm.runInNewContext(source,{
    document:{getElementById:id=>widgets[id]},window:{addEventListener:(n,f)=>events[n]=f},
    RTCPeerConnection:RTC ? Connection : undefined,
    RTCRtpReceiver:{getCapabilities:()=>({codecs:[{mimeType:'video/H264'}]})},
    MediaStream:class {constructor(tracks) { assert.equal(tracks.length,1); }},performance:{now:()=>now},
    AbortController,fetch:network.fetch,
    setTimeout(fn,ms) { timeouts.set(++seq,[fn,ms]); return seq; },clearTimeout(id) { timeouts.delete(id); },
    setInterval(fn,ms) { intervals.set(++seq,[fn,ms]); return seq; },clearInterval(id) { intervals.delete(id); },
  });
  const turn = () => new Promise(resolve=>setImmediate(resolve));
  const fire=async delay => {
    const [id,[fn]]=[...timeouts].find(([, [,ms]])=>ms===delay);
    timeouts.delete(id); fn(); await turn();
  };
  return {widgets,peers,timeouts,intervals,events,
    click:async id=>{ handlers.get(id+'-click')(); await turn(); },
    poll:()=>fire(900), expirePlayback:()=>fire(20000),
    measure:async (frames,t)=>{count=frames; now=t; await fire(900);},
    drawn:()=>drawn,stopped:()=>stopped,requested:()=>requested};
}

function assertNoRawDiagnostics(client) {
  const {result,diagnostic} = client.widgets;
  assert.doesNotMatch(`${result.textContent}\n${diagnostic.textContent}`,
    /\bv=0\b|\ba=candidate\b|\bm=video\b|\bend-of-candidates\b|\btailnet_\w+\b|\b(?:\d{1,3}\.){3}\d{1,3}\b|\b[\w-]+\.local\b/);
}

(async () => {
  const network = hub();
  const viewer = setup({network,offer:sdp('recvonly')+'a=candidate:2 1 udp 1 203.0.113.25 55550 typ host\r\n'});
  const win = setup({network});
  await viewer.click('prepare');
  assert.equal(viewer.drawn(),0);
  assert.equal(viewer.widgets.code.textContent,'077285');
  assert.equal(viewer.widgets.codeCard.hidden,false);
  await win.click('send');
  assert.match(win.widgets.result.textContent,/先输入/);
  win.widgets.codeInput.value='111111';
  await win.click('send');
  assert.match(win.widgets.result.textContent,/短码无效/);
  assert.equal(win.widgets.send.disabled,false);
  win.widgets.codeInput.value=viewer.widgets.code.textContent;
  await win.click('send');
  assert.equal(win.peers[0].video.direction,'sendonly');
  assert.ok(win.drawn()>0 && win.requested()>0);
  await win.poll();
  await viewer.poll();
  assert.match(viewer.widgets.diagnostic.textContent,/Windows：ICE connected.*H264.*编码 8 帧 \/ 发出 15 包/);
  assert.equal(viewer.widgets.codeCard.hidden,true);
  assert.equal(viewer.peers[0].remoteDescription.type,'answer');
  for (const client of [viewer,win]) assert.deepEqual(client.peers[0].candidates,[candidate(1,'192.168.10.3')]);
  assert.match(viewer.widgets.diagnostic.textContent,/浏览器已接纳 1 \/ 1/);
  assert.doesNotMatch(viewer.widgets.diagnostic.textContent,/Windows 路径|核验/);
  assertNoRawDiagnostics(viewer);
  await viewer.measure(5,1000);
  assert.match(viewer.widgets.result.textContent,/正在收帧.*H264.*已解码 5 帧/);
  await viewer.measure(5,3600);
  assert.match(viewer.widgets.result.textContent,/观察方块/);
  viewer.events.pagehide();
  await win.poll();
  assert.ok(viewer.peers.every(p=>p.closed));
  assert.ok(win.peers.every(p=>p.closed));
  assert.equal(win.stopped(),1);
  assert.equal(viewer.stopped(),0);
  assert.equal(viewer.intervals.size+viewer.timeouts.size+win.intervals.size+win.timeouts.size,0);
  assert.deepEqual(network.calls,['open','join','join','answer','poll','poll','poll','poll','close','poll','close']);
  const blockedLink=hub(), blocked=setup({network:blockedLink,ice:'checking',noFrames:true});
  const publisher=setup({network:blockedLink});
  await blocked.click('prepare');
  publisher.widgets.codeInput.value=blocked.widgets.code.textContent;
  await publisher.click('send');
  await publisher.poll();
  await blocked.poll();
  await blocked.expirePlayback();
  assert.match(blocked.widgets.result.textContent,/未建立媒体连接.*诊断已保留/);
  assert.match(blocked.widgets.diagnostic.textContent,/iPad：ICE checking.*收到 0 包.*播放 0.0 秒/);
  assert.equal(blocked.widgets.preview.hidden,false);
  assert.equal(blocked.widgets.preview.srcObject,null);
  assert.equal(blocked.peers[0].closed,true);
  await publisher.poll();

  const numeric = '100.101.102.103', owned = 'windows-bound.local', opaque = 'unresolved-other.local';
  const otherHost = candidate(2,opaque);
  const tcpHost = candidate(3,'192.168.10.4','host','tcp',9)+' tcptype active';
  const windowsAnswer = sdp('sendonly','host',owned)+candidateLine(otherHost)+candidateLine(tcpHost)+endMarker;
  const verifiedLink = hub({candidatePath:'tailnet_verified',forwardAnswer: text => text.replace(owned,numeric)});
  const verified = setup({network:verifiedLink,ice:'new',noFrames:true,
    offer:sdp('recvonly','host','ipad-obscured.local')+endMarker,
    onCandidate(init) {
      if (init === null || init.candidate.includes(opaque)) throw new Error(`rejected ${init?.candidate}`);
    }});
  const windows = setup({network:verifiedLink,ice:'new',noFrames:true,answer:windowsAnswer,
    onCandidate(init) { throw new Error(`rejected ${init?.candidate}`); }});
  await verified.click('prepare');
  windows.widgets.codeInput.value=verified.widgets.code.textContent;
  await windows.click('send');
  // Rejected mDNS on the offer side still permits the answer. EOC is not needed on an empty checklist.
  assert.deepEqual(windows.peers[0].candidates,[candidate(1,'ipad-obscured.local')]);
  for(const [tick] of windows.intervals.values()) for(let i=0;i<301;i++) tick();
  await windows.poll();
  await verified.poll();
  assert.deepEqual(verified.peers[0].candidates,[candidate(1,numeric),otherHost,tcpHost,null]);
  const diagnostics=verified.widgets.diagnostic.textContent;
  assert.match(diagnostics,/Windows：ICE new \/ 媒体 new \/ DTLS new.*测试卡 302 次 \/ 编码 0 帧 \/ 发出 0 包/);
  assert.match(diagnostics,/iPad：ICE new \/ 媒体 new \/ DTLS new.*收到 0 包 \/ 解码 0 帧/);
  assert.match(diagnostics,/已转发经核验的私网 UDP 候选/);
  assert.match(diagnostics,/浏览器已接纳 2 \/ 3.*不代表 ICE 已选中/);
  await verified.expirePlayback();
  assert.match(verified.widgets.result.textContent,/未建立媒体连接.*本轮尝试.*已核验.*诊断已保留/);
  assert.equal(verified.widgets.diagnostic.textContent,diagnostics);
  assert.equal(verified.widgets.preview.hidden,false);
  assert.equal(verified.widgets.preview.srcObject,null);
  assertNoRawDiagnostics(verified);
  assertNoRawDiagnostics(windows);
  await windows.poll();

  // A numeric browser candidate alone is not a verification verdict. Absent and unknown flags remain generic.
  for (const path of ['tailnet_unverified',undefined,`arbitrary ${numeric}`]) {
    const link=hub({candidatePath:path});
    const ipad=setup({network:link,ice:'new',noFrames:true});
    const sender=setup({network:link,ice:'new',noFrames:true,answer:sdp('sendonly','host',numeric)});
    await ipad.click('prepare');
    sender.widgets.codeInput.value=ipad.widgets.code.textContent;
    await sender.click('send');
    await ipad.poll();
    assert.deepEqual(ipad.peers[0].candidates,[candidate(1,numeric)]);
    await ipad.expirePlayback();
    assert.match(ipad.widgets.result.textContent,/未建立媒体连接/);
    assert.match(ipad.widgets.diagnostic.textContent,/浏览器已接纳 1 \/ 1/);
    if (path==='tailnet_unverified') {
      assert.match(ipad.widgets.result.textContent,/未核验到.*无需反复重试/);
      assert.match(ipad.widgets.diagnostic.textContent,/未核验到.*使用浏览器原候选/);
    } else {
      assert.doesNotMatch(ipad.widgets.result.textContent,/核验/);
      assert.doesNotMatch(ipad.widgets.diagnostic.textContent,/Windows 路径/);
    }
    assertNoRawDiagnostics(ipad);
    await sender.poll();
  }

  // Stop while a candidate promise is pending; the old batch may not continue or clobber a new test.
  let resumeCandidate;
  const slowLink=hub();
  const slow=setup({network:slowLink,onCandidate:()=>new Promise(resolve=>{resumeCandidate=resolve;})});
  const slowSender=setup({network:slowLink,answer:windowsAnswer});
  await slow.click('prepare');
  slowSender.widgets.codeInput.value=slow.widgets.code.textContent;
  await slowSender.click('send');
  await slow.poll();
  const canceled=slow.peers[0];
  assert.deepEqual(canceled.candidates,[candidate(1,owned)]);
  await slow.click('stop');
  await slowSender.click('stop');
  await slow.click('prepare');
  resumeCandidate();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(canceled.closed,true);
  assert.deepEqual(canceled.candidates,[candidate(1,owned)]);
  assert.equal(slow.widgets.codeCard.hidden,false);
  assert.doesNotMatch(slow.widgets.diagnostic.textContent,/远端候选/);
  await slow.click('stop');

  for (const offer of [sdp('sendonly'),sdp('recvonly','relay'),sdp('recvonly','host','203.0.113.49'),
    sdp('recvonly')+'m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n']) {
    const mock = hub(), invalid = setup({network:mock,offer});
    await invalid.click('prepare');
    assert.equal(invalid.peers[0].closed,true);
    assert.equal(mock.calls.length,0);
  }
  const unavailable=setup({RTC:false});
  await unavailable.click('prepare');
  assert.match(unavailable.widgets.result.textContent,/未提供 WebRTC/);
  console.log('PASS mocked six-digit video handshake, no clipboard, private candidates and cleanup (no packets)');
})().catch(error=>{console.error(error);process.exitCode=1;});
