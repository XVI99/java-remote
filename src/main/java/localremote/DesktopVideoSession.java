package localremote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One authenticated, generation-bound video track. Native IO never holds the HTTP/session monitor. */
final class DesktopVideoSession implements AutoCloseable {
    record Result(int status, Map<String,Object> body) { }
    @FunctionalInterface interface Launcher {
        Process start(String bind, String peer, DisplayCatalog.Source source, DesktopVideoProfile profile) throws IOException;
    }
    private record Format(int width, int height, int fps, int bitrate) { }
    private static final int MAX_FRAME_COUNT=500_000;
    private static final long MAX_SAFE_COUNTER=9_007_199_254_740_991L;
    private static final long POLL_LEASE=TimeUnit.SECONDS.toNanos(5), FIRST_FRAME=TimeUnit.SECONDS.toNanos(32),
            INPUT_VIEW_LEASE=TimeUnit.MILLISECONDS.toNanos(2200), RECOVERY_WINDOW=TimeUnit.SECONDS.toNanos(8),
            SENDER_QUIET=TimeUnit.SECONDS.toNanos(5), LIFETIME=TimeUnit.MINUTES.toNanos(45),
            KEEP_RESULT=TimeUnit.SECONDS.toNanos(45), CONFIG_TIMEOUT=TimeUnit.SECONDS.toNanos(5),
            CONFIG_COOLDOWN=TimeUnit.SECONDS.toNanos(5), KEYFRAME_INTERVAL=TimeUnit.SECONDS.toNanos(1);
    private static final Set<String> STATES=Set.of("connecting","connected","disconnected");
    private static final Set<String> ENDS=Set.of("ok","stopped","ice_timeout","invalid_offer","capture_failed",
            "display_changed","encode_failed","internal_error","unsupported_preset","send_budget_exceeded");
    private static final SecureRandom RANDOM=new SecureRandom();

    private final String bind;
    private final LongSupplier nanoTime;
    private final Launcher launcher;
    private final Map<String,Object> limits;
    private final ExecutorService task=Executors.newSingleThreadExecutor(WorkerBridge.daemon("desktop-video-reader"));
    private final ThreadPoolExecutor commands=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(4),
            WorkerBridge.daemon("desktop-video-control"),new ThreadPoolExecutor.AbortPolicy());
    private Attempt attempt;
    private boolean closed;

    static DesktopVideoSession bundled(InetAddress address) {
        var bundle=NativeMediaBundle.available(address,"rtc-desktop.exe");
        if(bundle==null)return null;
        var capabilities=bundle.desktopCapabilities();
        if(capabilities==null)return null;
        var limits=new LinkedHashMap<String,Object>(DesktopVideoProfile.LIMITS);
        limits.put("physicalMaxFps",capabilities.get("physicalMaxFps"));
        limits.put("maxH264Level",capabilities.get("maxH264Level"));
        limits.put("highFpsHardwareVerified",Boolean.TRUE.equals(capabilities.get("highFpsHardwareVerified")));
        limits.put("hardwareTrial",true);
        limits.put("rtpBudgetPercent",110);
        limits.put("defaultPhysicalEngine","software-mf");
        if(capabilities.get("encoder") instanceof String encoder&&encoder.matches("[A-Za-z0-9 ._/-]{1,64}"))limits.put("encoder",encoder);
        return new DesktopVideoSession(address.getHostAddress(),System::nanoTime,(bind,peer,source,profile)->{
            var identity=source.captureIdentity();
            return bundle.start("--bind",bind,"--peer",peer,"--monitor",Long.toUnsignedString(identity.handle()),
                    "--device",identity.device(),"--x",Integer.toString(source.x()),"--y",Integer.toString(source.y()),
                    "--width",Integer.toString(source.width()),"--height",Integer.toString(source.height()),
                    "--fps",Integer.toString(profile.fps()),"--bitrate",Integer.toString(profile.bitrate()),"--protocol","2");
        },limits);
    }
    DesktopVideoSession(String bind,LongSupplier nanoTime,Launcher launcher){
        this(bind,nanoTime,launcher,DesktopVideoProfile.LIMITS);
    }
    private DesktopVideoSession(String bind,LongSupplier nanoTime,Launcher launcher,Map<String,Object> limits){
        this.bind=bind;this.nanoTime=nanoTime;this.launcher=launcher;this.limits=Map.copyOf(limits);
    }
    Map<String,Object> limits(){return limits;}
    boolean allows(InetAddress address){return NativeVideoSdp.tailnet(address)&&!bind.equals(address.getHostAddress());}
    Result start(InetAddress address,long generation,DisplayCatalog.Source source,String sdp){
        return start(address,generation,source,sdp,DesktopVideoProfile.DEFAULT);
    }
    synchronized Result start(InetAddress address,long generation,DisplayCatalog.Source source,String sdp,DesktopVideoProfile profile){
        long now=nanoTime.getAsLong();tick(now);
        if(closed||!allows(address))return error(404,"desktop_video_unavailable");
        if(source==null||!source.valid()||source.captureIdentity()==null||generation<1)return error(412,"desktop_source_changed");
        if(attempt!=null&&(!attempt.done||!attempt.reaped))return error(409,"desktop_video_busy");
        String peer=address.getHostAddress(),offer=NativeVideoSdp.offer(sdp,peer);
        byte[] secret=new byte[24];RANDOM.nextBytes(secret);
        var a=new Attempt(peer,Base64.getUrlEncoder().withoutPadding().encodeToString(secret),generation,source,profile,now);
        attempt=a;
        task.execute(()->run(a,offer));
        return new Result(202,Map.of("key",a.key,"state","starting","displayGeneration",generation));
    }
    synchronized Result poll(InetAddress address,Object key,long presented){
        long now=nanoTime.getAsLong();tick(now);
        Attempt a=matching(address,key);
        if(a==null)return error(410,"desktop_video_expired");
        if(presented<0||presented>MAX_FRAME_COUNT)throw new IllegalArgumentException("无效的视频呈现计数");
        if(!a.done){
            boolean wasReady=ready(a,now);
            a.lastPoll=now;
            if(presented>a.presented&&a.submitted!=0&&"connected".equals(a.state)&&now-a.lastSubmitted<SENDER_QUIET){
                if(!wasReady)++a.inputEpoch;
                a.presented=presented;a.lastView=now;a.viewStarted=true;a.recoveryKeyframes=0;
            }
        }
        return new Result(200,a.snapshot(ready(a,now)));
    }
    /** Automatic bitrate only: same source, geometry, FPS and negotiated media track. */
    synchronized Result adapt(InetAddress address,Object key,int tier){
        long now=nanoTime.getAsLong();tick(now);
        Attempt a=matching(address,key);
        if(a==null||a.done)return error(410,"desktop_video_expired");
        if(!a.profile.adaptive())return error(409,"fixed_profile");
        var wanted=a.profile.withTier(tier);
        if(a.pendingProfile!=null){
            if(wanted.equals(a.pendingProfile))return adaptationPending(a);
            return error(409,"configuration_busy");
        }
        if(wanted.equals(a.profile))return new Result(200,Map.of("configRevision",a.configRevision,"tier",a.profile.tier()));
        if(!a.viewStarted||a.format==null||a.answer==null||!"connected".equals(a.state))return error(409,"video_not_ready");
        if(a.hasConfigRequest&&now-a.configRequestedAt<CONFIG_COOLDOWN)return error(409,"adapt_cooldown");
        if(a.configRevision==10_000)return error(409,"adapt_limit");
        a.pendingProfile=wanted;a.configRequestedAt=now;a.hasConfigRequest=true;
        ++a.configRevision;a.configState="pending";a.configReason=null;
        if(!enqueue(a,"RATE "+a.configRevision+" "+wanted.bitrate()+"\n")){
            finish(a,"failed","control_failed",now);return error(503,"control_failed");
        }
        return adaptationPending(a);
    }
    private static Result adaptationPending(Attempt a){
        return new Result(202,Map.of("configRevision",a.configRevision,"requestedTier",a.pendingProfile.tier()));
    }
    synchronized Result closeRequest(InetAddress address,Object key){
        Attempt a=matching(address,key);
        if(a==null)return error(410,"desktop_video_expired");
        finish(a,"finished","stopped",nanoTime.getAsLong());
        return new Result(200,Map.of("ok",true));
    }
    synchronized boolean inputAllowed(InetAddress address,Object key,Object epoch,long generation){
        Attempt a=matching(address,key);
        return a!=null&&a.generation==generation&&epoch instanceof Long e&&e==a.inputEpoch&&ready(a,nanoTime.getAsLong());
    }
    synchronized long activeInputEpoch(){return attempt!=null&&ready(attempt,nanoTime.getAsLong())?attempt.inputEpoch:0;}
    synchronized boolean suppressPng(){return attempt!=null&&!attempt.done&&attempt.viewStarted;}
    synchronized long liveGeneration(){return attempt==null||attempt.done?0:attempt.generation;}
    synchronized void stop(String reason){if(attempt!=null&&!attempt.done)finish(attempt,"finished",reason,nanoTime.getAsLong());}
    synchronized void forgetLease(){stop("lease_ended");if(attempt!=null)attempt.retired=true;}
    synchronized void tick(){tick(nanoTime.getAsLong());}
    private void tick(long now){
        Attempt a=attempt;if(a==null)return;
        if(!a.done){
            if(now-a.started>=LIFETIME)finish(a,"finished","preview_limit",now);
            else if(now-a.lastPoll>=POLL_LEASE)finish(a,"failed","viewer_gone",now);
            else if(a.pendingProfile!=null&&now-a.configRequestedAt>=CONFIG_TIMEOUT)finish(a,"failed","configuration_timeout",now);
            else if(!a.viewStarted&&now-a.started>=FIRST_FRAME)finish(a,"failed","first_frame_timeout",now);
            else if(a.viewStarted&&now-a.lastView>=RECOVERY_WINDOW)
                finish(a,"failed",now-a.lastSubmitted>=SENDER_QUIET?"sender_stalled":"video_stalled",now);
            else if(a.viewStarted&&now-a.lastView>=TimeUnit.MILLISECONDS.toNanos(1500)&&a.recoveryKeyframes<2
                    &&a.pendingProfile==null&&"connected".equals(a.state)
                    &&(a.recoveryKeyframes==0||now-a.lastKeyframeRequest>=KEYFRAME_INTERVAL)){
                if(enqueue(a,"KEYFRAME\n")){a.lastKeyframeRequest=now;++a.recoveryKeyframes;}
            }
        }
        if(a.done&&a.reaped&&now-a.ended>=KEEP_RESULT)attempt=null;
    }
    private static boolean ready(Attempt a,long now){
        return !a.done&&a.viewStarted&&"connected".equals(a.state)&&now-a.lastView<INPUT_VIEW_LEASE
                &&now-a.lastPoll<POLL_LEASE&&now-a.lastSubmitted<SENDER_QUIET&&now-a.started<LIFETIME;
    }
    private Attempt matching(InetAddress address,Object key){
        Attempt a=attempt;
        if(closed||a==null||a.retired||!allows(address)||!a.peer.equals(address.getHostAddress())
                ||!(key instanceof String s)||!s.matches("[A-Za-z0-9_-]{32}"))return null;
        return MessageDigest.isEqual(s.getBytes(StandardCharsets.US_ASCII),a.key.getBytes(StandardCharsets.US_ASCII))?a:null;
    }
    private static Result error(int status,String reason){return new Result(status,Map.of("reason",reason));}
    private boolean live(Attempt a){return !closed&&attempt==a&&!a.done;}
    private boolean enqueue(Attempt a,String command){
        if(a.pipe==null||!live(a))return false;
        try{
            commands.execute(()->{
                OutputStream pipe;
                synchronized(this){if(!live(a))return;pipe=a.pipe;}
                if(pipe==null)return;
                try{
                    synchronized(a.writeGate){
                        synchronized(this){if(!live(a))return;}
                        pipe.write(command.getBytes(StandardCharsets.US_ASCII));pipe.flush();
                    }
                }catch(IOException|RuntimeException failure){
                    synchronized(this){if(live(a))finish(a,"failed","control_failed",nanoTime.getAsLong());}
                }
            });
            return true;
        }catch(RejectedExecutionException busy){return false;}
    }
    private void run(Attempt a,String offer){
        Process process=null;
        try{
            synchronized(this){if(!live(a))return;}
            process=launcher.start(bind,a.peer,a.source,a.profile);
            synchronized(this){a.process=process;if(!live(a))return;}
            byte[] bytes=offer.getBytes(StandardCharsets.US_ASCII);
            OutputStream input=process.getOutputStream();
            synchronized(a.writeGate){
                input.write(("OFFER "+bytes.length+"\n").getBytes(StandardCharsets.US_ASCII));
                input.write(bytes);input.flush();
            }
            synchronized(this){a.pipe=input;if(!live(a))return;}
            try(var pipe=new BufferedInputStream(process.getInputStream(),4096)){
                String line;
                while((line=readLine(pipe))!=null){
                    String[] f=line.split(" ",-1);
                    switch(f[0]){
                        case "FORMAT" -> {
                            if(f.length!=5)throw new IOException("format fields");
                            Format format=validateFormat(f,a.source,a.profile);
                            synchronized(this){if(!live(a))return;if(a.format!=null)throw new IOException("duplicate format");a.format=format;}
                        }
                        case "ANSWER" -> {
                            if(f.length!=2)throw new IOException("answer fields");
                            int length=number(f[1],NativeVideoSdp.MAX_BYTES);
                            byte[] body=pipe.readNBytes(length);
                            if(body.length!=length)throw new EOFException("answer truncated");
                            String answer=NativeVideoSdp.answer(new String(body,StandardCharsets.US_ASCII),bind);
                            synchronized(this){
                                if(!live(a))return;
                                if(a.format==null||a.answer!=null)throw new IOException("out-of-order answer");
                                a.answer=answer;a.state="connecting";
                            }
                        }
                        case "STAT" -> {
                            if(f.length!=5||!STATES.contains(f[1]))throw new IOException("status fields");
                            int captured=number(f[2],MAX_FRAME_COUNT),encoded=number(f[3],MAX_FRAME_COUNT),sent=number(f[4],MAX_FRAME_COUNT);
                            synchronized(this){
                                if(!live(a))return;
                                if(a.answer==null||captured<a.captured||encoded<a.encoded||sent<a.submitted||sent>encoded||encoded>captured)
                                    throw new IOException("out-of-order media progress");
                                if(sent>a.submitted)a.lastSubmitted=nanoTime.getAsLong();
                                a.captured=captured;a.encoded=encoded;a.submitted=sent;a.state=f[1];
                            }
                        }
                        case "CONFIG" -> {
                            if(f.length!=4)throw new IOException("configuration fields");
                            int revision=number(f[1],10_000),fps=number(f[2],144),bps=number(f[3],DesktopVideoProfile.PREVIEW_MAX_BITRATE);
                            synchronized(this){
                                if(!live(a))return;
                                if(a.answer==null||a.pendingProfile==null||revision!=a.configRevision||fps!=a.pendingProfile.fps()
                                        ||bps!=a.pendingProfile.bitrate())throw new IOException("unrequested configuration");
                                a.profile=a.pendingProfile;a.pendingProfile=null;
                                a.format=new Format(a.format.width,a.format.height,fps,bps);
                                a.appliedConfigRevision=revision;a.configState="applied";a.configReason=null;
                            }
                        }
                        case "REJECT" -> {
                            if(f.length!=3||!f[2].equals("unsupported_preset"))throw new IOException("configuration rejection");
                            int revision=number(f[1],10_000);
                            synchronized(this){
                                if(!live(a))return;
                                if(a.answer==null||a.pendingProfile==null||revision!=a.configRevision)throw new IOException("unrequested rejection");
                                a.pendingProfile=null;a.configState="rejected";a.configReason=f[2];
                            }
                        }
                        case "ENGINE" -> {
                            if(f.length!=2||!Set.of("software-mf","hardware-mf").contains(f[1]))throw new IOException("encoder identity");
                            synchronized(this){if(!live(a))return;if(a.answer==null)throw new IOException("encoder before answer");a.encoder=f[1];}
                        }
                        case "METRIC" -> {
                            if(f.length!=6)throw new IOException("metric fields");
                            long fresh=counter(f[1],MAX_FRAME_COUNT),encodedBytes=counter(f[2],MAX_SAFE_COUNTER),sentBytes=counter(f[3],MAX_SAFE_COUNTER),
                                    queueAge=counter(f[4],120_000),dropped=counter(f[5],MAX_FRAME_COUNT);
                            synchronized(this){
                                if(!live(a))return;
                                if(a.answer==null||fresh<a.fresh||encodedBytes<a.encodedBytes||sentBytes<a.sentBytes||dropped<a.dropped)
                                    throw new IOException("nonmonotonic metric");
                                a.fresh=fresh;a.encodedBytes=encodedBytes;a.sentBytes=sentBytes;a.queueAgeMs=queueAge;a.dropped=dropped;a.haveMetrics=true;
                            }
                        }
                        case "END" -> {
                            if(f.length!=2||!ENDS.contains(f[1]))throw new IOException("exit record");
                            synchronized(this){if(live(a))finish(a,Set.of("ok","stopped").contains(f[1])?"finished":"failed",f[1],nanoTime.getAsLong());}
                            return;
                        }
                        default -> throw new IOException("unexpected desktop video record");
                    }
                }
                throw new EOFException("sender exited without terminal record");
            }
        }catch(IOException|RuntimeException failure){
            synchronized(this){if(live(a))finish(a,"failed",process==null?"child_start_failed":"protocol_error",nanoTime.getAsLong());}
        }finally{
            terminate(process);
            if(process==null||!process.isAlive())synchronized(this){a.reaped=true;}
            else process.onExit().thenRun(()->{synchronized(this){a.reaped=true;}});
        }
    }
    private static Format validateFormat(String[] f,DisplayCatalog.Source source,DesktopVideoProfile profile)throws IOException{
        int w=number(f[1],1920),h=number(f[2],1080),fps=number(f[3],144),bps=number(f[4],DesktopVideoProfile.PREVIEW_MAX_BITRATE);
        long aspectError=Math.abs((long)w*source.height()-(long)h*source.width());
        if(w<2||h<2||(w&1)!=0||(h&1)!=0||w>source.width()||h>source.height()||fps!=profile.fps()
                ||bps!=profile.bitrate()||aspectError>2L*Math.max(source.width(),source.height()))throw new IOException("unsupported desktop fit");
        return new Format(w,h,fps,bps);
    }
    private static int number(String value,int max)throws IOException{return (int)counter(value,max);}
    private static long counter(String value,long max)throws IOException{
        if(!value.matches("0|[1-9][0-9]{0,15}"))throw new IOException("noncanonical counter");
        long n=Long.parseLong(value);if(n>max)throw new IOException("counter limit");return n;
    }
    private static String readLine(InputStream input)throws IOException{
        var out=new ByteArrayOutputStream(80);
        for(int b;(b=input.read())!=-1;){
            if(b=='\n')return out.toString(StandardCharsets.US_ASCII);
            if(b<32||b>126||out.size()==128)throw new IOException("desktop video record limit");out.write(b);
        }
        if(out.size()!=0)throw new EOFException("truncated record");return null;
    }
    private void finish(Attempt a,String state,String reason,long now){
        if(a.done)return;
        a.done=true;a.state=state;a.reason=reason;a.ended=now;a.answer=null;a.pendingProfile=null;
        terminate(a.process);
    }
    private static void terminate(Process process){
        try{if(process!=null&&process.isAlive())process.destroyForcibly();}catch(RuntimeException ignored){/* EOF/watchdog remains independent. */}
    }
    @Override public synchronized void close(){
        if(closed)return;closed=true;stop("listener_stopped");commands.shutdownNow();task.shutdown();
    }
    private static final class Attempt{
        final String peer,key;final long generation,started;final DisplayCatalog.Source source;final Object writeGate=new Object();
        DesktopVideoProfile profile,pendingProfile;
        long lastPoll,lastView,lastSubmitted,ended,presented,inputEpoch,lastKeyframeRequest,configRequestedAt;
        long fresh,encodedBytes,sentBytes,queueAgeMs,dropped;
        int captured,encoded,submitted,recoveryKeyframes,configRevision,appliedConfigRevision;
        String state="starting",answer,reason,configState="applied",configReason,encoder;
        Format format;boolean done,reaped,viewStarted,retired,haveMetrics,hasConfigRequest;
        Process process;OutputStream pipe;
        Attempt(String peer,String key,long generation,DisplayCatalog.Source source,DesktopVideoProfile profile,long now){
            this.peer=peer;this.key=key;this.generation=generation;this.source=source;this.profile=profile;started=lastPoll=now;
        }
        Map<String,Object> snapshot(boolean ready){
            Map<String,Object> m=new LinkedHashMap<>();
            m.put("state",state);m.put("displayGeneration",generation);m.put("viewReady",ready);
            m.put("recovering",!done&&viewStarted&&!ready);m.put("inputEpoch",ready?inputEpoch:0L);
            m.put("quality",profile.quality());m.put("tier",profile.tier());
            m.put("captured",captured);m.put("encoded",encoded);m.put("submitted",submitted);
            m.put("configRevision",configRevision);m.put("appliedConfigRevision",appliedConfigRevision);m.put("configState",configState);
            if(pendingProfile!=null)m.put("pendingTier",pendingProfile.tier());
            if(configReason!=null)m.put("configReason",configReason);
            if(encoder!=null)m.put("encoder",encoder);
            if(haveMetrics){
                m.put("freshSourceFrames",fresh);m.put("encodedBytes",encodedBytes);m.put("sentRtpBytes",sentBytes);
                m.put("queueAgeMs",queueAgeMs);m.put("droppedAus",dropped);
            }
            if(format!=null){
                m.put("width",format.width);m.put("height",format.height);m.put("fps",format.fps);m.put("bitrate",format.bitrate);
                m.put("approvedTargetBps",format.bitrate);m.put("requestedTargetBps",pendingProfile==null?profile.bitrate():pendingProfile.bitrate());
            }
            if(answer!=null)m.put("sdp",answer);if(reason!=null)m.put("reason",reason);return m;
        }
    }
}
