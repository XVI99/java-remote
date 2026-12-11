'use strict';
// Offline structural/model/renderer tests. This is NOT a browser or native UI test.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const htmlPath = path.join(__dirname, 'index.html');
const html = fs.readFileSync(htmlPath, 'utf8');
const scripts = [...html.matchAll(/<script id="([^"]+)">([\s\S]*?)<\/script>/g)];
let passed = 0;
function test(name, fn) { try { fn(); passed++; console.log(`PASS ${name}`); } catch (error) { console.error(`FAIL ${name}`); throw error; } }
const core = {};
vm.runInNewContext(scripts.find(x=>x[1]==='mock-model')[2] + '\nthis.api=MockConnection;', core);
const api = core.api;

test('all three inline scripts pass Node JavaScript syntax parsing',()=>{
  assert.equal(scripts.length,3);
  for(const [,id,code] of scripts) new vm.Script(code,{filename:id+'.js'});
});
test('self-contained local-only security boundary',()=>{
  assert.match(html,/connect-src 'none'/);
  assert.match(html,/media-src 'none'/);
  assert.doesNotMatch(html,/<(?:script|link|img|iframe|audio|video)\b[^>]*(?:src|href)\s*=/i);
  assert.doesNotMatch(html,/\b(?:fetch\s*\(|XMLHttpRequest|WebSocket\s*\(|EventSource\s*\(|getUserMedia\s*\(|RTCPeerConnection\s*\(|sendBeacon\s*\()/);
  assert.doesNotMatch(html,/\b(?:\d{1,3}\.){3}\d{1,3}\b/);
  assert.match(html,/LOCAL MOCK/);assert.match(html,/不是 Qt \/ iOS 已编译应用/);
});
test('fixtures separate pairing, readiness, offline and permission',()=>{
  const m=api.create();assert.equal(m.s.devices.length,4);
  assert.deepEqual(Array.from(m.s.devices,x=>x.status),['ready','offline','unpaired','permission']);
  assert.equal(m.s.devices[2].paired,false);assert.equal(m.s.devices[3].paired,true);
  assert.equal(m.s.hostEnabled,false);
});
test('fixture instances are isolated and resettable',()=>{
  const a=api.create(),b=api.create();a.s.devices[0].name='changed';
  assert.equal(b.s.devices[0].name,'书房工作站');assert.equal(api.fixtures[0].name,'书房工作站');
});
test('ready connection advances through exactly three local steps',()=>{
  const m=api.create(),token=m.open();assert.equal(m.s.phase,'connecting');
  m.advance(token);assert.equal(m.s.step,1);m.advance(token);assert.equal(m.s.phase,'connecting');
  m.advance(token);assert.equal(m.s.phase,'preview');assert.equal(m.s.dialog,'preview');
});
test('cancel invalidates stale local completion',()=>{
  const m=api.create(),token=m.open();m.advance(token);m.cancel();
  assert.equal(m.advance(token),false);assert.equal(m.s.phase,'idle');assert.equal(m.s.dialog,null);
});
test('rapid repeated connect cannot duplicate a connecting attempt',()=>{
  const m=api.create(),token=m.open();assert.equal(m.open(),false);assert.equal(m.s.token,token);
});
test('selecting another device invalidates prior attempt',()=>{
  const m=api.create(),token=m.open();assert.equal(m.choose('new'),true);
  assert.equal(m.advance(token),false);assert.equal(m.selected().id,'new');
  assert.equal(m.choose('unknown'),false);assert.equal(m.selected().id,'new');
});
test('unpaired flow requires explicit mock host approval',()=>{
  const m=api.create();m.choose('new');m.open();assert.equal(m.s.dialog,'pair');
  assert.equal(m.s.phase,'idle');assert.equal(m.selected().paired,false);
  m.pair();assert.equal(m.selected().paired,true);assert.equal(m.selected().status,'ready');
  assert.equal(m.s.dialog,null);assert.match(m.s.notice,/模拟配对/);assert.equal(m.pair(),false);
});
test('cancel pairing does not create trust',()=>{
  const m=api.create();m.choose('new');m.open();m.cancel();assert.equal(m.selected().paired,false);
});
test('offline device cannot jump into connection progress',()=>{
  const m=api.create();m.choose('mobile');m.open();assert.equal(m.s.dialog,'offline');
  assert.equal(m.s.phase,'idle');m.revive();assert.equal(m.selected().status,'ready');
  assert.equal(m.s.phase,'idle');assert.match(m.s.notice,/未执行网络检测/);
});
test('permission failure preserves pairing and requires an explicit grant before retry',()=>{
  const m=api.create();m.choose('edit');const t=m.open();m.advance(t);m.advance(t);
  assert.equal(m.s.phase,'error');assert.equal(m.s.dialog,'permission');assert.equal(m.selected().paired,true);
  assert.equal(m.retry(),false);m.s.permissionGranted=true;const retry=m.retry();
  assert.equal(m.s.phase,'connecting');assert.equal(m.advance(t),false);
  for(let i=0;i<3;i++)m.advance(retry);assert.equal(m.s.phase,'preview');
  m.cancel();assert.equal(m.s.permissionGranted,false);
});
test('scenario fixtures: empty, offline, permission, long Chinese',()=>{
  assert.equal(api.create('empty').s.devices.length,0);assert.equal(api.create('empty').open(),false);
  assert.ok(api.create('offline').s.devices.every(x=>x.status==='offline'));
  assert.equal(api.create('permission').selected().id,'edit');
  assert.ok(api.create('long').selected().name.length>20);
});
test('adding example is local, unique and initially unpaired',()=>{
  const m=api.create('empty');assert.equal(m.add(),true);assert.equal(m.s.devices.length,1);
  assert.equal(m.selected().paired,false);assert.equal(m.s.dialog,'pair');assert.equal(m.add(),false);
});

// Minimal harness objects exercise our functions and prescribed picker wiring.
// No layout engine, CSS rendering, DOM conformance or accessibility assertion is implied.
const listeners = new Map();
function element(id='') {return {id,dataset:{},style:{},attrs:{},innerHTML:'',textContent:'',offsetWidth:65,offsetLeft:0,
  addEventListener(event,fn){listeners.set(id+':'+event,fn);},
  toggleAttribute(name,on){if(on)this.attrs[name]='';else delete this.attrs[name];},
  setAttribute(name,value){this.attrs[name]=value;},removeAttribute(name){delete this.attrs[name];},
  focus(){},closest(){return null;}};}
const els = Object.fromEntries(['stage','direction-caption','announcement','theme','platform','scenario','reset'].map(id=>[id,element(id)]));
const buttons=[0,1,2].map((_,i)=>{const b=element('picker-'+i);b.offsetLeft=4+i*67;return b;});
const pill=element('picker'),highlight=element('highlight'),replay=element('replay');
pill.querySelector=selector=>selector==='.proto-picker-highlight'?highlight:replay;
pill.querySelectorAll=()=>buttons;
let timers=[],frameQueue=[];
const sandbox={console,URL,URLSearchParams,location:new URL('file:///F:/preview/index.html?v=2'),
  history:{replaceState(_a,_b,url){sandbox.location=new URL(url);}},
  document:{activeElement:null,documentElement:{dataset:{},removeAttribute(name){if(name==='data-theme')delete this.dataset.theme;}},
    getElementById:id=>els[id],querySelector:s=>s==='.proto-picker'?pill:null,querySelectorAll:()=>[],
    addEventListener(event,fn){const key='document:'+event;const prior=listeners.get(key)||[];listeners.set(key,[...prior,fn]);}},
  window:{addEventListener(event,fn){listeners.set('window:'+event,fn);}},
  requestAnimationFrame(fn){frameQueue.push(fn);},setTimeout(fn){timers.push(fn);return timers.length;},clearTimeout(id){timers[id-1]=null;}};
const context=vm.createContext(sandbox);
for(const [,id,code]of scripts)vm.runInContext(code,context,{filename:id+'.js'});
const run=code=>vm.runInContext(code,context);
function flushFrames(){while(frameQueue.length)frameQueue.shift()();}
function key(key,extras={}){for(const fn of listeners.get('document:keydown')||[])fn({key,target:{tagName:'BODY',isContentEditable:false},preventDefault(){},...extras});flushFrames();}
function click(action,id,extra={}){const button={dataset:{action,id,focus:action+'-'+(id||''),...extra},disabled:false,closest(){return null;}};listeners.get('stage:click')({target:{closest(){return button;}}});}
flushFrames();
test('picker URL param restores variant 2 and sets exactly one active item',()=>{
  assert.equal(run('current'),1);assert.equal(buttons.filter(b=>'data-active'in b.attrs).length,1);
  assert.equal(buttons[1].attrs['aria-current'],'true');assert.match(els.stage.innerHTML,/class="focused"/);
  assert.ok('data-ready'in pill.attrs);
});
test('picker numbers, arrows, replay, URL persistence and modifier guards',()=>{
  key('3');assert.equal(run('current'),2);assert.match(sandbox.location.search,/v=3/);
  assert.match(els.stage.innerHTML,/class="collection"/);key('ArrowRight');assert.equal(run('current'),0);
  key('ArrowLeft');assert.equal(run('current'),2);key('1',{ctrlKey:true});assert.equal(run('current'),2);
  key('1',{target:{tagName:'INPUT'}});assert.equal(run('current'),2);
  key('1',{target:{tagName:'TEXTAREA'}});assert.equal(run('current'),2);
  key('1',{target:{tagName:'SELECT'}});assert.equal(run('current'),2);
  key('1',{target:{tagName:'DIV',isContentEditable:true}});assert.equal(run('current'),2);
  run('model.s.query="changed"');key('R');assert.equal(run('model.s.query'),'');assert.equal(run('current'),2);
});
test('all three distinct renderers cover five scenarios and three platform intentions',()=>{
  for(const scenario of ['mixed','empty','offline','permission','long'])for(const platform of ['desktop','landscape','portrait'])for(let i=0;i<3;i++){
    const markup=run(`activeScenario=${JSON.stringify(scenario)};activePlatform=${JSON.stringify(platform)};fresh(${i})`);
    assert.match(markup,/本地设计预览|Web 预览/);assert.match(markup,/默认只看/);assert.doesNotMatch(markup,/undefined|null/);
    assert.match(markup,new RegExp(`class="${['workstation','focused','collection'][i]}"`));
    if(scenario==='empty')assert.match(markup,/添加示例设备/);
    if(platform==='desktop')assert.match(markup,/控制其他电脑/);
    else assert.doesNotMatch(markup,/data-action="role-host"/);
  }
});
test('UI click wiring handles selection, pairing, cancel and local completion',()=>{
  run('activeScenario="mixed";activePlatform="desktop";fresh(0)');
  click('select','new');assert.equal(run('model.selected().id'),'new');click('connect','new');
  assert.match(els.stage.innerHTML,/模拟主机批准/);click('approve-pair');
  assert.equal(run('model.selected().paired'),true);click('connect','studio');
  assert.match(els.stage.innerHTML,/正在模拟连接/);click('close');
  assert.equal(run('model.s.phase'),'idle');
  click('connect','studio');for(let i=0;i<3;i++){const timer=timers.findIndex(Boolean);const fn=timers[timer];timers[timer]=null;fn();}
  assert.equal(run('model.s.phase'),'preview');assert.match(els.stage.innerHTML,/未连接真实电脑/);
  click('close');assert.equal(run('model.s.phase'),'idle');
});
test('UI error/retry, offline recovery, filter and host role wiring',()=>{
  click('connect','edit');for(let i=0;i<2;i++){const timer=timers.findIndex(Boolean);const fn=timers[timer];timers[timer]=null;fn();}
  assert.match(els.stage.innerHTML,/MOCK_HOST_PERMISSION_REQUIRED/);assert.match(els.stage.innerHTML,/data-action="retry"[^>]*disabled/);
  listeners.get('stage:change')({target:{dataset:{field:'grant'},checked:true}});click('retry');assert.equal(run('model.s.phase'),'connecting');
  click('close');click('connect','mobile');assert.match(els.stage.innerHTML,/暂时离线/);click('revive');assert.equal(run('model.selected().status'),'ready');
  click('role-host');assert.match(els.stage.innerHTML,/本机被控设置/);click('host-toggle');assert.equal(run('model.s.hostEnabled'),true);
  assert.match(els.stage.innerHTML,/页面模拟待机/);click('role-control');assert.equal(run('model.s.role'),'control');
});
test('search selects matching workstation detail without interrupting Chinese composition',()=>{
  run('activeScenario="mixed";activePlatform="desktop";fresh(0)');
  listeners.get('stage:input')({target:{dataset:{field:'query'},value:'客厅'},isComposing:true});
  assert.equal(run('model.s.query'),'');
  listeners.get('stage:compositionend')({target:{dataset:{field:'query'},value:'客厅'},isComposing:false});
  assert.equal(run('model.selected().id'),'new');assert.equal(run('filteredDevices().length'),1);
  listeners.get('stage:input')({target:{dataset:{field:'query'},value:'不存在'},isComposing:false});
  assert.match(els.stage.innerHTML,/没有匹配的设备/);click('clear-search');assert.equal(run('model.s.query'),'');
  run('fresh(2)');click('filter',null,{value:'unpaired'});assert.equal(run('filteredDevices().length'),1);
  assert.equal(run('filteredDevices()[0].id'),'new');click('filter',null,{value:'paired'});assert.equal(run('filteredDevices().length'),3);
});
test('preview controls switch themes and cancel progress on tablet rotation',()=>{
  listeners.get('theme:change')({target:{value:'dark'}});assert.equal(sandbox.document.documentElement.dataset.theme,'dark');
  listeners.get('theme:change')({target:{value:'light'}});assert.equal(sandbox.document.documentElement.dataset.theme,'light');
  listeners.get('theme:change')({target:{value:'system'}});assert.equal(sandbox.document.documentElement.dataset.theme,undefined);
  run('fresh(0)');click('connect','studio');const oldToken=run('model.s.token');
  listeners.get('platform:change')({target:{value:'portrait'}});assert.equal(run('model.s.phase'),'idle');
  assert.equal(run('activePlatform'),'portrait');assert.equal(run(`model.advance(${oldToken})`),false);
  assert.match(els.stage.innerHTML,/data-orientation="portrait"/);assert.doesNotMatch(els.stage.innerHTML,/data-action="role-host"/);
});
test('escaping prevents fixture or query HTML injection',()=>{
  assert.equal(run('esc("<img onerror=1>\\\"&")'),'&lt;img onerror=1&gt;&quot;&amp;');
  const output=run('model.s.devices[0].name="<script>alert(1)</script>";model.choose("studio");renderProduct()');
  assert.doesNotMatch(output,/<script>/);assert.match(output,/&lt;script&gt;/);
});
test('product accessibility/motion/safe-area contracts present',()=>{
  for(const text of ['aria-modal="true"','role="dialog"','aria-live="polite"','aria-valuenow','prefers-reduced-motion','prefers-reduced-transparency','prefers-contrast','safe-area-inset-top','safe-area-inset-left','safe-area-inset-right','safe-area-inset-bottom','min-height:44px','data-orientation','inert'])assert.ok(html.includes(text),text);
  const productCSS=html.match(/<style id="product-styles">([\s\S]*?)<\/style>/)[1];
  assert.doesNotMatch(productCSS,/transition\s*:\s*all|backdrop-filter|will-change|@keyframes/);
  assert.match(productCSS,/@media\(hover:hover\) and \(pointer:fine\)/);
});
test('copied picker matches upstream snapshot markup, CSS and reference wiring verbatim',()=>{
  const pickerPath=path.resolve(__dirname,'../../tools/design-skills/emilkowalski-skills/skills/prototype/PICKER.md');
  const source=fs.readFileSync(pickerPath,'utf8');
  const expectedMarkup=source.match(/```html\n([\s\S]*?)```/)[1].trim().replace('Quiet','工作台').replace('Editorial','即刻').replace('Playful','设备集');
  assert.equal(html.match(/<nav class="proto-picker"[\s\S]*?<\/nav>/)[0].trim(),expectedMarkup);
  const expectedCSS=source.match(/```css\n([\s\S]*?)```/)[1].trim();
  assert.equal(html.match(/<style id="picker-styles">([\s\S]*?)<\/style>/)[1].trim(),expectedCSS);
  const expectedJS=source.match(/```js\n([\s\S]*?)```/)[1].trim();
  assert.equal(scripts.find(x=>x[1]==='picker-wiring')[2].trim(),expectedJS);
});
console.log(`\n${passed}/${passed} checks passed. Offline Node model/renderer/contract tests only.`);
console.log('NOT visually verified. No browser, Qt, iOS, streaming or real-device test was run.');
