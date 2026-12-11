package localremote;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Local pipe owned by the workbench. Media and remote authorization stay in the existing backend. */
final class WorkbenchLocalAccess {
    private final SunshineBackend backend = new SunshineBackend();
    private final SunshinePrivacy privacy = new SunshinePrivacy(backend);
    private String message = "";
    private TailscaleStatus.Result network;
    private final Path application;
    private final Path profiles;
    private SunshineManagedProfile.Instance instance;
    private final Path accountDirectory;
    private final SunshineSecretStore secrets=SunshineSecretStore.windows();
    private UserAccount account;
    private AccountDevices accountDevices;
    private AccountPeers peers;
    private String deviceId;
    private Map<String,Object> readyPair=Map.of();
    private long nextNetworkCheck;
    private long nextOnlineAttempt;
    private SunshineAdminClient.PhysicalCapture accountPrivacyScope;

    private WorkbenchLocalAccess() throws IOException {
        Path image = SunshineRecovery.AppImage.locate().launcher().getParent();
        application = Files.isDirectory(image.resolve("Sunshine")) ? image : image.getParent();
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank()) throw new IOException("无法读取本机用户数据目录。");
        profiles = Path.of(local, "JavaRemote", "workbench-instances");
        Files.createDirectories(profiles);
        accountDirectory=profiles.getParent().resolve("account");
        Files.createDirectories(accountDirectory);SunshineManagedProfile.secureNew(accountDirectory);
        Path identity=accountDirectory.resolve("device-id.txt");
        if(!Files.exists(identity)){
            Files.writeString(identity,UUID.randomUUID().toString(),java.nio.file.StandardOpenOption.CREATE_NEW);
            SunshineManagedProfile.secureNew(identity);
        }
        deviceId=Files.readString(identity).strip();
        try{UUID.fromString(deviceId);}catch(IllegalArgumentException invalid){throw new IOException("本机设备记录无效。");}
    }

    static void run() {
        try {
            new WorkbenchLocalAccess().serve();
        } catch (Exception failure) {
            System.out.println(Json.stringify(Map.of("ok",false,"message","本机访问组件无法启动。")));
        }
    }

    private void serve() throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            network = TailscaleStatus.detect();
            try{
                account=UserAccount.remembered(accountDirectory,secrets);
                if(account!=null){loadAccountDevices();autoOnline();}
            }catch(Exception unavailable){message=unavailable instanceof IOException?unavailable.getMessage():"已登录，暂时无法上线，将自动重试。";}
            reply(true);
            for (String line; (line = input.readLine()) != null;) {
                if (line.length() > 16384) break;
                try {
                    var request = Json.object(line);
                    execute(request);
                    reply(true);
                } catch (Exception failure) {
                    message = failure instanceof IOException ? failure.getMessage() : "操作未完成，请检查本机状态。";
                    reply(false);
                }
            }
        } finally {
            if(peers!=null)peers.close();
            if(account!=null)account.close();
            privacy.close();
            if (backend.status().managedProcessAlive()) {
                var stopped = backend.stop().get(8, TimeUnit.SECONDS);
                if (stopped.managedProcessAlive()) backend.forceStop(approval()).get(5, TimeUnit.SECONDS);
            }
            backend.close();
        }
    }

    private void execute(Map<String,Object> request) throws Exception {
        String command = text(request,"command");
        switch (command) {
            case "status" -> {
                autoOnline();
                if (backend.status().managedProcessAlive()) {
                    backend.probeManagement().get(4,TimeUnit.SECONDS);
                    backend.probePhysicalCapture().get(2,TimeUnit.SECONDS);
                    var pick = backend.canvasPick();
                    if (pick != null) {
                        var changed = SunshineDisplaySwitch.applyPick(backend,privacy,pick,null);
                        if (changed != null) instance = changed.instance();
                    }
                    // The same-account certificate authorizes this session's privacy control.
                    // A local emergency revoke does not silently reauthorize the same capture.
                    var binding=backend.privacyBinding();
                    if(account!=null&&peers!=null&&binding!=null&&!binding.scope().equals(accountPrivacyScope)&&privacy.authorize())
                        accountPrivacyScope=binding.scope();
                }
                approveAccountPairings();
            }
            case "login" -> {
                if(account!=null)throw new IOException("请先退出当前账号。");
                Object raw=request.remove("password");
                char[] password=(raw instanceof String value?value:"").toCharArray();
                try{
                    var candidate=UserAccount.fromPassword(text(request,"username"),password);
                    try{candidate.remember(accountDirectory,secrets);}catch(Exception failed){candidate.close();throw failed;}
                    account=candidate;loadAccountDevices();network=TailscaleStatus.detect();nextOnlineAttempt=0;autoOnline();
                }finally{java.util.Arrays.fill(password,'\0');}
            }
            case "logout" -> {
                if(peers!=null){peers.close();peers=null;}
                SunshineDisplaySwitch.revokePrivacy(privacy);
                if(backend.status().managedProcessAlive()){
                    for(var client:backend.devices().get(4,TimeUnit.SECONDS).clients())backend.revoke(client.id()).get(5,TimeUnit.SECONDS);
                    if(backend.stop().get(8,TimeUnit.SECONDS).managedProcessAlive())throw new IOException("正在停止本机连接，请稍后重试退出。");
                }
                Files.deleteIfExists(accountDirectory.resolve("account.dpapi"));
                if(account!=null)account.close();account=null;accountDevices=null;instance=null;accountPrivacyScope=null;readyPair=Map.of();message="已退出账号";
            }
            case "account-add" -> {
                requireAccountPeers();peers.add(text(request,"address"));message="已验证并同步设备";
            }
            case "account-remove" -> {
                if(accountDevices==null)throw new IOException("请先登录。");
                accountDevices.forget(text(request,"id"));message="已从账号设备列表移除";
            }
            case "pair-peer" -> {
                requireAccountPeers();readyPair=Map.of();
                String address=text(request,"address"),pin=text(request,"pin");
                var target=peers.preparePair(address,text(request,"certificate"),pin);
                readyPair=Map.of("address",address,"pin",pin,"serverCertificate",target.certificate());
            }
            case "pair-consumed" -> readyPair=Map.of();
            case "detect" -> network = TailscaleStatus.detect();
            case "start" -> {if(account==null)throw new IOException("请先登录账号。");autoOnline();}
            case "stop" -> {
                SunshineDisplaySwitch.revokePrivacy(privacy);
                if (backend.stop().get(8,TimeUnit.SECONDS).managedProcessAlive()) throw new IOException("仍在停止，请稍后重试。");
                message = "本机访问已关闭";
            }
            case "approve" -> {
                char[] pin = text(request,"pin").toCharArray();
                try {
                    backend.approvePairing(text(request,"id"),pin,"已配对设备").get(15,TimeUnit.SECONDS);
                    message = "配对已确认";
                } finally { java.util.Arrays.fill(pin,'\0'); }
            }
            case "decline" -> backend.declinePairing(text(request,"id")).get(5,TimeUnit.SECONDS);
            case "revoke" -> backend.revoke(text(request,"id")).get(5,TimeUnit.SECONDS);
            case "privacy-on" -> {
                backend.probePhysicalCapture().get(3,TimeUnit.SECONDS);
                if (!privacy.authorize()) throw new IOException("请先连接并开始观看，再授权本次防窥。");
            }
            case "privacy-off" -> privacy.revoke();
            default -> throw new IOException("无法识别本机操作。");
        }
    }

    private void loadAccountDevices()throws IOException{
        accountDevices=new AccountDevices(accountDirectory,account.scope(),deviceId,secrets);
    }
    private void requireAccountPeers()throws IOException{
        if(account==null||peers==null||!backend.status().managementReady())throw new IOException("请先登录并确认 Tailscale 已连接、本机已上线。");
    }
    private void autoOnline()throws Exception{
        if(account==null)return;
        long now=System.currentTimeMillis();
        if(now>=nextNetworkCheck){network=TailscaleStatus.detect();nextNetworkCheck=now+10_000;}
        String address=network!=null&&network.state()==TailscaleStatus.State.CONNECTED?network.address():null;
        if(address==null){
            if(peers!=null){peers.close();peers=null;}
            message="已登录，等待 Tailscale 连接";return;
        }
        if(instance!=null&&!instance.bindAddress().equals(address)){
            if(peers!=null){peers.close();peers=null;}
            if(backend.status().managedProcessAlive()&&backend.stop().get(8,TimeUnit.SECONDS).managedProcessAlive())
                throw new IOException("正在更新 Tailscale 地址，稍后会自动重试。");
        }
        if(!backend.status().managedProcessAlive()){
            if(now<nextOnlineAttempt)return;nextOnlineAttempt=now+15_000;
            start(address,"47989");
        }
        if(peers==null){
            backend.probeManagement().get(4,TimeUnit.SECONDS);
            if(!backend.status().managementReady())return;
            Path scopeFile=instance.root().resolve("config/account-scope.txt");
            if(!Files.isRegularFile(scopeFile)||!Files.readString(scopeFile).equals(account.scope())){
                for(var client:backend.devices().get(4,TimeUnit.SECONDS).clients())backend.revoke(client.id()).get(5,TimeUnit.SECONDS);
                Files.writeString(scopeFile,account.scope());SunshineManagedProfile.secureNew(scopeFile);
            }
            String name=System.getenv("COMPUTERNAME");if(name==null||name.isBlank())name="Windows";
            var factory=java.security.cert.CertificateFactory.getInstance("X.509");
            byte[] certificate;try(var input=Files.newInputStream(instance.certificate())){certificate=factory.generateCertificate(input).getEncoded();}
            var self=new AccountDevices.Device(deviceId,name,address,instance.port(),UserAccount.hexHash(certificate),now);
            peers=new AccountPeers(account,accountDevices,self);
        }
        peers.discover();message="已登录 · 本机在线";
    }
    private void approveAccountPairings()throws Exception{
        if(peers==null||!backend.status().managementReady())return;
        var pending=backend.devices().get(4,TimeUnit.SECONDS).pending();
        for(var intent:peers.pending())for(var request:pending){
            if(request.address().equals(intent.address())&&request.certificate().equals(intent.certificate())){
                // Consume first: one authenticated intent can approve exactly one native request.
                if(!peers.consumed(intent))continue;char[] pin=intent.pin().toCharArray();
                try{backend.approvePairing(request.id(),pin,"账号设备").get(15,TimeUnit.SECONDS);}
                finally{java.util.Arrays.fill(pin,'\0');}
                break;
            }
        }
    }

    private void start(String address,String portText) throws Exception {
        if (backend.status().managedProcessAlive()) throw new IOException("本机访问已开启。");
        int port;
        try { port = Integer.parseInt(portText); }
        catch (NumberFormatException invalid) { throw new IOException("请输入有效端口。"); }
        // Each credential set owns its own host identity and paired certificates.
        var pointer = accountDirectory.resolve("profile-"+account.scope()+".txt");
        if (instance == null && Files.isRegularFile(pointer)) {
            String directory = Files.readString(pointer).strip();
            if (!directory.matches("[a-f0-9-]{36}")) throw new IOException("本机访问记录无效。");
            instance = SunshineManagedProfile.load(profiles.resolve(directory));
        }
        if (instance == null) {
            var build = SunshineManagedProfile.inspectBuild(application.resolve("Sunshine/jrc-managed-build.json"));
            var outputs = Win32DisplayTopology.inspect();
            String target = SunshineManagedProfile.canvasSelection(outputs);
            if (target.isEmpty()) target = outputs.stream().filter(output -> output.desktop().primary())
                    .findFirst().orElseThrow(() -> new IOException("未找到可用显示器。")).targetPath();
            String directory = UUID.randomUUID().toString();
            instance = SunshineManagedProfile.stageWithDisplay(build,profiles.resolve(directory),build.manifestSha256(),
                    address,port,SunshineSecretStore.windows(),target);
            Files.writeString(pointer,directory,StandardCharsets.US_ASCII);
        } else if (!instance.bindAddress().equals(address) || instance.port() != port) {
            instance = SunshineManagedProfile.rebind(instance,address,port);
        }
        var bundled = SunshineManagedProfile.inspectBuild(application.resolve("Sunshine/jrc-managed-build.json"));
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
        backend.configure(instance);
        if (!backend.verifyIntegration(approval()).get(14,TimeUnit.SECONDS).integrationVerified()
                || !backend.start(approval()).get(16,TimeUnit.SECONDS).managedProcessAlive()) {
            throw new IOException("本机访问启动失败，请检查运行组件与地址。");
        }
        message = "本机访问已开启，等待另一台设备连接";
    }

    private SunshineBackend.Approval approval() {
        return new SunshineBackend.Approval(instance.id(),instance.executable().sha256(),true);
    }

    private void reply(boolean ok) throws Exception {
        var state = new LinkedHashMap<String,Object>();
        var snapshot = backend.status();
        state.put("ok",ok);
        state.put("loggedIn",account!=null);
        state.put("username",account==null?"":account.name());
        state.put("accountDevices",accountDevices==null?List.of():accountDevices.view(System.currentTimeMillis()));
        state.put("readyPair",readyPair);
        state.put("online",account!=null&&peers!=null&&snapshot.managedProcessAlive()&&snapshot.managementReady());
        state.put("running",snapshot.managedProcessAlive());
        state.put("message",message);
        state.put("network",network == null ? "状态未知" : network.label());
        state.put("suggestedAddress",network == null || network.address() == null ? "" : network.address());
        state.put("address",instance == null ? "" : instance.bindAddress());
        state.put("port",instance == null ? 47989 : instance.port());
        state.put("privacy",privacy.view().message());
        state.put("privacyAuthorized",privacy.view().canRevoke());
        if (snapshot.managementReady() && snapshot.managedProcessAlive()) {
            var devices = backend.devices().get(4,TimeUnit.SECONDS);
            state.put("pending",devices.pending().stream().map(p -> Map.of("id",p.id(),"name",p.name())).toList());
            state.put("paired",devices.clients().stream().map(p -> Map.of("id",p.id(),"name",p.name())).toList());
        } else {
            state.put("pending",List.of());
            state.put("paired",List.of());
        }
        System.out.println(Json.stringify(state));
        System.out.flush();
    }

    private static String text(Map<String,Object> request,String key) {
        return request.get(key) instanceof String value ? value.strip() : "";
    }
}
