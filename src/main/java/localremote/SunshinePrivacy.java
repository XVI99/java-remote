package localremote;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Local authorization and curtain lifecycle for one reviewed native capture and media session. */
final class SunshinePrivacy implements AutoCloseable {
    record View(boolean canAuthorize,boolean canRevoke,PrivacyController.Phase phase,String message) {}

    private final SunshineBackend backend;
    private final PrivacyController.Launcher guardLauncher;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("sunshine-privacy"));
    private Attempt active;
    private PrivacyController retiring;
    private long revision;
    private SunshineAdminClient.PhysicalCapture attemptedScope, blockedScope;
    private int automaticAttempts;
    private long retryAt;
    private boolean authorizing,closed;
    private String message="等待已配对设备的固定显示源串流";

    private static final class Attempt {
        final SunshineBackend.PrivacyBinding binding;
        final long grant;
        final WorkerBridge.PrivacyFeed feed;
        final PrivacyController guard;
        long appliedRequest;
        long reportedAt;
        String reportedPhase="";

        Attempt(SunshineBackend.PrivacyBinding binding,long grant,WorkerBridge.PrivacyFeed feed,PrivacyController guard){
            this.binding=binding;
            this.grant=grant;
            this.feed=feed;
            this.guard=guard;
        }
    }

    SunshinePrivacy(SunshineBackend backend){this(backend,null);}

    SunshinePrivacy(SunshineBackend backend,PrivacyController.Launcher guardLauncher){
        this.backend=backend;
        this.guardLauncher=guardLauncher;
        worker.scheduleWithFixedDelay(this::poll,0,250,TimeUnit.MILLISECONDS);
    }

    synchronized View view(){
        var attempt=active;
        var guard=attempt!=null?attempt.guard:retiring;
        var phase=guard==null?PrivacyController.Phase.OFF:guard.view().phase();
        boolean ready=backend.privacyBinding()!=null;
        boolean canAuthorize=!closed&&!authorizing&&attempt==null&&!phase.mayHaveCover()&&ready;
        String label=attempt==null?(phase.mayHaveCover()?"正在恢复本机显示":message):switch(phase){
            case OFF -> "已授权本次串流。F7 请求开启，Shift+F7 关闭";
            case STARTING -> "正在校验全部物理屏的遮罩";
            case ON -> "防窥已开启。Ctrl+Alt+Shift+F9 本机紧急解除";
            case STOPPING -> "正在恢复本机显示";
            case FAILED -> "防窥验证失败，正在撤销授权";
        };
        return new View(canAuthorize,!closed&&(authorizing||attempt!=null),phase,label);
    }

    // An asynchronous request is not a grant. Retry only initial setup
    // failures, never a local revoke, emergency release or failed cover.
    synchronized void authorizeForCurrentCapture(){
        var binding=backend.privacyBinding();
        if (binding==null || closed || active!=null || authorizing) return;
        var scope=binding.scope();
        if (scope.equals(blockedScope)) return;
        if (!scope.equals(attemptedScope)) {
            attemptedScope=scope;
            automaticAttempts=0;
            retryAt=0;
        }
        long now=System.nanoTime();
        if (automaticAttempts>=3 || (automaticAttempts>0 && now-retryAt<0)) return;
        if (authorize()) {
            automaticAttempts++;
            retryAt=now+TimeUnit.SECONDS.toNanos(automaticAttempts*3L);
        }
    }

    synchronized boolean authorize(){
        if(!view().canAuthorize())return false;
        var binding=backend.privacyBinding();
        if(binding==null)return false;
        long ticket=++revision;
        authorizing=true;
        message="正在确认本次串流的防窥授权";
        worker.execute(()->completeAuthorization(binding,ticket));
        return true;
    }

    private void completeAuthorization(SunshineBackend.PrivacyBinding binding,long ticket){
        long grant=0;
        try{
            int session=InteractiveDesktopCheck.requireUnlockedDefault();
            var virtual=binding.instance().virtualDisplay()
                    ?VirtualDisplayBinding.parse(binding.instance().displayTarget()):null;
            var displays=virtual==null?Win32DisplayTopology.inspect():Win32DisplayTopology.inspectWithAdapters();
            var physical=virtual==null?displays:Win32DisplayTopology.privacyPhysicalOutputs(displays,virtual);
            if(physical.isEmpty()||physical.size()>2||physical.stream().anyMatch(output->
                    output.kind()!=Win32DisplayTopology.Kind.PHYSICAL||output.rotation()!=1)){
                throw new IOException("当前需要一块或两块无旋转的物理屏");
            }
            if(virtual!=null&&!virtual.isLive())throw new IOException("超级屏捕获授权已结束");
            var primary=physical.stream().map(Win32DisplayTopology.Output::desktop)
                    .filter(NativeDisplays.Display::primary).findFirst().orElseThrow(()->new IOException("没有确认主屏"));
            String proof=Win32DisplayTopology.privacyTopologyProof(displays);
            if(session!=InteractiveDesktopCheck.requireUnlockedDefault())throw new IOException("Windows 控制台会话已更换");
            synchronized(this){if(closed||ticket!=revision)return;}
            grant=backend.authorizePrivacy(binding);
            synchronized(this){
                if(closed||ticket!=revision)return;
                var guard=guardLauncher==null?new PrivacyController(true):new PrivacyController(guardLauncher);
                active=new Attempt(binding,grant,new WorkerBridge.PrivacyFeed(grant,primary.width(),primary.height(),virtual,proof),guard);
                blockedScope=binding.scope();
                grant=0;
                authorizing=false;
            }
        }catch(IOException|Win32DisplayTopology.Unverified|RuntimeException failure){
            synchronized(this){
                if(ticket==revision){authorizing=false;message="防窥授权失败，请核对显示器和当前串流";}
            }
        }finally{
            if(grant!=0)revokeNative(binding,grant);
        }
    }

    private void poll(){
        Attempt observed;
        synchronized(this){
            observed=active;
            if(closed||observed==null)return;
        }
        SunshineAdminClient.PrivacyState live;
        try{live=backend.privacyState(observed.binding);}
        catch(IOException|RuntimeException lost){live=null;}
        synchronized(this){
            if(closed||observed!=active)return;
            var guard=observed.guard;
            var view=guard.view();
            if("local_exit".equals(view.reason())){
                withdraw("已在本机紧急解除，重新开启需再次授权");
            }else if(view.phase()==PrivacyController.Phase.FAILED){
                withdraw("防窥已解除 · "+guardFailure(view.reason()));
            }else if(live==null||live.grant()!=observed.grant||live.request()<observed.appliedRequest){
                withdraw("串流已断开或显示源已变化，防窥已解除");
            }else if(live.request()>observed.appliedRequest){
                if(!live.enabled()){
                    observed.appliedRequest=live.request();
                    guard.disable();
                }else if(view.phase()!=PrivacyController.Phase.STOPPING){
                    observed.appliedRequest=live.request();
                    guard.enable(observed.feed);
                    guard.sustain(observed.feed);
                }
            }else if(live.enabled()){
                guard.sustain(observed.feed);
            }
        }
        String phase;
        long request;
        synchronized(this){
            if(closed||active!=observed)return;
            phase=observed.guard.view().phase().name().toLowerCase(java.util.Locale.ROOT);
            if(System.nanoTime()-observed.reportedAt<TimeUnit.SECONDS.toNanos(1)&&phase.equals(observed.reportedPhase))return;
            request=observed.appliedRequest;
        }
        try{
            backend.reportPrivacy(observed.binding,observed.grant,request,phase);
            synchronized(this){observed.reportedAt=System.nanoTime();observed.reportedPhase=phase;}
        }catch(IOException|RuntimeException unavailable){/* A stale/missing acknowledgement is presented as unknown, never as enabled. */}
    }

    synchronized void revoke(){
        var binding=backend.privacyBinding();
        if (binding!=null) blockedScope=binding.scope();
        withdraw("已撤销本次防窥授权");
    }

    private void withdraw(String reason){
        ++revision;
        authorizing=false;
        message=reason;
        var previous=active;
        active=null;
        if(previous==null)return;
        // Release local covers immediately. The independent guard's lease is a backstop for stalled IO.
        previous.guard.setHostAllowed(false);
        retiring=previous.guard;
        worker.execute(()->{
            previous.guard.close();
            revokeNative(previous.binding,previous.grant);
        });
    }

    private void revokeNative(SunshineBackend.PrivacyBinding binding,long grant){
        try{backend.revokePrivacy(binding,grant);}
        catch(IOException|RuntimeException unavailable){/* Local authorization and its guard have already ended. */}
    }

    private static String guardFailure(String reason){
        return switch(reason){
            case "display_unsupported","topology_changed" -> "显示器布局不支持或已变化";
            case "capture_check" -> "遮罩排除验证未通过";
            case "hotkey" -> "本机紧急解除快捷键不可用";
            case "timeout","capture_lost" -> "串流已失联";
            default -> "遮罩守护不可用";
        };
    }

    @Override public synchronized void close(){
        if(closed)return;
        withdraw("防窥已关闭");
        closed=true;
        worker.shutdown();
    }
}
