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
import java.util.concurrent.CompletableFuture;

/** Local pipe owned by the workbench. Media and remote authorization stay in the existing backend. */
final class WorkbenchLocalAccess {
    private final WorkbenchReceiver receiver;
    private String message="";
    private TailscaleStatus.Result network;
    private CompletableFuture<TailscaleStatus.Result> detection;
    private String accountScope;
    private final Path accountDirectory;
    private final SunshineSecretStore secrets=SunshineSecretStore.windows();
    private UserAccount account;
    private AccountDevices accountDevices;
    private volatile AccountPeers peers;
    private FileTransfers transfers;
    private String deviceId;
    private boolean starting;
    private Map<String,Object> readyPair=Map.of();
    private long nextNetworkCheck;
    private long nextBindAttempt;

    private WorkbenchLocalAccess() throws IOException {
        Path image = SunshineRecovery.AppImage.locate().launcher().getParent();
        Path application = Files.isDirectory(image.resolve("Sunshine")) ? image : image.getParent();
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank()) throw new IOException("无法读取本机用户数据目录。");
        Path profiles = Path.of(local, "JavaRemote", "workbench-instances");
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
        receiver=new WorkbenchReceiver(application,profiles,accountDirectory);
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
            detectNetwork();
            try{
                account=UserAccount.remembered(accountDirectory,secrets);
                if(account!=null)prepareAccount();
            } catch(Exception unavailable) {
                closeAccount(false);
                message="登录记录或设备列表无法读取，请重新登录。";
            }
            replyAndStart();
            for (String line; (line = input.readLine()) != null;) {
                if (line.length() > 65536) break;
                try {
                    var request = Json.object(line);
                    if ("transfer".equals(request.get("command"))) {
                        var reply = transfers==null
                                ? Map.of("transfer",true,"jobs",List.of(),"inbox","","error","请先登录。")
                                : transfers.command(request);
                        System.out.println(Json.stringify(reply));
                        System.out.flush();
                        continue;
                    }
                    execute(request);
                    replyAndStart();
                } catch (Exception failure) {
                    message = failure instanceof IOException ? failure.getMessage() : "操作未完成，请检查本机状态。";
                    reply(false);
                }
            }
        } finally {
            try { closeAccount(false); }
            finally { receiver.close(); }
        }
    }

    private void closeAccount(boolean logout) {
        var prior=account;
        var previous=peers;
        var jobs=transfers;
        account=null; accountScope=null; peers=null; transfers=null; accountDevices=null;
        starting=false; nextBindAttempt=0; readyPair=Map.of();
        receiver.detach(logout);
        try {
            if (previous!=null) previous.close();
        } finally {
            try { if (jobs!=null) jobs.close(); }
            finally { if(prior!=null) prior.close(); }
        }
    }

    private void execute(Map<String,Object> request) throws Exception {
        String command = text(request,"command");
        switch (command) {
            case "status" -> {
                detectNetwork();
                autoOnline();
            }
            case "login" -> {
                if(account!=null)throw new IOException("请先退出当前账号。");
                Object raw=request.remove("password");
                char[] password=(raw instanceof String value?value:"").toCharArray();
                try{
                    var candidate=UserAccount.fromPassword(text(request,"username"),password);
                    account=candidate;
                    try {
                        prepareAccount();
                        candidate.remember(accountDirectory,secrets);
                    } catch(Exception failed) {
                        closeAccount(false);
                        throw failed;
                    }
                }finally{java.util.Arrays.fill(password,'\0');}
            }
            case "logout" -> {
                // Do not interrupt a working account if its remembered login cannot be removed.
                // Once removed, a slow or failing host shutdown must never log it back in.
                try {Files.deleteIfExists(accountDirectory.resolve("account.dpapi"));}
                catch (IOException failed) {throw new IOException("无法清除本机登录记录，尚未退出账号。");}
                closeAccount(true);
                message="已退出账号";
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
            case "detect" -> {nextNetworkCheck=0;detectNetwork();}
            case "start" -> {if(account==null)throw new IOException("请先登录账号。");autoOnline();}
            case "stop","approve","decline","revoke","privacy-on","privacy-off" -> {
                receiver.command(command,text(request,"id"),text(request,"pin"));
                message="操作已提交，正在刷新状态。";
            }
            default -> throw new IOException("无法识别本机操作。");
        }
    }

    private void prepareAccount() throws IOException {
        accountScope=account.scope();
        accountDevices=new AccountDevices(accountDirectory,accountScope,deviceId,secrets);
        transfers=new FileTransfers(Path.of(System.getProperty("user.home"),"Downloads","JavaRemote"),
                accountScope,()->peers,receiver::capturing);
        starting=true;
        message="正在检查 Tailscale…";
    }

    private void replyAndStart() throws Exception {
        if (starting) {
            starting=false;
            detectNetwork();
            try {autoOnline();}
            catch (IOException unavailable) {message=unavailable.getMessage();}
        }
        reply(true);
    }

    private void detectNetwork() {
        long now=System.currentTimeMillis();
        if (detection!=null && detection.isDone()) {
            network=detection.getNow(null);
            detection=null;
            nextNetworkCheck=now+(network!=null && network.state()==TailscaleStatus.State.CONNECTED?10_000:3_000);
        }
        if (detection==null && (now>=nextNetworkCheck || nextNetworkCheck-now>10_000)) {
            detection=CompletableFuture.supplyAsync(TailscaleStatus::detect)
                    .exceptionally(unavailable->new TailscaleStatus.Result(TailscaleStatus.State.UNKNOWN,null));
        }
    }

    private void requireAccountPeers()throws IOException {
        if(account==null)throw new IOException("请先登录。");
        if(peers==null){detectNetwork();autoOnline();}
        if(peers==null)throw new IOException("正在等待 Tailscale 连接，请稍后重试。");
    }
    private void autoOnline()throws IOException {
        if(account==null || accountDevices==null)return;
        long now=System.currentTimeMillis();
        String address=network!=null&&network.state()==TailscaleStatus.State.CONNECTED?network.address():null;
        if(peers!=null && !peers.address().equals(address)) {
            receiver.detach(false);
            var previous=peers;
            peers=null;
            previous.close();
            nextBindAttempt=0;
            readyPair=Map.of();
        }
        if (!AccountDevices.tailscale(address)) {
            message=network==null?"正在检测 Tailscale…":"已登录，等待 Tailscale 连接";
            return;
        }
        if (peers==null || (!peers.receiving() && (now>=nextBindAttempt || nextBindAttempt-now>5_000))) {
            String name=System.getenv("COMPUTERNAME");
            if(name==null||name.isBlank())name="Windows";
            // The v1 envelope requires a fingerprint even before a host exists.
            // This identity is never used as a streaming certificate.
            String id=UserAccount.hexHash(deviceId.getBytes(StandardCharsets.UTF_8));
            var pending=new AccountDevices.Device(deviceId,name,address,47989,id,now,false,0,false,true);
            try {
                var next=new AccountPeers(account,accountDevices,pending);
                next.attach(transfers);
                var previous=peers;
                peers=next;
                if(previous!=null)previous.close();
            } catch(IOException occupied) {
                if (peers==null) peers=AccountPeers.outgoing(account,accountDevices,
                        new AccountDevices.Device(deviceId,name,address,47989,id,now,false,0,false,false));
                nextBindAttempt=now+5_000;
            }
        }
        // Outgoing authentication never depends on the local capture service,
        // the management endpoint, host certificate creation or a free listener.
        peers.discover();
        if (!peers.receiving()) {
            message="本机接收端口暂不可用，仍可连接其他设备。请检查是否重复打开了工作台。";
            return;
        }
        receiver.refresh(accountScope,peers,transfers);
        message=receiver.view().message();
    }

    private void reply(boolean ok) throws Exception {
        var state = new LinkedHashMap<String,Object>();
        var snapshot = receiver.view();
        state.put("ok",ok);
        state.put("loggedIn",account!=null);
        state.put("username",account==null?"":account.name());
        state.put("accountDevices",accountDevices==null?List.of():accountDevices.view(System.currentTimeMillis()));
        state.put("readyPair",readyPair);
        state.put("starting",account!=null && (network==null || snapshot.starting()));
        state.put("outgoing",account!=null && peers!=null);
        state.put("fileReady",peers!=null && peers.receiving());
        state.put("online",peers!=null && peers.receiving() && snapshot.online());
        state.put("running",snapshot.running());
        state.put("message",account==null && !snapshot.message().isEmpty()?snapshot.message():message);
        state.put("network",network == null ? "正在检测…" : network.label());
        state.put("suggestedAddress",network == null || network.address() == null ? "" : network.address());
        state.put("address",peers == null ? "" : peers.address());
        state.put("port",snapshot.port());
        var privacy=receiver.privacyView();
        state.put("privacy",privacy.message());
        state.put("privacyAuthorized",privacy.canRevoke());
        state.put("pending",snapshot.pending());
        state.put("paired",snapshot.paired());
        System.out.println(Json.stringify(state));
        System.out.flush();
    }

    private static String text(Map<String,Object> request,String key) {
        return request.get(key) instanceof String value ? value.strip() : "";
    }
}
