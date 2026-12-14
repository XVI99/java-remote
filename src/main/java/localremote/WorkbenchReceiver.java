package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Owns the local capture service. No management call or desktop probe runs on the UI pipe. */
final class WorkbenchReceiver implements AutoCloseable {
    record View(boolean starting, boolean online, boolean running, String message, int port,
                List<Map<String,String>> pending, List<Map<String,String>> paired) {
        static View idle(String message) { return new View(false,false,false,message,47989,List.of(),List.of()); }
    }
    private record Target(String scope, AccountPeers peers, FileTransfers transfers, ControlPairHistory history) {}
    private final SunshineBackend backend=new SunshineBackend();
    private final SunshinePrivacy privacy=new SunshinePrivacy(backend);
    private final java.util.concurrent.ExecutorService worker=Executors.newSingleThreadExecutor(WorkerBridge.daemon("local-receiver"));
    private final Path application, profiles, accountDirectory;
    private volatile Target target;
    private volatile View view=View.idle("");
    // Only the single receiver worker mutates the host identity and checks.
    private SunshineManagedProfile.Instance instance;
    private String hostFingerprint;
    private Target installedOwner;
    private long nextOnlineAttempt, nextEndpointCheck;
    private boolean endpointsReady;
    private boolean refreshing;
    private volatile boolean screenBusy, driverReady;
    private volatile String screenMessage="";
    private volatile VirtualDisplayBroker screen;
    private boolean checkedDriver;
    private final ScreenTimeout screenTimeout=new ScreenTimeout();

    // Only successful capture queries count as idle. A failed poll must never
    // disconnect an active viewer. Allow time for display changes/reconnection.
    static final class ScreenTimeout {
        private long idleSince;
        private boolean used, idle;
        void begin(long now) { idleSince=now; used=false; idle=true; }
        boolean expired(boolean streaming, long now) {
            if (streaming) { used=true; idle=false; return false; }
            if (!idle) { idleSince=now; idle=true; }
            return now-idleSince>=TimeUnit.MINUTES.toNanos(used?1:10);
        }
    }

    Map<String,Object> screenView() {
        return Map.of("busy",screenBusy,"active",screen!=null,"ready",driverReady,"message",screenMessage);
    }

    private long lastTabletScreen;
    private synchronized String requestTabletScreen(AccountPeers.ScreenAccess access)throws IOException{
        if(target==null || target.peers()!=access.owner())throw new IOException();
        access.check();
        if(screenBusy)return "busy";
        if(screen!=null)return "active";
        if(!driverReady)return "driver";
        long now=System.nanoTime();
        if(lastTabletScreen!=0 && now-lastTabletScreen<TimeUnit.SECONDS.toNanos(30))return "busy";
        lastTabletScreen=now;
        // The peer can request only a preinstalled tablet preset. Windows
        // still owns driver selection, local UAC approval and screen teardown.
        screenCommand("screen-on","tablet","",access);
        return "pending";
    }

    // Never block the workbench IPC reader on a UAC dialog or driver install.
    synchronized void screenCommand(String command,String preset,String archive) throws IOException {
        screenCommand(command,preset,archive,null);
    }
    private void screenCommand(String command,String preset,String archive,AccountPeers.ScreenAccess access) throws IOException {
        var owner=target;
        if (owner==null || screenBusy) throw new IOException("请等待本机接收服务就绪。");
        screenBusy=true;
        screenMessage="正在处理超级屏请求…";
        worker.execute(()->{
            try {
                if (owner!=target) return;
                if(access!=null)access.check();
                switch(command) {
                    case "screen-driver" -> {
                        var uri=java.net.URI.create(archive);
                        if (screen!=null || !"file".equalsIgnoreCase(uri.getScheme()) || uri.getAuthority()!=null)
                            throw new IOException("请选择本地驱动 ZIP。");
                        VirtualDisplayBroker.importDriver(Path.of(uri));
                        driverReady=true;
                        screenMessage="驱动已核验，可开启超级屏。";
                    }
                    case "screen-on" -> openScreen(owner,preset);
                    case "screen-off" -> {
                        if (screen!=null) closeScreen(owner);
                    }
                    default -> throw new IOException("无效的超级屏请求。");
                }
            } catch (Exception failure) {
                driverReady=VirtualDisplayPackage.detect()==VirtualDisplayPackage.State.REVIEWED;
                screenMessage=failure instanceof IOException io && io.getMessage()!=null ? io.getMessage()
                        : "超级屏操作失败，请检查驱动和接收服务。";
            } finally { screenBusy=false; }
        });
    }

    private void requireIdleHost(Target owner) throws IOException {
        if (owner!=target || instance==null || instance.virtualDisplay() || !instance.supportsVirtualDisplay()
                || !instance.supportsPhysicalCaptureLease() || !backend.status().managementReady())
            throw new IOException("本机接收服务尚未就绪。");
        if (new SunshineAdminClient(SunshineSecretStore.windows()).physicalCapture(instance)!=null)
            throw new IOException("请先结束当前串流，再开启超级屏。");
    }

    private void openScreen(Target owner,String preset)throws Exception {
        var mode=Win32DisplayTopology.Mode.superScreen(preset);
        if (screen!=null) throw new IOException("超级屏已开启。");
        requireIdleHost(owner);
        screenMessage="正在等待 Windows 确认并创建扩展桌面…";
        var lease=VirtualDisplayBroker.open(preset);
        try {
            requireIdleHost(owner);
            restartForDisplay(owner);
            instance=SunshineManagedProfile.changeDisplay(instance,lease.target().selection());
            screen=lease;
            start(owner);
            if (owner!=target) throw new IOException("登录状态已改变。");
            screenTimeout.begin(System.nanoTime());
            screenMessage="已开启 · "+mode.width()+" × "+mode.height()+" · 60 Hz";
        } catch(Exception failure) {
            if(screen==lease) closeScreen(owner);
            else lease.close();
            throw failure;
        }
    }

    private void restartForDisplay(Target owner)throws Exception {
        publish(owner,false,"正在切换本机显示源…",null);
        endpointsReady=false;
        nextOnlineAttempt=nextEndpointCheck=0;
        hostFingerprint=null;
        stopCapture();
    }

    private void closeScreen(Target owner)throws Exception {
        restartForDisplay(owner);
        releaseScreen();
    }

    private void releaseScreen() throws IOException {
        var prior=screen;
        if(prior==null)return;
        try { prior.close(); }
        finally {
            screen=null;
            screenMessage="超级屏已关闭，正在恢复原显示源。";
        }
        restoreDisplay();
    }

    private void restoreDisplay() throws IOException {
        if(instance==null || !instance.virtualDisplay() || screen!=null)return;
        SunshineManagedProfile.verifyRetiredVirtualDisplay(instance);
        if (instance.physicalFallback().isEmpty()) throw new IOException("未找到原显示源。");
        instance=SunshineManagedProfile.changeDisplay(instance,instance.physicalFallback());
        screenMessage="已恢复原显示源。";
    }

    WorkbenchReceiver(Path application,Path profiles,Path accountDirectory) {
        this.application=application;
        this.profiles=profiles;
        this.accountDirectory=accountDirectory;
    }

    View view() {return view;}
    SunshinePrivacy.View privacyView(){return privacy.view();}
    private volatile boolean receivingStream;
    boolean receivingStream(){return receivingStream;}
    boolean capturing(){
        try{return backend.probePhysicalCapture().get(2,TimeUnit.SECONDS)!=null;}
        catch(Exception unavailable){return false;}
    }

    synchronized void refresh(String scope, AccountPeers peers, FileTransfers transfers) {
        if (!peers.receiving()) return;
        if (target==null || target.peers()!=peers) {
            var history=new ControlPairHistory(accountDirectory,scope,SunshineSecretStore.windows());
            peers.controlHistory(history);
            peers.screenRequest(this::requestTabletScreen);
            target=new Target(scope,peers,transfers,history);
            view=new View(true,false,false,"正在启动本机接收服务…",47989,List.of(),List.of());
        }
        if (refreshing) return;
        var owner=target;
        refreshing=true;
        worker.execute(()->{
            try {
                if (owner==target) probe(owner);
            } catch (Exception unavailable) {
                endpointsReady=false;
                nextEndpointCheck=0;
                publish(owner,false,unavailable instanceof IOException io && io.getMessage()!=null
                        ? io.getMessage() : "本机接收服务尚未就绪，正在重试。",null);
            } finally {
                synchronized(this){refreshing=false;}
            }
        });
    }

    private synchronized void publish(Target owner, boolean online, String message, SunshineAdminClient.Devices clients) {
        if (owner!=target) return;
        int port=instance==null?47989:instance.port();
        owner.peers().advertise(port, online?hostFingerprint:null);
        owner.peers().pairedSenders(online && clients!=null ? clients.clients() : List.of());
        view=new View(false,online,backend.status().managedProcessAlive(),message,port,
                clients==null?List.of():clients.pending().stream().map(p->Map.of("id",p.id(),"name",p.name())).toList(),
                clients==null?List.of():clients.clients().stream().map(p->Map.of("id",p.id(),"name",p.name())).toList());
    }

    private void probe(Target owner)throws Exception {
        if(!checkedDriver) {
            driverReady=VirtualDisplayPackage.detect()==VirtualDisplayPackage.State.REVIEWED;
            checkedDriver=true;
        }
        long now=System.currentTimeMillis();
        var peers=owner.peers();
        if (installedOwner!=null && installedOwner!=owner) {
            stopOwned();
            instance=null;
            installedOwner=null;
        }
        if (screen!=null && (!backend.status().managedProcessAlive() || !screen.target().isLive())) {
            closeScreen(owner);
        }
        if (!backend.status().managedProcessAlive()) {
            hostFingerprint=null;
            endpointsReady=false;
            nextEndpointCheck=0;
            if (now<nextOnlineAttempt && nextOnlineAttempt-now<=15_000) return;
            nextOnlineAttempt=now+15_000;
            installedOwner=owner;
            start(owner);
        }
        if (owner!=target) return;
        backend.probeManagement().get(4,TimeUnit.SECONDS);
        if (!backend.status().managementReady()) {
            publish(owner,false,"本机接收服务正在准备，仍可连接其他设备。",null);
            return;
        }
        if (hostFingerprint==null) {
            Path scopeFile=instance.root().resolve("config/account-scope.txt");
            if (!Files.isRegularFile(scopeFile) || !Files.readString(scopeFile).equals(owner.scope())) {
                revokeClients();
                Files.writeString(scopeFile,owner.scope());
                SunshineManagedProfile.secureNew(scopeFile);
            }
            var factory=java.security.cert.CertificateFactory.getInstance("X.509");
            try(var input=Files.newInputStream(instance.certificate())) {
                hostFingerprint=UserAccount.hexHash(factory.generateCertificate(input).getEncoded());
            }
        }
        if (owner!=target) return;
        if (now>=nextEndpointCheck || nextEndpointCheck-now>15_000) {
            endpointsReady=listening(peers.address(),peers.listeningPort()) && listening(peers.address(),instance.port());
            nextEndpointCheck=now+(endpointsReady?15_000:2_000);
        }
        if (!endpointsReady) {
            publish(owner,false,"本机接收端口未就绪，正在重试。仍可连接其他设备。",null);
            return;
        }
        boolean streaming=backend.probePhysicalCapture().get(2,TimeUnit.SECONDS)!=null;
        if (owner==target) receivingStream=streaming;
        if (streaming && owner.transfers()!=null) owner.transfers().hostActive();
        if (screen!=null && screenTimeout.expired(streaming,System.nanoTime())) {
            if (new SunshineAdminClient(SunshineSecretStore.windows()).physicalCapture(instance)==null) {
                closeScreen(owner);
                return;
            }
            screenTimeout.expired(true,System.nanoTime());
        }
        if (owner!=target) return;
        var pick=backend.canvasPick();
        if (pick!=null) {
            var changed=SunshineDisplaySwitch.applyPick(backend,privacy,pick,null);
            if (changed!=null) instance=changed.instance();
        }
        if (owner!=target) return;
        privacy.authorizeForCurrentCapture();
        var clients=backend.devices().get(4,TimeUnit.SECONDS);
        if (owner!=target) return;
        if(approveAccountPairings(peers,clients,owner.history())){
            if(owner!=target)return;
            // The pre-approval snapshot lacks the new control certificate. Use
            // a fresh local admin response before serving the first file page.
            clients=backend.devices().get(4,TimeUnit.SECONDS);
        }
        if(owner!=target)return;
        owner.history().observe(clients.clients());
        publish(owner,true,owner.history().unavailable()?ControlPairHistory.WARNING:"已登录 · 本机在线",clients);
    }

    private void revokeClients()throws Exception {
        for (var client:backend.devices().get(4,TimeUnit.SECONDS).clients())
            backend.revoke(client.id()).get(5,TimeUnit.SECONDS);
    }

    // Cancellation is immediate for the UI and the permission check. All
    // older host operations must drain before the next identity can start.
    synchronized void detach(boolean logout) {
        var old=target;
        target=null;
        receivingStream=false;
        if(old!=null)old.peers().pairedSenders(List.of());
        view=View.idle("");
        privacy.revoke();
        if (old==null && !logout) return;
        worker.execute(()->{
            if (logout && instance!=null) {
                // If revocation has to be retried, the next startup cannot
                // use this profile until the old certificates are cleared.
                try {Files.deleteIfExists(instance.root().resolve("config/account-scope.txt"));}
                catch (IOException ignored) { /* Revocation is also attempted below. */ }
                if (backend.status().managementReady()) {
                    try {revokeClients();}
                    catch(Exception unavailable) { reportCleanup("部分配对权限未能确认撤销，下次启动时重试。"); }
                }
            }
            try {
                stopOwned();
                instance=null;
                installedOwner=null;
            } catch(Exception unavailable) {
                reportCleanup("本机接收服务仍在停止，请检查本机状态。");
            }
            hostFingerprint=null;
            nextEndpointCheck=nextOnlineAttempt=0;
            endpointsReady=false;
        });
    }

    private synchronized void reportCleanup(String message) {
        if (target==null) view=View.idle(message);
    }

    private void stopOwned()throws Exception {
        try { stopCapture(); }
        finally { releaseScreen(); }
    }

    private void stopCapture()throws Exception {
        SunshineDisplaySwitch.revokePrivacy(privacy);
        if (backend.status().managedProcessAlive() && backend.stop().get(8,TimeUnit.SECONDS).managedProcessAlive()
                && backend.forceStop(approval()).get(5,TimeUnit.SECONDS).managedProcessAlive())
            throw new IOException("本机接收服务未能停止。");
    }

    void command(String command, String id, String pin)throws Exception {
        if ("privacy-off".equals(command)) {privacy.revoke();return;}
        var owner=target;
        if(owner==null)throw new IOException("本机接收服务尚未就绪。");
        worker.submit(()->{
            if (owner!=target) throw new IOException("连接状态已更改。");
            switch(command) {
                case "stop" -> {stopOwned();publish(owner,false,"本机访问已关闭",null);}
                case "approve" -> {
                    char[] code=pin.toCharArray();
                    try {backend.approvePairing(id,code,"已配对设备").get(15,TimeUnit.SECONDS);}
                    finally {java.util.Arrays.fill(code,'\0');}
                }
                case "decline" -> backend.declinePairing(id).get(5,TimeUnit.SECONDS);
                case "revoke" -> {
                    owner.peers().pairedSenders(List.of());
                    backend.revoke(id).get(5,TimeUnit.SECONDS);
                }
                case "privacy-on" -> {
                    backend.probePhysicalCapture().get(3,TimeUnit.SECONDS);
                    if(!privacy.authorize())throw new IOException("请先建立串流，再授权本次防窥。");
                }
                default -> throw new IOException("无法识别本机操作。");
            }
            return null;
        }).get(20,TimeUnit.SECONDS);
    }

    @Override public void close() {
        detach(false);
        worker.shutdown();
        try {
            if (!worker.awaitTermination(16,TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) {worker.shutdownNow();Thread.currentThread().interrupt();}
        privacy.close();
        backend.close();
    }

    // Local listener check only. It cannot establish whether another PC can pass its firewall.
    private static boolean listening(String address,int port) {
        try (var socket = new java.net.Socket(java.net.Proxy.NO_PROXY)) {
            socket.connect(new java.net.InetSocketAddress(address, port), 500);
            return true;
        } catch (IOException unavailable) { return false; }
    }
    private boolean approveAccountPairings(AccountPeers peers,SunshineAdminClient.Devices clients,ControlPairHistory history)throws Exception{
        boolean changed=false;
        var pending=clients.pending();
        for(var intent:peers.pending())for(var request:pending){
            if(request.address().equals(intent.address())&&request.certificate().equals(intent.certificate())){
                // Consume first: one authenticated intent can approve exactly one native request.
                if(!peers.consumed(intent))continue;char[] pin=intent.pin().toCharArray();
                try{backend.approvePairing(request.id(),pin,intent.name()).get(15,TimeUnit.SECONDS);}
                finally{java.util.Arrays.fill(pin,'\0');}
                history.approved(intent.certificate(),intent.deviceId());
                changed=true;
                break;
            }
        }
        return changed;
    }

    private void start(Target owner) throws Exception {
        if (backend.status().managedProcessAlive()) throw new IOException("本机访问已开启。");
        String address=owner.peers().address();
        int port=47989;
        // Each credential set owns its own host identity and paired certificates.
        var pointer = accountDirectory.resolve("profile-"+owner.scope()+".txt");
        if (instance == null && Files.isRegularFile(pointer)) {
            String directory = Files.readString(pointer).strip();
            if (!directory.matches("[a-f0-9-]{36}")) throw new IOException("本机访问记录无效。");
            instance = SunshineManagedProfile.load(profiles.resolve(directory));
        }
        // A previous helper may have exited while the profile pointed to a
        // short-lived VDD. Never start capture against a stale display token.
        restoreDisplay();
        var bundled = SunshineManagedProfile.inspectBuild(application.resolve("Sunshine/jrc-managed-build.json"));
        if (instance == null) {
            var outputs = Win32DisplayTopology.inspect();
            String target = SunshineManagedProfile.canvasSelection(outputs);
            if (target.isEmpty()) target = outputs.stream().filter(output -> output.desktop().primary())
                    .findFirst().orElseThrow(() -> new IOException("未找到可用显示器。")).targetPath();
            String directory = UUID.randomUUID().toString();
            instance = SunshineManagedProfile.stageWithDisplay(bundled,profiles.resolve(directory),bundled.manifestSha256(),
                    address,port,SunshineSecretStore.windows(),target);
            Files.writeString(pointer,directory,StandardCharsets.US_ASCII);
        } else if (!instance.bindAddress().equals(address) || instance.port() != port) {
            instance = SunshineManagedProfile.rebind(instance,address,port);
        }
        if (!instance.runtimeFiles().equals(bundled.files())) {
            var upgraded = SunshineManagedProfile.upgrade(instance,bundled,profiles.resolve(UUID.randomUUID().toString()));
            Path temporary = profiles.resolve(".current-" + UUID.randomUUID() + ".tmp");
            try {
                Files.writeString(temporary,upgraded.root().getFileName().toString(),StandardCharsets.US_ASCII,
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                Files.move(temporary,pointer,java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
            instance = upgraded;
        }
        // Existing account profiles may predate the second monitor. Re-evaluate at host start,
        // never during a live capture and never for virtual/rotated outputs.
        if (!instance.virtualDisplay()) {
            var outputs = Win32DisplayTopology.inspect();
            String layout = SunshineManagedProfile.canvasSelection(outputs);
            if (layout.isEmpty()) layout = SunshineManagedProfile.remainingCanvasSelection(instance.displayTarget(), outputs);
            if (!layout.isEmpty() && !instance.displayTarget().equals(layout))
                instance = SunshineManagedProfile.changeDisplay(instance, layout);
        }
        if (owner != target) return;
        backend.configure(instance);
        if (!backend.verifyIntegration(approval()).get(14,TimeUnit.SECONDS).integrationVerified()
                || owner != target || !backend.start(approval()).get(16,TimeUnit.SECONDS).managedProcessAlive()) {
            throw new IOException("本机访问启动失败，请检查运行组件与地址。");
        }
    }

    private SunshineBackend.Approval approval() {
        return new SunshineBackend.Approval(instance.id(),instance.executable().sha256(),true);
    }

}
