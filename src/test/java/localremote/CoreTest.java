package localremote;

import java.awt.event.KeyEvent;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Safe tests only: no real CaptureWorker process, Robot, screenshot or clipboard. */
public final class CoreTest {
    private static int checks;
    static void check(boolean value,String name){checks++;if(!value)throw new AssertionError(name);}
    static void reject(Runnable r,String name){try{r.run();throw new AssertionError(name);}catch(IllegalArgumentException expected){checks++;}}
    static void await(java.util.function.BooleanSupplier condition,long timeoutMs,String name)throws Exception{
        long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while(System.nanoTime()<until){if(condition.getAsBoolean()){checks++;return;}Thread.sleep(40);}throw new AssertionError("timeout: "+name);
    }
    private static void recoveryQueueRegression()throws Exception{
        // Construct only in-memory protocol state; null Process is never invoked.
        Class<?> cls=Class.forName("localremote.WorkerBridge$Connection");var ctor=cls.getDeclaredConstructor(Process.class);ctor.setAccessible(true);Object c=ctor.newInstance(new Object[]{null});
        var enqueue=cls.getDeclaredMethod("enqueue",WorkerBridge.Command.class,Integer.class,Integer.class);enqueue.setAccessible(true);
        check((boolean)enqueue.invoke(c,WorkerBridge.key(KeyEvent.VK_CONTROL,false),null,null),"queue recovery UP");
        var recovering=cls.getDeclaredField("recovering");recovering.setAccessible(true);recovering.setBoolean(c,true);
        var connection=WorkerBridge.class.getDeclaredField("connection");connection.setAccessible(true);
        var queue=cls.getDeclaredField("queue");queue.setAccessible(true);
        WorkerBridge bridge=new WorkerBridge(8,true);connection.set(bridge,c);bridge.release();
        check(((java.util.Queue<?>)queue.get(c)).size()==2,"release must not erase recovery barrier");
        connection.set(bridge,null);bridge.close();
        var macro=cls.getDeclaredMethod("enqueue",WorkerBridge.Command.class,Integer.class,Integer.class,boolean.class);macro.setAccessible(true);
        check((boolean)macro.invoke(c,WorkerBridge.text("synthetic"),null,null,true),"queue text macro metadata");
        var pending=cls.getDeclaredField("pendingDowns");pending.setAccessible(true);check(((Map<?,?>)pending.get(c)).size()==1,"unacknowledged macro retained as risk");
    }
    private static DisplayCatalog catalogRoundTrip(DisplayCatalog value)throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){value.write(out);}
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))){
            if(in.readUnsignedByte()!=WorkerBridge.DISPLAY_CATALOG)throw new AssertionError("catalog opcode");
            DisplayCatalog decoded=DisplayCatalog.read(in);
            if(in.read()!=-1)throw new AssertionError("catalog framing");
            return decoded;
        }
    }
    private static void displayCatalogRegression()throws Exception{
        var primary=new DisplayCatalog.Source("display-1",0,0,2560,1440,120,120,true,
                new DisplayCatalog.CaptureIdentity(0x10021,"\\\\.\\DISPLAY1"));
        var left=new DisplayCatalog.Source("display-2",-2560,0,2560,1600,144,144,false,
                new DisplayCatalog.CaptureIdentity(0x10035,"\\\\.\\DISPLAY2"));
        var selected=new DisplayCatalog(2,9,left.id(),List.of(primary,left));
        check(catalogRoundTrip(selected).equals(selected),"mixed DPI and left-origin catalog framing with exact local identity");
        check(!left.json().containsValue(left.captureIdentity().device())&&!left.json().containsValue(left.captureIdentity().handle()),
                "browser display JSON does not expose Win32 identity");
        var unavailable=new DisplayCatalog(3,0,"",List.of());
        check(catalogRoundTrip(unavailable).equals(unavailable),"unavailable display has no active ID");
        for(var bad:List.of(new DisplayCatalog(1,0,left.id(),List.of(left)),
                new DisplayCatalog(1,0,primary.id(),List.of(primary,primary)),
                new DisplayCatalog(1,0,"missing",List.of(primary)),
                new DisplayCatalog(1,0,primary.id(),List.of(primary,new DisplayCatalog.Source("bad",1,2,3,4,0,96,false))))) {
            try{catalogRoundTrip(bad);throw new AssertionError("accepted invalid display metadata");}
            catch(IOException expected){checks++;}
        }
        var p=new NativeDisplays.Display(primary.id(),"main",1,0,0,2560,1440,120,120,true);
        var s=new NativeDisplays.Display(left.id(),"left",2,-2560,0,2560,1600,144,144,false);
        check(NativeDisplays.canonical(List.of(s,p)).equals(List.of(p,s)),"stable primary-first native layout");
        check(s.desktopPoint(2559,1599).equals(new java.awt.Point(-1,1599)),"negative monitor coordinates use physical pixels");
        try{s.desktopPoint(2560,1599);throw new AssertionError("sibling-screen input escaped bounds");}
        catch(IOException expected){checks++;}
    }

    private static void desktopCanvasRegression() throws Exception {
        var main = new NativeDisplays.Display("main", "main", 1, 0, 0, 80, 60, 96, 96, true);
        var left = new NativeDisplays.Display("left", "left", 2, -40, -20, 40, 50, 144, 144, false);
        var canvas = DesktopCanvas.of(List.of(main, left));
        var viewport = canvas.viewport();
        check(viewport.bounds().equals(new java.awt.Rectangle(-40, -20, 120, 80)), "canvas preserves negative origins");
        check(canvas.displayAt(viewport.desktopPoint(39, 20)) == left, "canvas input ends on the left output");
        check(canvas.displayAt(viewport.desktopPoint(40, 20)) == main, "canvas input crosses the exact seam");
        check(canvas.displayAt(viewport.desktopPoint(40, 0)) == null, "canvas gap has no click target");
        var a = new java.awt.image.BufferedImage(80, 60, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var b = new java.awt.image.BufferedImage(40, 50, java.awt.image.BufferedImage.TYPE_INT_RGB);
        a.setRGB(0, 0, 0xff6de400);
        b.setRGB(39, 20, 0xff0078ff);
        var frame = canvas.compose(Map.of(main.id(), a, left.id(), b));
        check(frame.getRGB(39, 20) == 0xff0078ff && frame.getRGB(40, 20) == 0xff6de400 &&
                frame.getRGB(40, 0) == 0xff000000, "composed pixels share the pointer geometry");
        try {
            canvas.compose(Map.of(main.id(), a));
            throw new AssertionError("published an incomplete desktop canvas");
        } catch (IOException expected) { checks++; }
        check(DesktopCanvas.of(List.of(main, main)) == null, "overlapping outputs cannot share the canvas");
        var far = new NativeDisplays.Display("far", "far", 3, 131072, 0, 32, 32, 96, 96, false);
        check(DesktopCanvas.of(List.of(main, far)) == null, "unbounded desktop layouts are excluded");
    }
    private static void syntheticSignalingRegression(){
        var time=new java.util.concurrent.atomic.AtomicLong();
        var relay=new WebRtcCheck(time::get);
        String sdp="v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 102\r\na=recvonly\r\n"
                +"a=candidate:1 1 udp 1 100.80.0.7 54000 typ host\r\n";
        Map<String,Object> open=Map.of("op","open","sdp",sdp);
        var first=relay.route(open);
        check(first.status()==201&&((String)first.body().get("code")).matches("[0-9]{6}"),"synthetic pairing issues six digits");
        for(int i=0;i<3;i++)check(relay.route(open).status()==201,"bounded independent test room");
        check(relay.route(open).status()==429,"bound retained probe SDP rooms");
        var join=Map.of("op","join","code",first.body().get("code"));
        check(relay.route(join).status()==200,"claim a short code");
        for(int i=0;i<8;i++)check(relay.route(join).status()==404,"used short code cannot be claimed again");
        check(relay.route(join).status()==429,"wrong codes trigger a bounded throttle");
        time.set(TimeUnit.SECONDS.toNanos(31));
        check(relay.route(join).status()==404,"throttle expires but code stays consumed");
        time.set(TimeUnit.SECONDS.toNanos(181));
        check(relay.route(Map.of("op","poll","key",first.body().get("key"))).status()==410,"signaling secrets expire");
        check(relay.route(open).status()==201,"expired rooms free bounded capacity");
        relay.close();
        check(relay.route(open).status()==410,"service stop clears and seals signaling");
    }
    private static void loginProfileRegression()throws Exception{
        String phone="00000000000";
        String fixture="Synthetic-only password 中文";
        Path dir=Files.createTempDirectory("java-remote-login-test-");
        Path file=dir.resolve("profile.properties");
        char[] password=fixture.toCharArray(), newPassword="Changed synthetic password 中文".toCharArray();
        try{
            reject(()->LoginProfile.create(phone,phone.toCharArray()),"phone is not the password");
            LoginProfile configured=LoginProfile.create(phone,password);
            configured.save(file);
            check(!Files.readString(file).contains(fixture),"profile saves a verifier, not the password");
            LoginProfile restored=LoginProfile.load(file);
            check(restored.matches(phone,password),"restored account accepts both credentials");
            check(!restored.matches("11111111111",password),"matching password does not bypass phone");
            check(restored.pairingBinding().equals(configured.pairingBinding()),"profile restart preserves browser grants");
            reject(()->restored.withNewPassword("incorrect password".toCharArray(),newPassword),"change requires current password");
            reject(()->restored.withNewPassword(password,password),"no-op change keeps current pairing");
            restored.withNewPassword(password,newPassword).save(file);
            LoginProfile changed=LoginProfile.load(file);
            check(changed.matches(phone,newPassword)&&!changed.matches(phone,password),"password change replaces saved verifier");
            check(!changed.pairingBinding().equals(restored.pairingBinding()),"password change revokes browser grants");
        }finally{Arrays.fill(password,'\0');Arrays.fill(newPassword,'\0');Files.deleteIfExists(file);Files.deleteIfExists(dir);}
    }
    private static void workerTimingRegression()throws Exception{
        WorkerTimings timing=new WorkerTimings();
        long start=1_000_000_000L, now=start;
        for(int i=0;i<130;i++){
            now=start+i*40_000_000L;
            timing.loop(now,10+i,200+i,(i%2)==0?1:0);
        }
        timing.ack(now,now-1_200_000L);
        Map<String,Object> snapshot=timing.snapshot(now);
        Map<?,?> capture=(Map<?,?>)snapshot.get("captureUs");
        check(capture.equals(Map.of("samples",120,"p50",79,"p95",133)),"timing ring and percentiles");
        check(snapshot.get("captureMilliHz").equals(25_000L),"capture rate uses elapsed time");
        check(snapshot.get("updateMilliHz").equals(12_395L),"idle loops do not count as updates");
        check(snapshot.get("inputAckUs").equals(Map.of("samples",1,"p50",1200,"p95",1200)),"ACK samples record duration only");
        check(timing.snapshot(now+6_000_000_000L).get("captureUs").equals(Map.of("samples",0)),"old measurements expire");
        try{timing.loop(now,0,0,2);throw new AssertionError("invalid timing flag");}
        catch(java.io.IOException expected){checks++;}
    }
    public static void main(String[] args)throws Exception{
        check(Json.object("{\"type\":\"text\",\"text\":\"中文\\n\\\"\\\\\",\"n\":-12,\"ok\":true}").get("text").equals("中文\n\"\\"),"JSON unicode escape");
        check(Json.parse(Json.stringify(Map.of("x",List.of(1,2),"s","a\tb"))) instanceof Map,"JSON roundtrip");
        for(String bad:List.of("{\"a\":1,\"a\":2}","{\"a\":1.2}","{\"a\":01}","{\"a\":true}x","[1,]","\"bad\nstring\"","{\"a\":null,\"a\":2}"))reject(()->Json.parse(bad),"strict JSON");
        check(RemoteServer.after("after=-1")==-1,"full request");reject(()->RemoteServer.after("after=1&x=2"),"query strict");
        try{RemoteServer.validateBind("0.0.0.0");throw new AssertionError("public listener");}catch(IllegalArgumentException expected){checks++;}
        check(CaptureWorker.validDimensions(3840,2160),"4K bounds");check(!CaptureWorker.validDimensions(10000,10000),"huge screen rejected");
        if(System.getProperty("os.name").startsWith("Windows")){
            check(WindowsScreenCapture.syntheticPixelCheck(),"native screen format preserves synthetic pixel colors and row order");
        }
        check(DxgiDesktopCapture.syntheticPixelCheck(),"DXGI row and cursor conversion on memory fixtures");
        int[] a={1,2,3,4,5,6};int[] b=a.clone();check(!CaptureWorker.changedTile(a,b,3,0,0,3,2),"unchanged tile");b[5]=7;
        check(CaptureWorker.changedTile(a,b,3,2,1,1,1),"exact last pixel");check(!CaptureWorker.changedTile(a,b,3,0,0,2,1),"unrelated tile");check(CaptureWorker.changedTile(null,b,3,0,0,1,1),"first tile");reject(()->CaptureWorker.changedTile(a,b,3,3,0,1,1),"bounds");
        WorkerBridge.FrameState state=new WorkerBridge.FrameState();state.publish(2,1,List.of(new WorkerBridge.Tile(0,0,2,1,"a")),true);
        check((boolean)state.snapshot(-1).get("full"),"initial full");long v=((Number)state.snapshot(-1).get("version")).longValue();
        check(((List<?>)state.snapshot(v).get("tiles")).isEmpty(),"unchanged no payload");state.publish(2,1,List.of(new WorkerBridge.Tile(0,0,2,1,"b")),false);
        check(!(boolean)state.snapshot(v).get("full"),"previous delta");
        state.publish(2,1,List.of(new WorkerBridge.Tile(0,0,2,1,"c")),false);
        Map<String,Object> stitched=state.snapshot(v);
        check(!(boolean)stitched.get("full")&&((List<?>)stitched.get("tiles")).equals(List.of(Map.of("x",0,"y",0,"w",2,"h",1,"png","c"))),"combine multiple missed updates into latest changed tiles");
        check((boolean)state.snapshot(-1).get("full"),"lost baseline full");state.invalidate();check(!state.ready(),"error invalidates");
        recoveryQueueRegression();
        displayCatalogRegression();
        desktopCanvasRegression();
        syntheticSignalingRegression();
        loginProfileRegression();
        workerTimingRegression();
        try(WorkerBridge bridge=new WorkerBridge(8,true)){
            bridge.start();Thread.sleep(650); // Allow at least one idle supervisor turn.
            check(bridge.status().get("workerProgressAgeMs").equals(-1L)&&bridge.frame(-1)==null,
                    "idle service does not start a worker");
            bridge.requestCapture(true);
            await(bridge::healthy,10000,"synthetic frame on demand");check(bridge.width()==640&&bridge.height()==360,"demo dimensions");
            long oldGeneration=bridge.displayGeneration();
            check(bridge.buttonInput(oldGeneration,1,true),"hold synthetic button before display switch");
            check(bridge.selectDisplay("demo-left",oldGeneration,()->{})==WorkerBridge.DisplayChange.ACCEPTED,"switch selected output");
            check(!bridge.submit(oldGeneration,WorkerBridge.move(1,1)),"worker bridge refuses old-generation input immediately");
            await(()->bridge.healthy()&&bridge.displayGeneration()>oldGeneration,5000,"switch waits for new catalog and full frame");
            check(bridge.displayStatus(true).get("displayId").equals("demo-left")
                    &&Boolean.TRUE.equals(bridge.frame(1,oldGeneration).get("full")),"same-size output resets base");
            var remoteButtons=WorkerBridge.class.getDeclaredField("heldButtons");remoteButtons.setAccessible(true);
            await(()->{synchronized(bridge){try{return ((Set<?>)remoteButtons.get(bridge)).isEmpty();}
                catch(IllegalAccessException e){throw new AssertionError(e);}}},3000,"display switch releases old pressed buttons");
            long selectedGeneration=bridge.displayGeneration();
            check(bridge.keyInput(KeyEvent.VK_CONTROL,true),"enqueue demo down");Thread.sleep(100);
            bridge.crashForTest();await(()->!bridge.healthy(),3000,"detect killed worker");await(bridge::healthy,12000,"worker automatic recovery");
            check(((Number)bridge.status().get("restarts")).longValue()>=1,"restart counted");
            check(bridge.displayGeneration()>selectedGeneration&&bridge.displayStatus(true).get("displayId").equals("demo-main"),
                    "restart selects primary without recycling generation");
            check(bridge.buttonInput(1,true),"demo button down");bridge.release();Thread.sleep(150);
            long previous=((Number)bridge.frame(-1).get("version")).longValue();bridge.crashForTest();await(()->!bridge.healthy(),3000,"second kill");await(bridge::healthy,12000,"second recovery");
            check(((Number)bridge.frame(-1).get("version")).longValue()>previous,"versions monotonic across restarts");
            long activeVersion=((Number)bridge.frame(-1).get("version")).longValue();
            Object restarts=bridge.status().get("restarts");
            check(bridge.buttonInput(1,true),"hold simulated button before disconnect");
            bridge.requestCapture(false);
            check(bridge.frame(-1)==null&&!bridge.submit(WorkerBridge.move(50,50)),"idle invalidates frames and refuses input");
            bridge.requestCapture(true); // Reconnect while the previous worker is still draining.
            await(bridge::healthy,10000,"rapid reconnect starts a new worker");
            Map<String,Object> reconnected=bridge.frame(-1);
            check(Boolean.TRUE.equals(reconnected.get("full"))&&(long)reconnected.get("version")>activeVersion,
                    "new lease receives a fresh full frame, not the last active frame");
            bridge.requestCapture(false);
            await(()->bridge.status().get("workerProgressAgeMs").equals(-1L),5000,"idle worker exits after releasing input");
            check(restarts.equals(bridge.status().get("restarts")),"normal reconnect is not a worker fault");
            bridge.requestCapture(true);
            await(bridge::healthy,10000,"fresh session after fully idle");
            var buttonsField=WorkerBridge.class.getDeclaredField("heldButtons");buttonsField.setAccessible(true);
            Set<?> trackedButtons=(Set<?>)buttonsField.get(bridge);
            check(bridge.buttonInput(1,true),"simulate unreleased button before fault");
            bridge.crashForTest();bridge.requestCapture(false);
            await(()->{synchronized(bridge){return trackedButtons.isEmpty()&&bridge.status().get("workerProgressAgeMs").equals(-1L);}},
                    10000,"faulted session releases held input without retaining an idle worker");
            check(bridge.frame(-1)==null,"release-only worker publishes no available frame");
        }
        System.out.println("PASS "+checks+" checks (synthetic only; no real desktop captured or controlled)");
    }
}
