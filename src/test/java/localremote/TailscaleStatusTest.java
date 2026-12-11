package localremote;

import java.nio.file.Path;
import java.util.Map;

public final class TailscaleStatusTest {
    public static void main(String[] args) {
        String healthy = "{\"BackendState\":\"Running\",\"TailscaleIPs\":[\"100.70.2.1\",\"fd7a::1\"]}";
        var detected = TailscaleStatus.parse(healthy, "100.70.2.1");
        check(detected.state() == TailscaleStatus.State.CONNECTED && "100.70.2.1".equals(detected.address()));
        check(TailscaleStatus.parse(healthy, null).address() == null);
        check(TailscaleStatus.parse(healthy, "100.70.2.2").address() == null);
        check(TailscaleStatus.parse("<error>", "100.70.2.1").state() == TailscaleStatus.State.UNKNOWN);
        for (var item : Map.of("Stopped", TailscaleStatus.State.STOPPED, "NeedsLogin", TailscaleStatus.State.LOGIN_REQUIRED,
                "NeedsMachineAuth", TailscaleStatus.State.APPROVAL_REQUIRED, "Starting", TailscaleStatus.State.STARTING,
                "NoState", TailscaleStatus.State.UNKNOWN).entrySet()) {
            var status = TailscaleStatus.parse(Json.stringify(Map.of("BackendState", item.getKey())), "100.70.2.1");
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
