package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** A bounded, read-only query of the installed Windows Tailscale client. */
final class TailscaleStatus {
    enum State { CONNECTED, STOPPED, LOGIN_REQUIRED, APPROVAL_REQUIRED, STARTING, NOT_INSTALLED, UNKNOWN }

    record Result(State state, String address) {
        String label() {
            return switch (state) {
                case CONNECTED -> address == null ? "已连接 · 没有可用的本机 IPv4" : "已连接 · " + address;
                case STOPPED -> "已关闭";
                case LOGIN_REQUIRED -> "需登录";
                case APPROVAL_REQUIRED -> "等待设备批准";
                case STARTING -> "连接中";
                case NOT_INSTALLED -> "未检测到客户端";
                case UNKNOWN -> "状态未知";
            };
        }

        String json() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("state", state.name());
            result.put("address", address);
            return Json.stringify(result);
        }
    }

    private record Service(int state, Path cli, boolean known) {}
    private static final int MAX_STATUS = 64 * 1024;
    private static final Pattern SERVICE_COMMAND = Pattern.compile("^(?:\"([^\"]+)\"|(.+?\\.exe))(?:\\s.*)?$", Pattern.CASE_INSENSITIVE);

    private TailscaleStatus() {}

    static Result detect() {
        if (!NativeDisplays.supportsPlatform()) return state(State.UNKNOWN);
        try {
            Service service = readService();
            Path cli = service.cli();
            if (cli == null) {
                String programs = System.getenv("ProgramFiles");
                if (programs != null) cli = localClient(Path.of(programs, "Tailscale", "tailscale.exe"));
            }
            if (service.state() == 1) return state(State.STOPPED); // SERVICE_STOPPED
            if (service.state() == 2) return state(State.STARTING); // SERVICE_START_PENDING
            if (cli == null) return state(service.known() && service.state() == 0 ? State.NOT_INSTALLED : State.UNKNOWN);
            return readStatus(cli);
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return state(State.UNKNOWN);
        }
    }

    static List<String> peers() {
        if(!NativeDisplays.supportsPlatform())return List.of();
        try {
            Path cli=readService().cli();
            if(cli==null&&System.getenv("ProgramFiles")!=null)cli=localClient(Path.of(System.getenv("ProgramFiles"),"Tailscale","tailscale.exe"));
            if(cli==null)return List.of();
            Process process=new ProcessBuilder(cli.toString(),"status","--json","--peers=true")
                    .directory(cli.getParent().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            var output=new FutureTask<>(()->{try(var stream=process.getInputStream()){return stream.readNBytes(2*1024*1024+1);}});
            WorkerBridge.daemon("tailscale-peers-output").newThread(output).start();
            try {
                if(!process.waitFor(3,TimeUnit.SECONDS)||process.exitValue()!=0)return List.of();
                byte[] bytes=output.get(1,TimeUnit.SECONDS);
                return bytes.length>2*1024*1024?List.of():parsePeers(new String(bytes,StandardCharsets.UTF_8));
            }finally{if(process.isAlive())process.destroyForcibly();output.cancel(true);}
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return List.of();}
        catch(Exception|LinkageError unavailable){return List.of();}
    }

    static List<String> parsePeers(String response) {
        try {
            var data=Json.object(response);
            if(!"Running".equals(data.get("BackendState"))||!(data.get("Peer") instanceof Map<?,?> peers))return List.of();
            var addresses=new java.util.LinkedHashSet<String>();
            for(var value:peers.values())if(value instanceof Map<?,?> peer&&Boolean.TRUE.equals(peer.get("Online"))
                    &&peer.get("TailscaleIPs") instanceof List<?> ips){
                for(var ip:ips)if(ip instanceof String address&&AccountDevices.tailscale(address)&&addresses.size()<256)addresses.add(address);
            }
            return List.copyOf(addresses);
        }catch(IllegalArgumentException invalid){return List.of();}
    }

    private static Result readStatus(Path cli) throws IOException {
        Process process = new ProcessBuilder(cli.toString(), "status", "--json", "--peers=false")
                .directory(cli.getParent().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var output = new FutureTask<>(() -> {
            try (var stdout = process.getInputStream()) {
                return stdout.readNBytes(MAX_STATUS + 1);
            }
        });
        WorkerBridge.daemon("tailscale-status-output").newThread(output).start();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0) return state(State.UNKNOWN);
            byte[] bytes = output.get(1, TimeUnit.SECONDS);
            if (bytes.length > MAX_STATUS) return state(State.UNKNOWN);
            return parse(new String(bytes, StandardCharsets.UTF_8), DesktopLauncher.findTailscaleAddress());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return state(State.UNKNOWN);
        } catch (ExecutionException | TimeoutException failed) {
            return state(State.UNKNOWN);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            output.cancel(true);
        }
    }

    static Result parse(String response, String localAddress) {
        try {
            Map<String, Object> data = Json.object(response);
            if (!(data.get("BackendState") instanceof String backend)) return state(State.UNKNOWN);
            return switch (backend) {
                case "Running" -> new Result(State.CONNECTED,
                        localAddress != null && data.get("TailscaleIPs") instanceof List<?> addresses
                                && addresses.contains(localAddress) ? localAddress : null);
                case "Stopped" -> state(State.STOPPED);
                case "NeedsLogin" -> state(State.LOGIN_REQUIRED);
                case "NeedsMachineAuth" -> state(State.APPROVAL_REQUIRED);
                case "Starting" -> state(State.STARTING);
                default -> state(State.UNKNOWN);
            };
        } catch (IllegalArgumentException invalid) {
            return state(State.UNKNOWN);
        }
    }

    private static Result state(State state) {
        return new Result(state, null);
    }

    private static Path localClient(Path candidate) throws IOException {
        if (!candidate.isAbsolute() || candidate.toString().startsWith("\\\\") || !Files.isRegularFile(candidate)) return null;
        Path resolved = candidate.toRealPath();
        return resolved.toString().startsWith("\\\\") ? null : resolved;
    }

    static Path siblingClient(String command) {
        var match = SERVICE_COMMAND.matcher(command.strip());
        if (!match.matches()) return null;
        Path service = Path.of(match.group(1) == null ? match.group(2) : match.group(1));
        if (!service.isAbsolute() || service.getFileName() == null
                || !service.getFileName().toString().toLowerCase(Locale.ROOT).equals("tailscaled.exe")) return null;
        return service.resolveSibling("tailscale.exe");
    }

    private static Service readService() throws IOException {
        ServiceApi api = ServiceApi.INSTANCE;
        Pointer manager = api.OpenSCManagerW(null, null, 1); // SC_MANAGER_CONNECT
        if (manager == null) return new Service(0, null, false);
        try {
            Pointer service = api.OpenServiceW(manager, new WString("Tailscale"), 5); // QUERY_CONFIG | QUERY_STATUS
            if (service == null) return new Service(0, null, Native.getLastError() == 1060);
            try (var status = new Memory(28); var needed = new Memory(4)) {
                int state = api.QueryServiceStatus(service, status) != 0 ? status.getInt(4) : -1;
                needed.clear();
                api.QueryServiceConfigW(service, null, 0, needed);
                int size = needed.getInt(0);
                if (size < 32 || size > 32768) return new Service(state, null, true);
                try (var config = new Memory(size)) {
                    if (api.QueryServiceConfigW(service, config, size, needed) == 0) return new Service(state, null, true);
                    Pointer path = config.getPointer(16); // QUERY_SERVICE_CONFIGW.lpBinaryPathName on Windows x64
                    Path candidate = path == null ? null : siblingClient(path.getWideString(0));
                    return new Service(state, candidate == null ? null : localClient(candidate), true);
                }
            } finally {
                api.CloseServiceHandle(service);
            }
        } finally {
            api.CloseServiceHandle(manager);
        }
    }

    private interface ServiceApi extends StdCallLibrary {
        ServiceApi INSTANCE = Native.load(NativeDisplays.systemDll("advapi32"), ServiceApi.class);
        Pointer OpenSCManagerW(Pointer machine, Pointer database, int access);
        Pointer OpenServiceW(Pointer manager, WString name, int access);
        int QueryServiceStatus(Pointer service, Pointer status);
        int QueryServiceConfigW(Pointer service, Pointer config, int bytes, Pointer required);
        int CloseServiceHandle(Pointer handle);
    }
}
