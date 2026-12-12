package localremote;

import com.sun.net.httpserver.*;
import java.awt.event.KeyEvent;
import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** Personal-use prototype. No public listener, remote shell, installation or account service. */
public final class RemoteServer {
    private final WorkerBridge worker;private final String token,authority;private final int fps;private final HttpServer server;
    private final boolean displaySelection, privateAccount;
    private final WebRtcCheck webRtcCheck;
    private final NativeVideoCheck nativeVideoCheck;
    private final DesktopVideoSession desktopVideo;
    private boolean desktopVideoInUse;
    private long desktopVideoInputEpoch;
    private InetAddress leaseAddress;
    private long deliveredDisplayGeneration;
    private final ScheduledExecutorService leases=Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("session-lease"));
    private volatile NetworkBridge network;
    private volatile String networkError;
    private String session, sessionBrowser;private long seen,sessionStarted,lastFrameSent;private boolean firstFrameServed;
    private long rateWindow;private int inputCount;
    private long authFailures;private long authBlockedUntil;private final boolean lockout;
    private final BrowserPairings pairings;
    private final LoginProfile profile;
    private final PrivacyController privacy;
    private PrivacyController.Phase lastPrivacyPhase=PrivacyController.Phase.OFF;
    private boolean privacyNeedsFullFrame;
    private long privacyFrameEpoch;
    private final Object profileAuthGate=new Object();
    private boolean closed;
    private static final Map<String,Integer> KEYS=keys();
    private RemoteServer(String bind,int port,int fps,boolean demo,String token,boolean lockout,
                         boolean online,String configuredToken,LoginProfile profile,CaptureMode captureMode,boolean allowPrivacy)throws IOException{
        this.token=token;this.profile=profile;this.authority=bind+":"+port;this.fps=fps;this.lockout=lockout;
        worker=new WorkerBridge(fps,demo,captureMode);
        privateAccount=!online&&profile!=null;
        webRtcCheck=privateAccount?new WebRtcCheck():null;
        displaySelection=!online&&(demo||privateAccount&&captureMode==CaptureMode.DXGI);
        privacy=privateAccount&&captureMode==CaptureMode.DXGI&&!demo
                &&!bind.startsWith("127.")&&System.getProperty("os.name","").startsWith("Windows")?new PrivacyController(allowPrivacy):null;
        BrowserPairings store=null;
        if(!online){
            try{store=BrowserPairings.open(authority,demo,configuredToken);}
            catch(IOException | RuntimeException e){System.err.println("Browser pairing state unavailable; use the pairing code.");}
        }
        pairings=store;
        server=HttpServer.create(new InetSocketAddress(bind,port),32);
        InetAddress listener=server.getAddress().getAddress();
        nativeVideoCheck=privateAccount&&!demo?NativeVideoCheck.bundled(listener):null;
        desktopVideo=privateAccount&&!demo&&captureMode==CaptureMode.DXGI?DesktopVideoSession.bundled(listener):null;
        server.setExecutor(new ThreadPoolExecutor(4,8,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),WorkerBridge.daemon("http"),new ThreadPoolExecutor.AbortPolicy()));
        server.createContext("/",this::handle);
    }
    static RemoteServer startPrivate(String bind,int port,int fps,boolean demo,LoginProfile profile,CaptureMode captureMode,boolean allowPrivacy)throws Exception{
        if(port<1024||port>65535||fps<1||fps>15)throw new IllegalArgumentException("端口需1024..65535，fps需1..15");
        validateBind(bind);
        Objects.requireNonNull(profile);
        httpLimits();
        RemoteServer app=new RemoteServer(bind,port,fps,demo,null,true,false,profile.pairingBinding(),profile,captureMode,allowPrivacy);
        try{app.start();return app;}
        catch(RuntimeException e){app.close();throw e;}
    }
    private static void httpLimits(){
        System.setProperty("sun.net.httpserver.maxReqTime","10");
        System.setProperty("sun.net.httpserver.maxRspTime","15");
    }
    private void start(){worker.start();leases.scheduleWithFixedDelay(this::tickLease,500,500,TimeUnit.MILLISECONDS);server.start();}

    public static void main(String[] args)throws Exception{
        String bind="127.0.0.1";int port=17880,fps=8;boolean demo=false,online=false,allowPublic=false,lockout=true;
        String onlineProxy="http://127.0.0.1:7890";Path helper=null,profilePath=null;String tokenArg=null;
        for(int i=0;i<args.length;i++)switch(args[i]){
            case "--bind"->bind=args[++i];case "--port"->port=Integer.parseInt(args[++i]);case "--fps"->fps=Integer.parseInt(args[++i]);case "--demo"->demo=true;
            case "--online"->online=true;case "--allow-public"->allowPublic=true;
            case "--token"->tokenArg=args[++i];
            case "--profile"->profilePath=Path.of(args[++i]);
            case "--no-lockout"->lockout=false;
            case "--online-proxy"->onlineProxy=args[++i];case "--network-helper"->helper=Path.of(args[++i]);
            case "--help"->{System.out.println("java -jar java-remote.jar [--bind 127.0.0.1|本机Tailscale IPv4] [--port 17880] [--fps 1..15] [--token 自定义口令] [--demo] [--online --allow-public] [--online-proxy http://127.0.0.1:7890|direct]");return;}
            default->throw new IllegalArgumentException("未知启动参数");
        }
        if(port<1024||port>65535||fps<1||fps>15)throw new IllegalArgumentException("端口需1024..65535，fps需1..15");
        validateBind(bind);
        if(online!=allowPublic)throw new IllegalArgumentException("公网模式必须同时指定 --online --allow-public，确认创建公开HTTPS入口");
        if(online&&!bind.equals("127.0.0.1"))throw new IllegalArgumentException("内置公网模式只允许Java后端绑定127.0.0.1");
        if(online&&helper==null){
            Path location=Path.of(RemoteServer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath();
            Path folder=Files.isRegularFile(location)?location.getParent():Path.of("build","legacy").toAbsolutePath();
            helper=folder.resolve(System.getProperty("os.name").startsWith("Windows")?"network-helper.exe":"network-helper");
        }
        String token=null;
        RemoteServer app;
        if(profilePath!=null){
            if(online||tokenArg!=null||!lockout)throw new IllegalArgumentException("手机号登录仅支持私网及启用失败锁定的模式");
            app=startPrivate(bind,port,fps,demo,LoginProfile.load(profilePath),CaptureMode.COMPATIBILITY,false);
        }else{
            String configuredToken=tokenArg;
            if(configuredToken==null||configuredToken.isBlank())configuredToken=System.getenv("LOCALREMOTE_TOKEN");
            if(configuredToken==null||configuredToken.isBlank())configuredToken="";
            token=configuredToken.isEmpty()?randomToken():configuredToken;
            if(token.length()<8||token.length()>128||!token.matches("[A-Za-z0-9._~-]+"))throw new IllegalArgumentException("口令需8..128位，仅字母数字或 . _ ~ - ");
            httpLimits();
            app=new RemoteServer(bind,port,fps,demo,token,lockout,online,configuredToken,null,CaptureMode.COMPATIBILITY,false);
            app.start();
        }
        Runtime.getRuntime().addShutdownHook(new Thread(app::close,"shutdown"));
        // Console output stays ASCII: the Windows console code page is usually GBK while the
        // JVM writes UTF-8, so any non-ASCII banner would print as mojibake.
        System.out.println("Java Remote (self-use prototype)"+(demo?" [DEMO: synthetic frames, no real desktop]":""));
        System.out.println("URL  : http://"+bind+":"+port+"/");
        if(token!=null)System.out.println("TOKEN: "+token+"   (shown only in this terminal; do not share screenshots)");
        else System.out.println("Auth : local phone and password");
        if(!online){
            System.out.println("Mode : local/private. No built-in networking started. Do not port-forward. Ctrl+C to quit.");
        }else{
            System.out.println("Mode : public. A public HTTPS endpoint will be requested; the token above is still required.");
            System.out.println("       First run needs official authorization in the terminal of the network component.");
            System.out.println("       FlClash, TUN, system proxy and any existing Tailscale service are left untouched.");
            try{app.network=new NetworkBridge(helper,port,onlineProxy);app.network.start();}
            catch(Exception ex){app.networkError="network_component_unavailable";System.err.println("Network component unavailable; local access still works. Check the build.");}
        }
    }
    static void validateBind(String bind)throws Exception{
        if(!bind.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))throw new IllegalArgumentException("请使用本机IPv4地址");
        InetAddress a=InetAddress.getByName(bind);byte[] p=a.getAddress();boolean loop=a.isLoopbackAddress();
        boolean tail=p.length==4&&(p[0]&255)==100&&(p[1]&255)>=64&&(p[1]&255)<=127;
        if(!loop&&!tail)throw new IllegalArgumentException("只允许回环地址或Tailscale 100.64.0.0/10地址，拒绝公网和全网卡监听");
        NetworkInterface nic=NetworkInterface.getByInetAddress(a);
        if(nic==null||tail&&!DesktopLauncher.isActiveTailscaleInterface(nic))
            throw new IllegalArgumentException("该 IP 不属于本机回环或当前启用的 Tailscale 网卡");
    }
    private void handle(HttpExchange ex){
        try {
            headers(ex);String host=ex.getRequestHeaders().getFirst("Host");
            if(!authority.equalsIgnoreCase(host)){respond(ex,403,Map.of("error","请用启动时显示的IP地址访问"));return;}
            String origin=ex.getRequestHeaders().getFirst("Origin");
            if((origin!=null&&!origin.equals("http://"+authority))||"cross-site".equals(ex.getRequestHeaders().getFirst("Sec-Fetch-Site"))){respond(ex,403,Map.of("error","拒绝跨站请求"));return;}
            String path=ex.getRequestURI().getPath();
            if(!path.startsWith("/api/")){staticFile(ex,path);return;}
            Headers request=ex.getRequestHeaders();
            // A cookie can authorize only the app's same-origin fetch, not HTML forms,
            // cross-origin fetches or navigations. Public mode never loads the store.
            boolean browserRequest=List.of("1").equals(request.get("X-Remote-Browser"))
                    && (!request.containsKey("Sec-Fetch-Site") || List.of("same-origin").equals(request.get("Sec-Fetch-Site")));
            if(path.equals("/api/native-video-check")){
                if(nativeVideoCheck==null){respond(ex,404,Map.of("error","当前服务没有开启原生视频自检"));return;}
                if(!browserRequest||request.containsKey("Authorization")||request.containsKey("X-Session-Id")){
                    respond(ex,403,Map.of("error","请从同一私网网址的原生视频自检页操作"));return;
                }
                if(!method(ex,"POST"))return;
                var result=nativeVideoCheck.route(ex.getRemoteAddress().getAddress(),body(ex));
                respond(ex,result.status(),result.body());return;
            }
            if(path.equals("/api/webrtc-check")){
                if(webRtcCheck==null){respond(ex,404,Map.of("error","此监听器未启用视频自检"));return;}
                if(!browserRequest||request.containsKey("Authorization")||request.containsKey("X-Session-Id")){
                    respond(ex,403,Map.of("error","请从同一私网网址的自检页操作"));return;
                }
                if(!method(ex,"POST"))return;
                InetAddress bound=ex.getLocalAddress().getAddress();
                InetAddress sameHost=bound!=null&&bound.equals(ex.getRemoteAddress().getAddress())?bound:null;
                WebRtcCheck.Result result=webRtcCheck.route(body(ex),sameHost);
                respond(ex,result.status(),result.body());return;
            }
            String browserCredential=browserRequest&&pairings!=null?pairings.credentialFrom(request):null;
            String browserKey=browserCredential==null?null:pairings.key(browserCredential);
            if(path.equals("/api/pairing")){
                if(!browserRequest){respond(ex,403,Map.of("error","仅允许同源配对请求"));return;}
                String verb=ex.getRequestMethod();
                if(!verb.equals("GET")&&!verb.equals("DELETE")){
                    ex.getResponseHeaders().set("Allow","GET, DELETE");respond(ex,405,Map.of("error","请求方法不支持"));return;
                }
                sendReply(ex,pairing(verb,browserKey));return;
            }
            String auth=request.getFirst("Authorization");
            boolean viaBrowser=profile==null&&auth==null&&browserRequest&&pairings!=null;
            if(profile!=null){
                // Local-account mode has no legacy Bearer token. Only the login
                // endpoint issues a lease, and the lease secret stays in page memory.
                if(!browserRequest||auth!=null){respond(ex,401,Map.of("error","请从控制页登录"));return;}
            }else if(!viaBrowser){
                if(authBlocked()){ex.getResponseHeaders().set("Retry-After","10");respond(ex,429,Map.of("error","口令尝试次数过多，请稍后再试"));return;}
                if(auth==null||auth.length()>150||!MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),auth.getBytes(StandardCharsets.UTF_8))){authFailed();respond(ex,401,Map.of("error","口令无效"));return;}
                authPassed();
            }
            String expected=switch(path){case "/api/frame","/api/status"->"GET";case "/api/connect","/api/input","/api/release","/api/disconnect"->"POST";case "/api/privacy"->privacy==null?null:"POST";case "/api/display"->displaySelection?"POST":null;case "/api/desktop-video"->desktopVideo==null?null:"POST";default->null;};
            if(expected==null){respond(ex,404,Map.of("error","接口不存在"));return;}
            if(!method(ex,expected))return;
            Map<String,Object> payload=expected.equals("POST")?body(ex):Map.of();
            boolean connect=path.equals("/api/connect");
            if(profile!=null&&connect){
                boolean supplied=payload.containsKey("phone")||payload.containsKey("password");
                if(supplied&&!verifyProfile(ex,payload))return;
                viaBrowser=!supplied;
            }
            boolean remember=connect&&browserRequest&&pairings!=null&&!viaBrowser&&Boolean.TRUE.equals(payload.get("remember"));
            // Never hold the session lock while reading bodies or writing network responses.
            Reply reply=route(path,payload,request.getFirst("X-Session-Id"),ex.getRequestURI().getRawQuery(),
                    viaBrowser,browserKey,remember,ex.getRemoteAddress().getAddress());
            if(viaBrowser&&reply.status==200&&path.equals("/api/connect")){
                reply=new Reply(reply.status,reply.body,pairings.cookie(browserCredential));
            }
            sendReply(ex,reply);
            if(reply.frameEpoch>=0)noteFrameSent(request.getFirst("X-Session-Id"),reply.frameEpoch,reply.displayGeneration,reply.fullFrame);
        }catch(IllegalArgumentException exn){try{respond(ex,400,Map.of("error",exn.getMessage()==null?"请求无效":exn.getMessage()));}catch(IOException ignored){}}
        catch(Exception exn){try{respond(ex,500,Map.of("error","本地服务异常"));}catch(IOException ignored){}System.err.println("请求处理异常: "+exn.getClass().getSimpleName());}
        finally{ex.close();}
    }
    private boolean verifyProfile(HttpExchange ex,Map<String,Object> payload)throws IOException{
        int status;
        synchronized(profileAuthGate){
            if(authBlocked())status=429;
            else if(payload.get("phone") instanceof String phone&&phone.length()<=16
                    &&payload.get("password") instanceof String password&&password.length()<=128){
                char[] attempt=password.toCharArray();
                try{status=profile.matches(phone,attempt)?200:401;}
                finally{Arrays.fill(attempt,'\0');}
            }else status=401;
            if(status==200)authPassed();else if(status==401)authFailed();
        }
        if(status==200)return true;
        if(status==429)ex.getResponseHeaders().set("Retry-After","10");
        respond(ex,status,Map.of("error",status==429?"登录尝试次数过多，请稍后再试":"手机号或密码不正确"));
        return false;
    }
    private record Reply(int status,Object body,String cookie,long frameEpoch,long displayGeneration,boolean fullFrame){
        Reply(int status,Object body,String cookie){this(status,body,cookie,-1,0,false);}
        Reply(int status,Object body){this(status,body,null);}
    }
    private static void sendReply(HttpExchange ex,Reply reply)throws IOException{
        if(reply.cookie!=null)ex.getResponseHeaders().set("Set-Cookie",reply.cookie);
        respond(ex,reply.status,reply.body);
    }
    private synchronized Reply pairing(String method,String key){
        if(method.equals("GET")){
            boolean active=pairings!=null&&pairings.active(key);
            return new Reply(200,Map.of("supported",pairings!=null,"remembered",active));
        }
        if(pairings==null)return new Reply(403,Map.of("error","此连接不支持记住浏览器"));
        try{pairings.forget(key);}
        catch(IOException | SecurityException e){return new Reply(500,Map.of("error","无法写入本机配对状态"));}
        if(key!=null&&key.equals(sessionBrowser))endSession();
        return new Reply(200,Map.of("ok",true),pairings.cookie(null));
    }
    // Short counters only; no per-IP map, so memory stays bounded. Global lockout is fine for a
    // single-user tool: an attacker can at worst delay the owner, never enumerate the token fast.
    private synchronized boolean authBlocked(){return lockout&&System.nanoTime()<authBlockedUntil;}
    private synchronized void authFailed(){
        if(!lockout)return;
        authFailures++;
        if(authFailures>5){
            long seconds=Math.min(300,10L*(authFailures-5));
            authBlockedUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        }
    }
    private synchronized void authPassed(){authFailures=0;authBlockedUntil=0;}
    private synchronized Reply route(String path,Map<String,Object> payload,String sid,String query,
                                     boolean viaBrowser,String browserKey,boolean remember,InetAddress peer){
        if(closed)return new Reply(503,Map.of("error","被控端正在关闭"));
        expire();
        serviceDesktopVideo();
        if(viaBrowser&&(pairings==null||!pairings.active(browserKey)))return new Reply(401,Map.of("error","浏览器配对已失效"));
        if(path.equals("/api/connect")){
            if(session!=null)return new Reply(409,Map.of("error","已有控制端连接；请先断开，或等待12秒租约过期"));
            String cookie=null;
            sessionBrowser=viaBrowser?browserKey:null;
            if(remember){
                String credential=randomToken(), key=pairings.key(credential);
                try{pairings.remember(browserKey,key);sessionBrowser=key;cookie=pairings.cookie(credential);}
                catch(IOException | SecurityException e){System.err.println("Browser pairing could not be saved; this session can still use its code.");}
            }
            // A verified viewer grants capture demand; loading the page or checking a cookie does not.
            session=randomToken();leaseAddress=peer;seen=sessionStarted=System.nanoTime();firstFrameServed=false;
            if(privacy!=null)privacy.resetIfIdle();
            privacyNeedsFullFrame=false;deliveredDisplayGeneration=0;
            worker.requestCapture(true);
            Map<String,Object> connected=new LinkedHashMap<>(worker.displayStatus(displaySelection));
            boolean supportsVideo=desktopVideo!=null&&desktopVideo.allows(peer);
            connected.putAll(Map.of("session",session,"width",0,"height",0,"version",0,"fps",fps,
                    "remembered",sessionBrowser!=null,"captureMode",worker.captureMode(),"privacy",privacyStatus(),
                    "desktopVideoSupported",supportsVideo));
            if(supportsVideo)connected.put("desktopVideoLimits",desktopVideo.limits());
            return new Reply(200,connected,cookie);
        }
        if(session==null||!session.equals(sid)||(viaBrowser&&!browserKey.equals(sessionBrowser)))
            return new Reply(410,Map.of("error","连接已过期，请重新配对"));
        if(path.equals("/api/desktop-video")&&(desktopVideo==null||!Objects.equals(peer,leaseAddress)||!desktopVideo.allows(peer)))
            return new Reply(404,Map.of("error","此私网会话不支持原生高清"));
        seen=System.nanoTime();
        servicePrivacy();
        switch(path){
            case "/api/frame": {
                long requested=after(query);
                boolean switching=worker.displaySwitching();
                if(lastPrivacyPhase.transition()||switching)return new Reply(202,Map.of("pending",true,
                        "privacyTransition",lastPrivacyPhase.transition(),"displayTransition",switching));
                if(desktopVideoInUse&&desktopVideo.suppressPng()||worker.pngResumePending())
                    return new Reply(202,Map.of("pending",true,"desktopVideo",true));
                Map<String,Object> frame=worker.frame(privacyNeedsFullFrame?-1:requested,deliveredDisplayGeneration);
                if(frame!=null)return new Reply(200,frame,null,privacyFrameEpoch,
                        (long)frame.get("displayGeneration"),Boolean.TRUE.equals(frame.get("full")));
                if(captureStarting())return new Reply(202,Map.of("pending",true));
                return new Reply(503,Map.of("error","桌面采集恢复中"));
            }
            case "/api/status":return new Reply(200,status());
            case "/api/desktop-video":return desktopVideoRequest(peer,payload);
            case "/api/display": {
                if(!displaySelection)return new Reply(404,Map.of("error","此会话不支持选择显示器"));
                if(!payload.keySet().equals(Set.of("id","displayGeneration")))throw new IllegalArgumentException("显示选择参数不完整");
                String id=string(payload,"id");
                if(!DisplayCatalog.validId(id))throw new IllegalArgumentException("无效显示器 ID");
                long generation=displayGeneration(payload);
                if(generation!=deliveredDisplayGeneration)return new Reply(412,worker.displayStatus(true));
                WorkerBridge.DisplayChange change=worker.selectDisplay(id,generation,()->{
                    stopDesktopVideo("display_changed");
                    if(privacy!=null&&lastPrivacyPhase.mayHaveCover())privacy.disable();
                    deliveredDisplayGeneration=0;
                    ++privacyFrameEpoch; // A delayed old frame write cannot satisfy the new viewport's barrier.
                });
                servicePrivacy();
                return switch(change){
                    case ACCEPTED->new Reply(202,worker.displayStatus(true));
                    case SAME->new Reply(200,worker.displayStatus(true));
                    case STALE->new Reply(412,worker.displayStatus(true));
                    case UNKNOWN->new Reply(400,Map.of("error","显示器不在当前列表"));
                    case UNAVAILABLE->new Reply(503,Map.of("error","显示器尚不可用"));
                };
            }
            case "/api/privacy": {
                if(privacy==null)return new Reply(404,Map.of("error","当前监听器不支持隐私屏"));
                if(!payload.keySet().equals(Set.of("enabled"))&&!payload.keySet().equals(Set.of("enabled","revision")))
                    throw new IllegalArgumentException("隐私屏请求字段无效");
                boolean enabled=bool(payload,"enabled");
                if(enabled){
                    if(!(payload.get("revision") instanceof Long revision)||!privacy.canEnable(revision))
                        return new Reply(412,Map.of("privacy",privacyStatus()));
                    if(!lastPrivacyPhase.mayHaveCover()){
                        WorkerBridge.PrivacyFeed feed=viewedFeed();
                        stopDesktopVideo("privacy_requested");
                        if(feed!=null)worker.release();
                        privacy.enable(feed);
                    }
                }else{
                    stopDesktopVideo("privacy_requested");
                    if(lastPrivacyPhase.mayHaveCover())worker.release();
                    privacy.disable();
                }
                servicePrivacy();
                return new Reply(200,Map.of("privacy",privacyStatus()));
            }
            case "/api/input": {
                long generation=payload.containsKey("displayGeneration")?displayGeneration(payload):0;
                if(generation==0||generation!=deliveredDisplayGeneration||generation!=worker.displayGeneration()
                        ||worker.displaySwitching())return new Reply(412,Map.of("error","显示画面已变化，等待完整画面"));
                if(lastPrivacyPhase.transition()||privacyNeedsFullFrame)return new Reply(503,Map.of("error","画面切换中，已暂停控制"));
                if(desktopVideoInUse?!desktopVideo.inputAllowed(peer,payload.get("mediaKey"),payload.get("mediaEpoch"),generation)
                        :payload.containsKey("mediaKey")||payload.containsKey("mediaEpoch")){
                    worker.release();return new Reply(412,Map.of("error","原生画面未确认或已变化，等待新画面"));
                }
                long now=System.nanoTime();if(now-rateWindow>TimeUnit.SECONDS.toNanos(1)){rateWindow=now;inputCount=0;}
                if(++inputCount>240){worker.release();return new Reply(429,Map.of("error","输入过快，已释放按键"));}
                synchronized(worker){
                    if(generation!=worker.displayGeneration()||worker.displaySwitching())return new Reply(412,Map.of("error","显示画面已变化"));
                    if(!worker.healthy()){worker.release();return new Reply(503,Map.of("error","采集异常，已暂停控制"));}
                    if(!input(payload,generation)){worker.release();return new Reply(503,Map.of("error","输入队列繁忙，已释放按键"));}
                }
                return new Reply(200,Map.of("ok",true));
            }
            case "/api/release":worker.release();return new Reply(200,Map.of("ok",true));
            case "/api/disconnect":endSession();return new Reply(200,Map.of("ok",true));
            default:return new Reply(404,Map.of("error","接口不存在"));
        }
    }
    private Reply desktopVideoRequest(InetAddress peer,Map<String,Object> request){
        DesktopVideoSession.Result result;
        switch(string(request,"op")){
            case "start" -> {
                DesktopVideoProfile settings;
                try{settings=DesktopVideoProfile.parse(request);}
                catch(DesktopVideoProfile.Unsupported limit){
                    return new Reply(422,Map.of("reason","unsupported_preset","maxCustomMbps",DesktopVideoProfile.PREVIEW_MAX_CUSTOM_MBPS));
                }
                long generation=displayGeneration(request);
                // The existing cover proof is for the PNG worker. Until it also passes with this separate
                // capture process, fall back to PNG for all privacy-covered or transitioning states.
                if(lastPrivacyPhase.mayHaveCover()||privacy!=null&&privacy.view().phase().mayHaveCover())
                    return new Reply(409,Map.of("reason","privacy_requires_png"));
                if(generation!=deliveredDisplayGeneration||privacyNeedsFullFrame||!firstFrameServed
                        ||System.nanoTime()-lastFrameSent>TimeUnit.SECONDS.toNanos(5))
                    return new Reply(412,Map.of("reason","desktop_source_changed"));
                var source=worker.nativeVideoSource(generation);
                result=desktopVideo.start(peer,generation,source,string(request,"sdp"),settings);
                if(result.status()==202){desktopVideoInUse=true;desktopVideoInputEpoch=0;worker.release();}
            }
            case "poll" -> {
                if(!request.keySet().equals(Set.of("op","key","presented"))||!(request.get("presented") instanceof Long count))
                    throw new IllegalArgumentException("高清视频状态请求字段无效");
                result=desktopVideo.poll(peer,request.get("key"),count);
                serviceDesktopVideo();
                if(Boolean.TRUE.equals(result.body().get("viewReady"))){
                    if(desktopVideoInUse&&desktopVideo.liveGeneration()==worker.displayGeneration()){
                        firstFrameServed=true;lastFrameSent=System.nanoTime();
                    }else{
                        // A display/child transition may have completed during the poll. Don't publish stale readiness.
                        stopDesktopVideo("display_changed");
                        result=desktopVideo.poll(peer,request.get("key"),count);
                    }
                }
            }
            case "adapt" -> {
                if(!request.keySet().equals(Set.of("op","key","tier"))||!(request.get("tier") instanceof Long tier)
                        ||tier<0||tier>4)throw new IllegalArgumentException("自动码率请求字段无效");
                result=desktopVideo.adapt(peer,request.get("key"),tier.intValue());
            }
            case "close" -> {
                if(!request.keySet().equals(Set.of("op","key")))throw new IllegalArgumentException("高清视频关闭请求字段无效");
                result=desktopVideo.closeRequest(peer,request.get("key"));
                if(result.status()==200)stopDesktopVideo("stopped");
            }
            default -> { return new Reply(400,Map.of("reason","unknown_desktop_video_operation")); }
        }
        return new Reply(result.status(),result.body());
    }

    private void stopDesktopVideo(String reason){
        worker.setVideoInputOnly(false);
        if(!desktopVideoInUse)return;
        desktopVideoInUse=false;
        desktopVideoInputEpoch=0;
        desktopVideo.stop(reason);
        // No in-flight PNG or old video input can authorize the recovered view.
        ++privacyFrameEpoch;
        privacyNeedsFullFrame=true;
        worker.release();
    }
    private void serviceDesktopVideo(){
        if(desktopVideo==null)return;
        desktopVideo.tick();
        if(!desktopVideoInUse)return;
        long epoch=desktopVideo.activeInputEpoch();
        if(epoch!=desktopVideoInputEpoch){
            desktopVideoInputEpoch=epoch;
            worker.release(); // Includes the first stale tick, not just the next attempted input.
        }
        long generation=desktopVideo.liveGeneration();
        if(generation==0)stopDesktopVideo("finished");
        else if(worker.nativeVideoSource(generation)==null)stopDesktopVideo("display_changed");
        else if(privacy!=null&&privacy.view().phase().mayHaveCover())stopDesktopVideo("privacy_requested");
        else if(desktopVideo.suppressPng())worker.setVideoInputOnly(true);
    }
    private static long displayGeneration(Map<String,Object> request){
        if(!(request.get("displayGeneration") instanceof Long n)||n<1||n>DisplayCatalog.MAX_SAFE_INTEGER)
            throw new IllegalArgumentException("无效显示画面代次");
        return n;
    }
    private boolean input(Map<String,Object> m,long generation){
        String type=string(m,"type");
        return switch(type){
            case "move"->{int x=integer(m,"x"),y=integer(m,"y");if(x<0||y<0||x>=worker.width()||y>=worker.height())throw new IllegalArgumentException("坐标超出桌面");yield worker.submit(generation,WorkerBridge.move(x,y));}
            case "button"->{int b=integer(m,"button");if(b<1||b>3)throw new IllegalArgumentException("无效鼠标键");yield worker.buttonInput(generation,b,bool(m,"down"));}
            case "key"->{Integer code=KEYS.get(string(m,"code"));if(code==null)throw new IllegalArgumentException("暂不支持此按键");yield worker.keyInput(generation,code,bool(m,"down"));}
            case "wheel"->{int n=integer(m,"amount");if(n< -12||n>12)throw new IllegalArgumentException("滚动量超限");yield worker.submit(generation,WorkerBridge.wheel(n));}
            case "text"->{String text=string(m,"text");if(text.length()>4096||text.indexOf('\0')>=0)throw new IllegalArgumentException("文本过长或包含空字符");yield worker.textInput(generation,text);}
            default->throw new IllegalArgumentException("无效输入类型");
        };
    }
    private static Map<String,Object> body(HttpExchange ex)throws IOException{
        String content=ex.getRequestHeaders().getFirst("Content-Type");if(content==null||!content.toLowerCase(Locale.ROOT).startsWith("application/json"))throw new IllegalArgumentException("需要application/json");
        byte[] b=ex.getRequestBody().readNBytes(32769);if(b.length>32768)throw new IllegalArgumentException("请求体超过32KiB");
        try{return Json.object(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString());}catch(CharacterCodingException err){throw new IllegalArgumentException("UTF-8无效");}
    }
    static long after(String query){if(query==null)return -1;if(!query.matches("after=-?[0-9]{1,18}"))throw new IllegalArgumentException("无效画面版本");return Long.parseLong(query.substring(6));}
    private static String string(Map<String,Object> m,String k){if(!(m.get(k) instanceof String s))throw new IllegalArgumentException("缺少字符串字段"+k);return s;}
    private static boolean bool(Map<String,Object> m,String k){if(!(m.get(k) instanceof Boolean b))throw new IllegalArgumentException("缺少布尔字段"+k);return b;}
    private static int integer(Map<String,Object> m,String k){if(!(m.get(k) instanceof Long n)||n<Integer.MIN_VALUE||n>Integer.MAX_VALUE)throw new IllegalArgumentException("无效整数字段"+k);return n.intValue();}
    private synchronized void noteFrameSent(String sid,long epoch,long generation,boolean full){
        if(session!=null&&session.equals(sid)&&epoch==privacyFrameEpoch&&generation==worker.displayGeneration()
                &&(!desktopVideoInUse||!desktopVideo.suppressPng())){
            if(full)deliveredDisplayGeneration=generation;
            if(generation==deliveredDisplayGeneration){
                firstFrameServed=true;lastFrameSent=System.nanoTime();privacyNeedsFullFrame=false;
            }
        }
    }
    private boolean captureStarting(){return !firstFrameServed&&System.nanoTime()-sessionStarted<TimeUnit.SECONDS.toNanos(5);}
    private WorkerBridge.PrivacyFeed viewedFeed(){
        // Background status requests alone cannot keep a physical display covered.
        return firstFrameServed&&deliveredDisplayGeneration!=0&&deliveredDisplayGeneration==worker.displayGeneration()
                &&System.nanoTime()-lastFrameSent<TimeUnit.SECONDS.toNanos(12)?worker.privacyFeed():null;
    }
    private Map<String,Object> privacyStatus(){
        return privacy==null?PrivacyController.UNAVAILABLE.json(false):privacy.status();
    }
    boolean supportsLivePrivacy(){return privacy!=null;}
    synchronized Map<String,Object> setHostPrivacyAllowed(boolean allowed){
        // Local Swing callback, deliberately not an HTTP operation. Preserve the viewer lease and pairing.
        if(!closed&&privacy!=null){
            privacy.setHostAllowed(allowed);
            servicePrivacy();
        }
        return privacyStatus();
    }
    // The guard is renewed only while this lease and the original DXGI capture epoch are healthy.
    private void servicePrivacy(){
        if(privacy==null)return;
        if(session!=null)privacy.sustain(viewedFeed());
        PrivacyController.Phase actual=privacy.view().phase();
        if(actual!=lastPrivacyPhase){
            if(lastPrivacyPhase.mayHaveCover()||actual.mayHaveCover()){
                stopDesktopVideo("privacy_changed");
                ++privacyFrameEpoch;
                privacyNeedsFullFrame=true;
                worker.release();
            }
            lastPrivacyPhase=actual;
        }
    }
    private void endSession(){
        if(desktopVideo!=null)desktopVideo.forgetLease();
        desktopVideoInUse=false;desktopVideoInputEpoch=0;
        worker.setVideoInputOnly(false);
        session=null;sessionBrowser=null;leaseAddress=null;worker.requestCapture(false);
        if(privacy!=null)privacy.disable();
    }
    private synchronized void expire(){if(session!=null&&System.nanoTime()-seen>TimeUnit.SECONDS.toNanos(12))endSession();}
    private void tickLease(){
        synchronized(this){if(closed)return;expire();serviceDesktopVideo();servicePrivacy();}
        if(webRtcCheck!=null)webRtcCheck.expire();
        if(nativeVideoCheck!=null)nativeVideoCheck.tick();
    }
    NativeVideoCheck nativeVideoCheck(){return nativeVideoCheck;}
    private static boolean method(HttpExchange ex,String method)throws IOException{if(ex.getRequestMethod().equals(method))return true;ex.getResponseHeaders().set("Allow",method);respond(ex,405,Map.of("error","请求方法不支持"));return false;}
    private static void headers(HttpExchange ex){Headers h=ex.getResponseHeaders();h.set("Cache-Control","no-store");h.set("X-Content-Type-Options","nosniff");h.set("Referrer-Policy","no-referrer");h.set("X-Frame-Options","DENY");h.set("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");}
    private static void respond(HttpExchange ex,int status,Object value)throws IOException{byte[] bytes=Json.stringify(value).getBytes(StandardCharsets.UTF_8);ex.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");ex.sendResponseHeaders(status,bytes.length);ex.getResponseBody().write(bytes);}
    private void staticFile(HttpExchange ex,String path)throws IOException{
        if(!method(ex,"GET"))return;String name=switch(path){case "/","/index.html"->"index.html";case "/app.js"->"app.js";case "/desktop-video.js"->"desktop-video.js";case "/style.css"->"style.css";
            case "/webrtc-check.html","/webrtc-check.js","/webrtc-check.css"->privateAccount?path.substring(1):null;
            case "/native-video-check.html","/native-video-check.js","/native-video-check.css"->nativeVideoCheck!=null?path.substring(1):null;
            default->null;};
        if(name==null){respond(ex,404,Map.of("error","资源不存在"));return;}
        if(name.equals("index.html")&&desktopVideo!=null){
            Headers h=ex.getResponseHeaders();
            h.set("Permissions-Policy","camera=(), microphone=(), display-capture=()");
            h.set("Content-Security-Policy",h.getFirst("Content-Security-Policy")+"; media-src 'self' blob:");
        }
        if(name.startsWith("webrtc-check.")||name.startsWith("native-video-check.")){
            ex.getResponseHeaders().set("Permissions-Policy","camera=(), microphone=(), display-capture=()");
            ex.getResponseHeaders().set("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        }
        try(InputStream in=RemoteServer.class.getResourceAsStream("/web/"+name)){
            if(in==null){respond(ex,404,Map.of("error","资源未打包"));return;}
            byte[] b=in.readAllBytes();
            if(profile!=null&&name.equals("index.html")){
                // Only constant capability flags are exposed, never the phone, verifier or test code.
                String page=new String(b,StandardCharsets.UTF_8).replace("data-login=\"code\"","data-login=\"account\"");
                if(nativeVideoCheck!=null)page=page.replace("data-native-probe=\"off\"","data-native-probe=\"on\"");
                b=page.getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type",name.endsWith(".js")?"text/javascript; charset=utf-8":name.endsWith(".css")?"text/css; charset=utf-8":"text/html; charset=utf-8");
            ex.sendResponseHeaders(200,b.length);ex.getResponseBody().write(b);
        }
    }
    private Map<String,Object> status(){
        Map<String,Object> result;
        synchronized(worker){
            result=new LinkedHashMap<>(worker.status());
            result.putAll(worker.displayStatus(displaySelection));
        }
        NetworkBridge n=network;
        result.put("captureStarting",Boolean.FALSE.equals(result.get("captureHealthy"))&&captureStarting());
        result.put("privacy",privacyStatus());
        result.put("network",n!=null?n.status():networkError==null?Map.of("enabled",false,"state","offline"):Map.of("enabled",true,"state","failed","error",networkError));
        return result;
    }
    private static String randomToken(){byte[] b=new byte[24];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    void close(){
        synchronized(this){if(closed)return;closed=true;endSession();}
        if(webRtcCheck!=null)webRtcCheck.close();
        if(nativeVideoCheck!=null)nativeVideoCheck.close();
        if(desktopVideo!=null)desktopVideo.close();
        NetworkBridge n=network;if(n!=null)n.close();server.stop(0);leases.shutdownNow();worker.close();
        if(privacy!=null)privacy.close();
        if(server.getExecutor() instanceof ExecutorService es)es.shutdownNow();
    }
    private static Map<String,Integer> keys(){
        Map<String,Integer> m=new HashMap<>();for(int i=0;i<26;i++)m.put("Key"+(char)('A'+i),KeyEvent.VK_A+i);for(int i=0;i<10;i++)m.put("Digit"+i,KeyEvent.VK_0+i);for(int i=1;i<=12;i++)m.put("F"+i,KeyEvent.VK_F1+i-1);
        String[] names={"Enter","NumpadEnter","Escape","Backspace","Tab","Space","ArrowLeft","ArrowUp","ArrowRight","ArrowDown","Home","End","PageUp","PageDown","Delete","Insert","ShiftLeft","ShiftRight","ControlLeft","ControlRight","AltLeft","AltRight","MetaLeft","MetaRight","CapsLock","Minus","Equal","BracketLeft","BracketRight","Backslash","Semicolon","Quote","Comma","Period","Slash","Backquote"};
        int[] codes={KeyEvent.VK_ENTER,KeyEvent.VK_ENTER,KeyEvent.VK_ESCAPE,KeyEvent.VK_BACK_SPACE,KeyEvent.VK_TAB,KeyEvent.VK_SPACE,KeyEvent.VK_LEFT,KeyEvent.VK_UP,KeyEvent.VK_RIGHT,KeyEvent.VK_DOWN,KeyEvent.VK_HOME,KeyEvent.VK_END,KeyEvent.VK_PAGE_UP,KeyEvent.VK_PAGE_DOWN,KeyEvent.VK_DELETE,KeyEvent.VK_INSERT,KeyEvent.VK_SHIFT,KeyEvent.VK_SHIFT,KeyEvent.VK_CONTROL,KeyEvent.VK_CONTROL,KeyEvent.VK_ALT,KeyEvent.VK_ALT,KeyEvent.VK_WINDOWS,KeyEvent.VK_WINDOWS,KeyEvent.VK_CAPS_LOCK,KeyEvent.VK_MINUS,KeyEvent.VK_EQUALS,KeyEvent.VK_OPEN_BRACKET,KeyEvent.VK_CLOSE_BRACKET,KeyEvent.VK_BACK_SLASH,KeyEvent.VK_SEMICOLON,KeyEvent.VK_QUOTE,KeyEvent.VK_COMMA,KeyEvent.VK_PERIOD,KeyEvent.VK_SLASH,KeyEvent.VK_BACK_QUOTE};for(int i=0;i<names.length;i++)m.put(names[i],codes[i]);return Map.copyOf(m);
    }
}
