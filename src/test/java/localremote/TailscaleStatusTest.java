package localremote;

import java.nio.file.Path;
import java.util.Map;

public final class TailscaleStatusTest {
    public static void main(String[] args) {
        String healthy = "{\"BackendState\":\"Running\",\"TailscaleIPs\":[\"100.64.9.2\",\"fd7a::1\"]}";
        var detected = TailscaleStatus.parse(healthy, "100.64.9.2");
        String combined=Json.stringify(Map.of("BackendState","Running","TailscaleIPs",java.util.List.of("100.64.9.2"),
                "Peer",Map.of("live",Map.of("Online",true,"TailscaleIPs",java.util.List.of("100.64.9.2","100.64.9.3",
                        "100.64.9.3","127.0.0.1","192.0.2.1","::1")),"offline",Map.of("Online",false,
                        "TailscaleIPs",java.util.List.of("100.64.9.4")))));
        var snapshot=TailscaleStatus.parseSnapshot(combined,"100.64.9.2");
        check(snapshot.local().equals(detected) && snapshot.peers().equals(java.util.List.of("100.64.9.3")));
        check(!snapshot.local().json().contains("100.64.9.3"));
        check(TailscaleStatus.parseSnapshot(combined,null).peers().isEmpty());
        check(TailscaleStatus.parseSnapshot(combined,"100.64.9.5").peers().isEmpty());
        check(TailscaleStatus.parseSnapshot(combined.replace("Running","Stopped"),"100.64.9.2").peers().isEmpty());
        check(TailscaleStatus.parseSnapshot("invalid","100.64.9.2").peers().isEmpty());
        check(detected.state() == TailscaleStatus.State.CONNECTED && "100.64.9.2".equals(detected.address()));
        check(TailscaleStatus.parse(healthy, null).address() == null);
        check(TailscaleStatus.parse(healthy, "100.64.9.3").address() == null);
        check(TailscaleStatus.parse("<error>", "100.64.9.2").state() == TailscaleStatus.State.UNKNOWN);
        for (var item : Map.of("Stopped", TailscaleStatus.State.STOPPED, "NeedsLogin", TailscaleStatus.State.LOGIN_REQUIRED,
                "NeedsMachineAuth", TailscaleStatus.State.APPROVAL_REQUIRED, "Starting", TailscaleStatus.State.STARTING,
                "NoState", TailscaleStatus.State.UNKNOWN).entrySet()) {
            var status = TailscaleStatus.parse(Json.stringify(Map.of("BackendState", item.getKey())), "100.64.9.2");
            check(status.state() == item.getValue() && status.address() == null);
        }
        if (NativeDisplays.supportsPlatform()) {
            check(Path.of("E:/Tailscale/tailscale.exe").equals(
                    TailscaleStatus.siblingClient("E:\\Tailscale\\tailscaled.exe")));
            check(Path.of("C:/Program Files/Tailscale/tailscale.exe").equals(
                    TailscaleStatus.siblingClient("\"C:\\Program Files\\Tailscale\\tailscaled.exe\" --service")));
            check(TailscaleStatus.siblingClient("C:\\Tailscale\\other.exe") == null);
        }
        System.out.println("PASS Tailscale status and address validation");
    }

    private static void check(boolean result) {
        if (!result) throw new AssertionError("Unexpected Tailscale status or service path");
    }
}
