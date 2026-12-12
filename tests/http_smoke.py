"""Synthetic-only integration: starts --demo, never reads or controls the actual desktop."""
import base64, json, os, pathlib, shutil, socket, subprocess, time, urllib.request, urllib.error
ROOT=pathlib.Path(__file__).resolve().parents[1]
checks=[]
def check(ok,name):
    checks.append({'name':name,'passed':bool(ok)})
    if not ok:raise AssertionError(name)
with socket.socket() as s:s.bind(('127.0.0.1',0));port=s.getsockname()[1]
base=f'http://127.0.0.1:{port}'
token='SYNTHETIC_TEST_ONLY_NOT_A_REAL_SECRET_2026'
env=dict(os.environ,LOCALREMOTE_TOKEN=token)
java=shutil.which('java');assert java
app=os.environ.get('LOCALREMOTE_TEST_JAR')
launch=['-cp', str(pathlib.Path(app).resolve()), 'localremote.RemoteServer'] if app else ['-jar', str(ROOT/'build/legacy/java-remote.jar')]
log=ROOT/'build'/'http-smoke-stderr.log'
proc=None
baseline=None
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
try:
    with log.open('w',encoding='utf-8') as errors:
        proc=subprocess.Popen([java,'-Dfile.encoding=UTF-8',*launch,'--demo','--port',str(port)],env=env,stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=errors)
        def req(path,method='GET',body=None,auth=True,session=None,extra=None,raw=None):
            headers={}
            if auth:headers['Authorization']='Bearer '+token
            if session:headers['X-Session-Id']=session
            if body is not None or raw is not None:headers['Content-Type']='application/json'
            if extra:headers.update(extra)
            data=raw if raw is not None else json.dumps(body).encode() if body is not None else None
            r=urllib.request.Request(base+path,data=data,method=method,headers=headers)
            try:
                with opener.open(r,timeout=5) as response:return response.status,response.read(),{k.lower():v for k,v in response.headers.items()}
            except urllib.error.HTTPError as e:return e.code,e.read(),{k.lower():v for k,v in e.headers.items()}
        def await_frame(sid, after=-1):
            until=time.monotonic()+8
            while True:
                code,data,_=req(f'/api/frame?after={after}',session=sid)
                if code==200:return json.loads(data)
                if code!=202 or json.loads(data).get('pending') is not True or time.monotonic()>until:
                    raise AssertionError(f'first frame polling failed ({code})')
                time.sleep(.08)
        deadline=time.monotonic()+12
        while True:
            if proc.poll() is not None:raise RuntimeError('demo server exited')
            try:
                c,d,h=req('/',auth=False)
                if c==200:break
            except (ConnectionError,urllib.error.URLError):pass
            if time.monotonic()>deadline:raise TimeoutError('demo server readiness')
            time.sleep(.1)
        check(c==200 and b'app.js' in d,'packaged UI accessible before capture');check('content-security-policy' in h and h.get('cache-control')=='no-store','security headers')
        check(req('/api/connect','POST',{},auth=False)[0]==401,'unauthenticated connect cannot request capture')
        c,d,_=req('/api/connect','POST',{});info=json.loads(d)
        check(c==200 and info['width']==0 and info['height']==0 and info['captureMode']=='demo','viewer lease granted before the first frame')
        check(req('/webrtc-check.html',auth=False)[0]==404,'legacy mode does not expose the WebRTC probe')
        check(req('/native-video-check.html',auth=False)[0]==404 and
              req('/api/native-video-check','POST',{'op':'poll','key':'x'*32},auth=False,extra={'X-Remote-Browser':'1'})[0]==404,
              'loopback desktop demo cannot enable the native Tailnet probe')
        check(info.get('desktopVideoSupported') is False and
              req('/api/desktop-video','POST',{'op':'start','displayGeneration':1,'sdp':'dummy'},session=info['session'])[0]==404,
              'legacy and loopback desktop demo cannot start real native desktop media')
        check(req('/api/media/offer','POST',{},session=info['session'])[0]==404,'only the authenticated private desktop-video route may be used')
        session=info['session'];check(len(session)>=24,'session random identifier')
        frame=await_frame(session)
        generation=frame['displayGeneration']
        check(req('/api/status',auth=False)[0]==401,'no token denied')
        check(req('/api/status',session=session,extra={'Origin':'https://evil.invalid'})[0]==403,'cross-origin rejected')
        check(req('/api/status',session=session,extra={'Host':'evil.invalid'})[0]==403,'host rebinding rejected')
        check(req('/api/status',session='stale')[0]==410,'invalid session rejected')
        check(req('/api/connect','POST',{})[0]==409,'second controller cannot take over')
        c,d,_=req('/api/status',session=session);st=json.loads(d);check(c==200 and st['demo'] and st['captureHealthy'] and st['captureBackend']=='demo','synthetic source explicitly identified')
        check(isinstance(st.get('network'),dict) and st['network'].get('enabled') is False and st['network'].get('state')=='offline','default run starts no built-in networking')
        check(frame['full'] and frame['width']==640 and len(frame['tiles'])==6,'full tiled frame after cold start')
        check(all(base64.b64decode(t['png']).startswith(b'\x89PNG\r\n\x1a\n') for t in frame['tiles']),'all synthetic tiles PNG')
        c,d,_=req('/api/frame?after='+str(frame['version']),session=session);check(c==200 and json.loads(d)['tiles']==[],'unchanged frame has no image payload')
        # Move only the synthetic test marker, with one request and one frame poll per slot.
        version=frame['version']; rendered=0; bench=time.monotonic()
        for step in range(16):
            code,_,_=req('/api/input','POST',{'type':'move','x':40+step*32,'y':150,'displayGeneration':generation},session=session)
            if code!=200:raise AssertionError('synthetic marker command rejected')
            time.sleep(.13)
            code,update,_=req('/api/frame?after='+str(version),session=session)
            if code!=200:raise AssertionError('synthetic marker frame unavailable')
            update=json.loads(update)
            if update['tiles']:rendered+=1
            version=update['version']
        c,d,_=req('/api/status',session=session);timing=json.loads(d)['timing']
        check(c==200 and 0<timing['captureMilliHz'] and 0<timing['updateMilliHz'] and rendered>=4,'synthetic motion reports real capture and update rates')
        check(all(0<timing[k]['samples']<=120 and 0<=timing[k]['p50']<=timing[k]['p95'] for k in ('captureUs','pngUs','inputAckUs')),'bounded capture, PNG, and execution ACK percentiles')
        check(req('/api/privacy','POST',{'enabled':True},auth=False)[0]==401,'privacy requires an authenticated session')
        privacy=json.loads(d)['privacy']
        check(privacy.get('livePermission',False) is False
              and {k:privacy[k] for k in ('allowed','state','reason','revision')}=={'allowed':False,'state':'off','reason':'off','revision':0}
              and req('/api/privacy','POST',{'enabled':True},session=session)[0]==404,
              'synthetic and legacy clients cannot request a Windows privacy cover')
        baseline={'kind':'synthetic marker over loopback; not desktop performance',
                  'updatedReplies':rendered,'durationMs':round((time.monotonic()-bench)*1000),'hostTiming':timing}
        c,d,_=req('/api/status',session=session);layout=json.loads(d)
        check(c==200 and layout['displaySelection'] and layout['displayId']=='demo-main' and layout['displayGeneration']==generation,
              'initial display catalog matches the first frame')
        left=next(d for d in layout['displays'] if d['id']=='demo-left')
        check(left['x']==-640 and left['dpiX']==144 and not left['primary'],'negative left origin and mixed DPI advertised')
        choose=lambda i,g: {'id':i,'displayGeneration':g}
        check(req('/api/display','POST',choose('demo-main',generation),session=session)[0]==200,'same source is a no-op')
        check(req('/api/display','POST',choose('missing',generation),session=session)[0]==400,'unknown source rejected')
        check(req('/api/display','POST',choose('demo-left',generation),session=session,extra={'Origin':'https://evil.invalid'})[0]==403,'display selection is same origin only')
        check(req('/api/display','POST',choose('demo-left',generation),session='stale')[0]==410,'display selection needs the live lease')
        check(req('/api/display','POST',choose('demo-left',generation),session=session)[0]==202,'switch accepted asynchronously')
        check(req('/api/input','POST',{'type':'move','x':1,'y':1,'displayGeneration':generation},session=session)[0]==412,'old input blocked during switch')
        switched=await_frame(session,version)
        check(switched['full'] and switched['displayGeneration']>generation and switched['width']==frame['width'],
              'same-size second monitor still requires a new full generation')
        check(req('/api/input','POST',{'type':'move','x':1,'y':1,'displayGeneration':generation},session=session)[0]==412,'old input rejected after fresh frame')
        check(req('/api/display','POST',choose('demo-main',generation),session=session)[0]==412,'stale display selection rejected')
        generation=switched['displayGeneration']
        check(req('/api/input','POST',{'type':'move','x':1,'y':1},session=session)[0]==412,'input generation is mandatory')
        for event in [{'type':'move','x':10,'y':10},{'type':'button','button':1,'down':True},{'type':'button','button':1,'down':False},{'type':'key','code':'KeyA','down':True},{'type':'key','code':'KeyA','down':False},{'type':'wheel','amount':12},{'type':'text','text':'测试文字'}]:
            check(req('/api/input','POST',dict(event,displayGeneration=generation),session=session)[0]==200,'synthetic input '+event['type'])
        check(req('/api/release','POST',{},session=session)[0]==200,'release JSON compatible')
        for event in [{'type':'move','x':-1,'y':0},{'type':'wheel','amount':13},{'type':'button','button':99,'down':True},{'type':'key','code':'NotAKey','down':True}]:
            check(req('/api/input','POST',dict(event,displayGeneration=generation),session=session)[0]==400,'invalid input rejected '+event['type'])
        check(req('/api/input','POST',raw=b'{"type":"move","x":1,"x":2,"y":3}',session=session)[0]==400,'duplicate JSON keys denied')
        check(req('/api/input','POST',raw=b' '*32769,session=session)[0]==400,'oversized body bounded')
        check(req('/api/status','POST',{},session=session)[0]==405,'wrong method rejected')
        check(req('/api/frame?after=1&extra=2',session=session)[0]==400,'strict frame cursor')
        check(req('/api/disconnect','POST',{},session=session)[0]==200,'disconnect JSON compatible')
        check(req('/api/input','POST',{'type':'key','code':'KeyA','down':True},session=session)[0]==410,'old session cannot inject after disconnect')
        c,d,_=req('/api/connect','POST',{});check(c==200,'new controller after disconnect');second=json.loads(d)['session'];check(second!=session,'new session identity')
        time.sleep(13.3)
        check(req('/api/status',session=second)[0]==410,'idle lease expires without client cleanup')
        check(req('/api/connect','POST',{})[0]==200,'reconnect after expired lease')
finally:
    if proc is not None and proc.poll() is None:
        # Only this known test process and its own descendants; never broad java.exe termination.
        if os.name=='nt':subprocess.run(['taskkill','/PID',str(proc.pid),'/T','/F'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,check=True)
        else:proc.terminate()
        proc.wait(timeout=10)
    result={'passed':all(x['passed'] for x in checks),'mode':'synthetic-only; no desktop capture or input','checks':checks,'baseline':baseline}
    (ROOT/'build/http-smoke-result.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
print('PASS',len(checks),'HTTP checks; temporary demo process tree stopped')
if baseline is not None:print('BASELINE',json.dumps(baseline,separators=(',',':')))
