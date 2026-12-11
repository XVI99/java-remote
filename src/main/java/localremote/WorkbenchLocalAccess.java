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

    private WorkbenchLocalAccess() throws IOException {
        Path image = SunshineRecovery.AppImage.locate().launcher().getParent();
        application = Files.isDirectory(image.resolve("Sunshine")) ? image : image.getParent();
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank()) throw new IOException("无法读取本机用户数据目录。");
        profiles = Path.of(local, "JavaRemote", "workbench-instances");
        Files.createDirectories(profiles);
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
            reply(true);
            for (String line; (line = input.readLine()) != null;) {
                if (line.length() > 4096) break;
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
                if (backend.status().managedProcessAlive()) {
                    backend.probeManagement().get(4,TimeUnit.SECONDS);
                    backend.probePhysicalCapture().get(2,TimeUnit.SECONDS);
                    var pick = backend.canvasPick();
                    if (pick != null) {
                        var changed = SunshineDisplaySwitch.applyPick(backend,privacy,pick,null);
                        if (changed != null) instance = changed.instance();
                    }
                }
            }
            case "detect" -> network = TailscaleStatus.detect();
            case "start" -> start(text(request,"address"),text(request,"port"));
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

    private void start(String address,String portText) throws Exception {
        if (backend.status().managedProcessAlive()) throw new IOException("本机访问已开启。");
        int port;
        try { port = Integer.parseInt(portText); }
        catch (NumberFormatException invalid) { throw new IOException("请输入有效端口。"); }
        var pointer = profiles.resolve("current.txt");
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
