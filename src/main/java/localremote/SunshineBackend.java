package localremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** First fusion adapter: actual owned-process lifecycle and authenticated management, never fake stream readiness. */
final class SunshineBackend implements AutoCloseable {
    enum Phase { EMPTY, PREPARED, PROBING, VERIFIED, STARTING, PROCESS_RUNNING, STOPPING, STOPPED, CHANGING_DISPLAY, BLOCKED, FAILED, CLOSED }
    record Approval(String instanceId,String binarySha256,boolean startupProbeAccepted){}
    record Snapshot(Phase phase,boolean managedProcessAlive,boolean managementReady,boolean streamingStateKnown,
                    long ownedPid,int pairedDevices,boolean integrationVerified,String issue){}
    record CaptureLease(long owner,long session,long epoch) {}
    record PrivacyBinding(SunshineManagedProfile.Instance instance,CaptureLease capture) {
        SunshineAdminClient.PhysicalCapture scope(){return new SunshineAdminClient.PhysicalCapture(capture.session(),capture.epoch());}
    }
    record CanvasPick(SunshineManagedProfile.Instance instance,CaptureLease capture,String target) {}
    private record CaptureObservation(long revision,long requestedAt,CaptureLease lease,String canvasPick) {}
    @FunctionalInterface interface Launcher { SunshineOwnedProcess launch(SunshineManagedProfile.Instance instance,List<String> command)throws IOException; }
    private static final Set<String> REQUIRED=Set.of("managedMode","isolatedRuntimeRequired","skipsNvidiaPreferences",
            "disablesMdns","separateAdminLoopback","managedShutdownApi","refusesUnmanagedLaunch","videoOnly","startupProbeMayInitializeCapture");
    private final Launcher launcher;
    private final SunshineAdminClient admin;
    private final ExecutorService operations=Executors.newSingleThreadExecutor(WorkerBridge.daemon("sunshine-owned-operations"));
    private final ExecutorService management=Executors.newSingleThreadExecutor(WorkerBridge.daemon("sunshine-management-status"));
    private final ExecutorService deviceOperations=Executors.newSingleThreadExecutor(WorkerBridge.daemon("sunshine-device-operations"));
    private final ScheduledExecutorService watch=Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("sunshine-owned-watch"));
    private SunshineManagedProfile.Instance profile;
    private SunshineOwnedProcess owned,probe;
    private CompletableFuture<Snapshot> managementProbe;
    private CompletableFuture<CaptureLease> captureProbe;
    private CaptureObservation captureObservation;
    private static final long CAPTURE_OBSERVATION_NS=TimeUnit.MILLISECONDS.toNanos(1100);
    private Phase phase=Phase.EMPTY;
    private Set<String> verifiedCapabilities;
    private boolean managementReady,closed;
    private int paired=-1;
    private long revision;
    private String issue="not_configured";

    SunshineBackend(){this(SunshineOwnedProcess::launch,new SunshineAdminClient(SunshineSecretStore.windows()));}
    SunshineBackend(Launcher launcher,SunshineAdminClient admin){
        this.launcher=launcher;this.admin=admin;
        watch.scheduleWithFixedDelay(this::observeExit,100,100,TimeUnit.MILLISECONDS);
    }
    void configure(SunshineManagedProfile.Instance selected)throws IOException{
        selected.revalidate();
        synchronized(this){
            if(closed||busy()||alive())throw new IOException("先停止当前自有实例或等待操作完成。");
            profile=selected;verifiedCapabilities=null;managementReady=false;paired=-1;phase=Phase.PREPARED;issue="interface_not_verified";++revision;
        }
    }
    synchronized Snapshot status(){return snapshot();}
    synchronized SunshineManagedProfile.Instance profile(){return profile;}
    private boolean alive(){return owned!=null&&owned.process().isAlive();}
    private boolean busy(){return phase==Phase.PROBING||phase==Phase.STARTING||phase==Phase.STOPPING||phase==Phase.CHANGING_DISPLAY;}
    private Snapshot snapshot(){
        long pid=owned==null?0:owned.pid();
        return new Snapshot(phase,alive(),managementReady,physicalCapture()!=null,pid,paired,verifiedCapabilities!=null,issue);
    }
    private void approve(Approval approval,boolean capture)throws IOException{
        if(profile==null||approval==null||!profile.id().equals(approval.instanceId())
                ||!profile.executable().sha256().equals(approval.binarySha256()))throw new IOException("本次实例和程序未获得明确本机批准。");
        if(capture&&!approval.startupProbeAccepted())throw new IOException("启动会初始化显示/捕获与编码探测，需要单独本机确认。");
    }

    CompletableFuture<SunshineManagedProfile.Instance> changeDisplay(SunshineManagedProfile.Instance expected,String target)
            throws IOException {
        return changeDisplay(expected,target,null);
    }

    CompletableFuture<SunshineManagedProfile.Instance> changeDisplay(SunshineManagedProfile.Instance expected,
                                                                      SunshineManagedProfile.PhysicalDisplayChange change)
            throws IOException {
        return changeDisplay(expected,change.target(),change);
    }

    private synchronized CompletableFuture<SunshineManagedProfile.Instance> changeDisplay(
            SunshineManagedProfile.Instance expected,String target,SunshineManagedProfile.PhysicalDisplayChange change)
            throws IOException {
        if(closed||busy()||alive()||profile!=expected||expected==null)throw new IOException("须先停止同一个受控实例。");
        long ticket=++revision;
        var previousPhase=phase;
        phase=Phase.CHANGING_DISPLAY;
        issue="changing_display";
        return CompletableFuture.supplyAsync(()->{
            try{
                var updated=change==null?SunshineManagedProfile.changeDisplay(expected,target)
                        :SunshineManagedProfile.changePhysicalDisplay(expected,change);
                synchronized(this){
                    if(!current(ticket))throw new IOException("受控实例已更换。");
                    // The probe reports binary capabilities. The new revision still requires its own validated config.
                    if (verifiedCapabilities != null && (!expected.root().equals(updated.root())
                            || !expected.id().equals(updated.id()) || !expected.executable().equals(updated.executable())
                            || !expected.runtimeFiles().equals(updated.runtimeFiles())
                            || !supportsInstance(updated, verifiedCapabilities))) {
                        verifiedCapabilities = null;
                    }
                    profile=updated;
                    phase=verifiedCapabilities==null?Phase.PREPARED:Phase.VERIFIED;
                    issue=verifiedCapabilities==null?"interface_not_verified":"process_not_started";
                    managementReady=false;paired=-1;captureObservation=null;
                }
                return updated;
            }catch(IOException|RuntimeException failure){
                synchronized(this){if(current(ticket)){phase=previousPhase;issue="display_change_failed";}}
                throw new CompletionException(failure);
            }
        },operations);
    }
    CompletableFuture<Snapshot> verifyIntegration(Approval approval)throws IOException{
        final long ticket;final SunshineManagedProfile.Instance selected;
        synchronized(this){
            approve(approval,false);if(closed||busy()||alive())throw new IOException("当前不能探测接口。");
            ticket=++revision;selected=profile;phase=Phase.PROBING;issue="probing_reviewed_build";
        }
        return CompletableFuture.supplyAsync(()->{
            SunshineOwnedProcess child=null;
            try{
                selected.revalidate();
                synchronized(this){if(!current(ticket))return snapshot();}
                child=launcher.launch(selected,List.of(selected.executable().path().toString(),"--jrc-capabilities"));
                synchronized(this){if(!current(ticket)){child.process().destroyForcibly();return snapshot();}probe=child;}
                // Drain stdout on its own daemon so a wrong build cannot block on a full pipe before exit.
                final Process process=child.process();
                var reader=new java.util.concurrent.FutureTask<byte[]>(()->readBounded(process.getInputStream(),4097));
                WorkerBridge.daemon("sunshine-capabilities-reader").newThread(reader).start();
                byte[] bytes;
                try {
                    if(!process.waitFor(3,TimeUnit.SECONDS))throw new IOException("capability_timeout");
                    if(process.exitValue()!=0)throw new IOException("capability_failed");
                    bytes=reader.get(1,TimeUnit.SECONDS);
                } finally {
                    reader.cancel(true);
                }
                if(bytes.length==0||bytes.length>4096)throw new IOException("capability_size");
                for(byte b:bytes)if(b!=9&&b!=10&&b!=13&&(b<32||b>126))throw new IOException("capability_encoding");
                Map<String,Object> caps=Json.object(new String(bytes,StandardCharsets.US_ASCII));
                var features = new HashSet<String>();
                caps.forEach((name, value) -> {
                    if (Boolean.TRUE.equals(value)) features.add(name);
                });
                if(!Long.valueOf(1).equals(caps.get("integrationProtocol"))||!SunshineManagedProfile.SOURCE_COMMIT.equals(caps.get("sourceCommit"))
                        ||!features.containsAll(REQUIRED)||!supportsInstance(selected,features))
                    throw new IOException("capability_mismatch");
                synchronized(this){if(current(ticket)){verifiedCapabilities=Set.copyOf(features);phase=Phase.VERIFIED;issue="process_not_started";}return snapshot();}
            }catch(Exception failure){
                if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
                synchronized(this){if(current(ticket)){verifiedCapabilities=null;phase=Phase.BLOCKED;issue="managed_interface_unverified";}return snapshot();}
            }finally{
                if(child!=null){if(child.process().isAlive())child.process().destroyForcibly();child.close();}
                synchronized(this){if(probe==child)probe=null;}
            }
        },operations);
    }

    private static boolean supportsInstance(SunshineManagedProfile.Instance instance, Set<String> features) {
        return (instance.displayTarget().isEmpty() || features.contains("stableDisplayTarget"))
                && (!instance.combinedDisplays() || features.contains("directDisplayCanvas"))
                && (!instance.supportsPhysicalCaptureLease() || features.contains("physicalCaptureLease"))
                && (!instance.supportsManagedPrivacy() || features.contains("managedPrivacyRequests"))
                && (!instance.supportsCanvasPick() || features.contains("canvasPointSelection"))
                && (!instance.supportsDisplaySwitchReconnect() || features.contains("displaySwitchReconnect"))
                && (!instance.virtualDisplay() || !instance.supportsManagedPrivacy() || features.contains("virtualDisplayPrivacy"));
    }

    CompletableFuture<Snapshot> start(Approval approval)throws IOException{
        return start(approval, null);
    }

    CompletableFuture<Snapshot> start(Approval approval, SunshineManagedProfile.Instance expected)throws IOException{
        final long ticket;final SunshineManagedProfile.Instance selected;
        synchronized(this){
            approve(approval,true);
            if (expected != null && profile != expected) throw new IOException("当前受控实例已更换。");
            if(closed||busy()||alive()||verifiedCapabilities==null)throw new IOException("需要先核验受审核接口，并确认没有其他自有进程。");
            selected=profile;
            selected.requireLiveVirtualDisplay();
            ticket=++revision;phase=Phase.STARTING;issue="starting_owned_process";
        }
        return CompletableFuture.supplyAsync(()->{
            SunshineOwnedProcess child=null;
            try{
                selected.revalidate();
                synchronized(this){if(!current(ticket))return snapshot();}
                child=launcher.launch(selected,selected.command());
                synchronized(this){
                    if(!current(ticket)){child.process().destroyForcibly();child.close();return snapshot();}
                    owned=child;child=null;phase=Phase.PROCESS_RUNNING;managementReady=false;paired=-1;issue="management_not_verified";
                    return snapshot();
                }
            }catch(Exception failure){
                synchronized(this){if(current(ticket)){phase=Phase.FAILED;issue="owned_launch_failed";}return snapshot();}
            }finally{if(child!=null){if(child.process().isAlive())child.process().destroyForcibly();child.close();}}
        },operations);
    }
    synchronized CompletableFuture<Snapshot> probeManagement() throws IOException {
        if (closed || busy() || !alive()) throw new IOException("没有本管理器启动的运行实例。");
        if (managementProbe != null && !managementProbe.isDone()) return managementProbe;
        long ticket = revision;
        var selected = profile;
        var child = owned;
        managementProbe = CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                if (!current(ticket) || owned != child || !alive()) return snapshot();
            }
            try{
                var result=admin.probe(selected);
                synchronized(this){if(current(ticket)&&owned==child&&child.process().isAlive()){
                    managementReady=result.ready();paired=result.pairedDevices();issue="stream_state_unknown";
                }return snapshot();}
            }catch(Exception failed){synchronized(this){if(current(ticket)&&owned==child){managementReady=false;issue="management_not_verified";}return snapshot();}}
        }, management);
        return managementProbe;
    }

    synchronized CaptureLease physicalCapture() {
        CaptureObservation observed=captureObservation;
        return canProbePhysicalCapture()&&observed!=null&&observed.revision()==revision
                &&System.nanoTime()-observed.requestedAt()<CAPTURE_OBSERVATION_NS?observed.lease():null;
    }

    private boolean canProbePhysicalCapture() {
        return !closed&&phase==Phase.PROCESS_RUNNING&&managementReady&&alive()&&profile.supportsPhysicalCaptureLease();
    }

    synchronized CompletableFuture<CaptureLease> probePhysicalCapture() {
        if(!canProbePhysicalCapture())return CompletableFuture.completedFuture(null);
        if(captureProbe!=null&&!captureProbe.isDone())return captureProbe;
        long ticket=revision;
        var selected=profile;
        var child=owned;
        captureProbe=CompletableFuture.supplyAsync(()->{
            final long requestedAt=System.nanoTime();
            SunshineAdminClient.CaptureState state;
            try{state=admin.captureDetails(selected);}
            catch(IOException|RuntimeException failure){state=null;}
            synchronized(this){
                if(!current(ticket)||owned!=child||!canProbePhysicalCapture())return null;
                var capture=state==null?null:state.capture();
                var lease=capture==null?null:new CaptureLease(child.pid(),capture.session(),capture.epoch());
                captureObservation=new CaptureObservation(ticket,requestedAt,lease,lease==null?"":state.canvasPick());
                return physicalCapture();
            }
        },management);
        return captureProbe;
    }

    synchronized PrivacyBinding privacyBinding() {
        var capture=physicalCapture();
        return capture!=null&&profile.supportsManagedPrivacy()?new PrivacyBinding(profile,capture):null;
    }

    synchronized CanvasPick canvasPick(){
        var capture=physicalCapture();
        return capture==null||captureObservation.canvasPick().isEmpty()?null:
                new CanvasPick(profile,capture,captureObservation.canvasPick());
    }

    private synchronized boolean ownsCanvasPick(CanvasPick pick){
        return canProbePhysicalCapture()&&profile==pick.instance()&&owned.pid()==pick.capture().owner();
    }

    boolean confirmCanvasPick(CanvasPick pick)throws IOException{
        if(!ownsCanvasPick(pick))return false;
        var state=admin.captureDetails(pick.instance());
        var capture=state.capture();
        return ownsCanvasPick(pick)&&capture!=null&&capture.session()==pick.capture().session()
                &&capture.epoch()==pick.capture().epoch()&&state.canvasPick().equals(pick.target());
    }

    private synchronized boolean ownsPrivacyBinding(PrivacyBinding binding) {
        return !closed&&alive()&&profile==binding.instance()&&owned.pid()==binding.capture().owner();
    }

    private synchronized boolean runningPrivacyBinding(PrivacyBinding binding) {
        return canProbePhysicalCapture()&&ownsPrivacyBinding(binding);
    }

    long authorizePrivacy(PrivacyBinding binding)throws IOException {
        if(!runningPrivacyBinding(binding))throw new IOException("本机串流实例已更换。");
        return admin.privacyAuthorization(binding.instance(),binding.scope(),0);
    }

    SunshineAdminClient.PrivacyState privacyState(PrivacyBinding binding)throws IOException {
        if(!runningPrivacyBinding(binding))return null;
        var state=admin.captureState(binding.instance());
        return runningPrivacyBinding(binding)&&binding.scope().equals(state.capture())?state:null;
    }

    void revokePrivacy(PrivacyBinding binding,long grant)throws IOException {
        if(ownsPrivacyBinding(binding))admin.privacyAuthorization(binding.instance(),binding.scope(),grant);
    }
    void reportPrivacy(PrivacyBinding binding,long grant,long request,String phase)throws IOException{
        if(runningPrivacyBinding(binding))admin.reportPrivacy(binding.instance(),binding.scope(),grant,request,phase);
    }

    CompletableFuture<SunshineAdminClient.Devices> devices() throws IOException {
        return manageDevices(admin::devices);
    }

    CompletableFuture<SunshineAdminClient.Client> approvePairing(String pairingId, char[] pin, String name) throws IOException {
        return manageDevices(instance -> {
            try {
                return admin.approvePairing(instance, pairingId, pin, name);
            } finally {
                java.util.Arrays.fill(pin, '\0');
            }
        });
    }

    CompletableFuture<Void> declinePairing(String pairingId) throws IOException {
        return manageDevices(instance -> { admin.declinePairing(instance, pairingId); return null; });
    }

    CompletableFuture<Void> revoke(String clientId) throws IOException {
        return manageDevices(instance -> { admin.revoke(instance, clientId); return null; });
    }

    @FunctionalInterface
    private interface DeviceOperation<T> {
        T run(SunshineManagedProfile.Instance instance) throws IOException;
    }

    private synchronized <T> CompletableFuture<T> manageDevices(DeviceOperation<T> action) throws IOException {
        if (closed || busy() || !alive() || !managementReady) throw new IOException("本机受控实例尚未就绪。");
        var selected = profile;
        long ticket = revision;
        return CompletableFuture.supplyAsync(() -> {
            try {
                requireDeviceRevision(ticket);
                T result = action.run(selected);
                requireDeviceRevision(ticket);
                return result;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, deviceOperations);
    }

    private synchronized void requireDeviceRevision(long ticket) throws IOException {
        if (!current(ticket) || busy() || !alive()) throw new IOException("受控实例已停止或更换。");
    }
    CompletableFuture<Snapshot> stop()throws IOException{
        return stop(false);
    }
    CompletableFuture<Snapshot> stopForDisplaySwitch()throws IOException{
        return stop(true);
    }
    private CompletableFuture<Snapshot> stop(boolean switchingDisplay)throws IOException{
        final long ticket;final SunshineManagedProfile.Instance selected;final SunshineOwnedProcess child;
        synchronized(this){
            if(closed)throw new IOException("管理器已关闭。");
            if(probe!=null){++revision;probe.process().destroyForcibly();probe.close();probe=null;phase=Phase.STOPPED;issue="stopped";return CompletableFuture.completedFuture(snapshot());}
            if(!alive()){
                ++revision;if(owned!=null){owned.close();owned=null;}phase=Phase.STOPPED;managementReady=false;issue="stopped";
                return CompletableFuture.completedFuture(snapshot());
            }
            if(phase==Phase.STOPPING)throw new IOException("停止请求正在执行。");
            child=owned;selected=profile;ticket=++revision;phase=Phase.STOPPING;issue="shutdown_requested";
        }
        return CompletableFuture.supplyAsync(()->{
            try{
                admin.requestShutdown(selected,switchingDisplay);
                if(!child.process().waitFor(4,TimeUnit.SECONDS))throw new IOException("shutdown_not_observed");
            }catch(Exception notConfirmed){
                if(notConfirmed instanceof InterruptedException)Thread.currentThread().interrupt();
                synchronized(this){if(current(ticket)&&owned==child&&child.process().isAlive()){
                    phase=Phase.PROCESS_RUNNING;issue="graceful_stop_not_confirmed";managementReady=false;return snapshot();
                }}
            }
            synchronized(this){if(current(ticket)&&owned==child&&!child.process().isAlive())markExited("stopped");return snapshot();}
        },operations);
    }
    CompletableFuture<Snapshot> forceStop(Approval approval)throws IOException{
        final long ticket;final SunshineOwnedProcess child;
        synchronized(this){
            approve(approval,false);if(closed||!alive())return CompletableFuture.completedFuture(snapshot());
            ticket=++revision;child=owned;phase=Phase.STOPPING;issue="explicit_force_stop";
        }
        return CompletableFuture.supplyAsync(()->{
            child.process().destroyForcibly();child.close();
            try{child.process().waitFor(2,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            synchronized(this){
                if(current(ticket)&&owned==child){
                    if(!child.process().isAlive())markExited("forced_stop_observed");
                    else{phase=Phase.FAILED;issue="force_stop_not_observed";}
                }return snapshot();
            }
        },operations);
    }
    private boolean current(long ticket){return !closed&&revision==ticket;}
    private synchronized void observeExit(){
        if(owned!=null&&!owned.process().isAlive())markExited(phase==Phase.STOPPING?"stopped":"owned_process_exited");
    }
    private void markExited(String reason){
        if(owned!=null){owned.close();owned=null;}
        managementReady=false;captureObservation=null;paired=-1;phase=Phase.STOPPED;issue=reason;
    }
    /** Refuses to hide a live owned process. The local UI must request normal/explicit-force stop first. */
    @Override public synchronized void close(){
        if(closed)return;
        if(alive()||busy())throw new IllegalStateException("请先停止此实例，不能关闭后遗留未知进程。");
        closed=true;++revision;phase=Phase.CLOSED;watch.shutdownNow();operations.shutdownNow();
        management.shutdownNow();
        deviceOperations.shutdown();
        if (managementProbe != null) managementProbe.cancel(false);
        if (captureProbe != null) captureProbe.cancel(false);
    }
    private static byte[] readBounded(InputStream in,int max)throws IOException{
        var out=new ByteArrayOutputStream();byte[] buffer=new byte[512];
        for(int n;(n=in.read(buffer))!=-1;){if(out.size()+n>max)throw new IOException("capability_size");out.write(buffer,0,n);}
        return out.toByteArray();
    }
}
