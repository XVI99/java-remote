package localremote;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Opt-in Windows package check. Binds the real tailnet NIC, but sends no media and no ICE to the peer. */
public final class NativeVideoBindTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].equals(DesktopLauncher.findTailscaleAddress())
                || !args[1].matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || args[1].equals(args[0]))
            throw new IllegalArgumentException("Expected this host's Tailscale IPv4 and a different tailnet peer IPv4.");
        InetAddress local = InetAddress.getByName(args[0]), peer = InetAddress.getByName(args[1]);
        if (!NativeVideoSdp.tailnet(peer)) throw new IllegalArgumentException("Not a tailnet peer.");
        var bundled = NativeVideoCheck.bundled(local);
        if (bundled == null) throw new AssertionError("Packaged sender could not be located on the Tailscale listener.");
        // Artificial credentials and no remote candidates. The peer is never signaled or contacted.
        String offer = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\n"
                + "m=video 9 UDP/TLS/RTP/SAVPF 102\r\nc=IN IP4 0.0.0.0\r\na=mid:0\r\na=recvonly\r\na=rtcp-mux\r\n"
                + "a=setup:actpass\r\na=ice-ufrag:demo\r\na=ice-pwd:NoRealRemoteIceCredentials\r\n"
                + "a=fingerprint:sha-256 " + "01:".repeat(31) + "02\r\n"
                + "a=rtpmap:102 H264/90000\r\na=fmtp:102 packetization-mode=1;profile-level-id=42e01f\r\n";
        try (var check = bundled) {
            var started = check.route(peer,Map.of("op","start","code",check.arm().code(),"sdp",offer));
            if (started.status()!=202) throw new AssertionError("Synthetic fixture failed admission.");
            String key = (String)started.body().get("key");
            long stopAt = System.nanoTime()+TimeUnit.SECONDS.toNanos(9);
            int port = 0;
            do {
                var response = check.route(peer,Map.of("op","poll","key",key)).body();
                if (response.get("reason") instanceof String reason) throw new AssertionError("Send helper stopped: "+reason);
                if (response.get("sdp") instanceof String answer) {
                    var line = Pattern.compile("(?m)^a=candidate:[^ ]+ 1 UDP [0-9]+ " + Pattern.quote(args[0]) + " ([0-9]+) typ host$").matcher(answer);
                    if (!line.find()) throw new AssertionError("No canonical tailnet answer candidate.");
                    port = Integer.parseInt(line.group(1));
                    break;
                }
                Thread.sleep(100);
            } while (System.nanoTime()<stopAt);
            if (port==0) throw new AssertionError("Packaged sender supplied no answer before deadline.");
            Path jar = Path.of(NativeVideoCheck.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            Path expected = jar.getParent().resolve("native-video").resolve("rtc-synthetic.exe");
            var rows = TailnetRtcCandidates.read(Set.of(port));
            var handle = rows.stream().filter(row -> local.getHostAddress().equals(row.ipv4())).map(row -> ProcessHandle.of(row.owner()).orElseThrow())
                    .filter(process -> process.info().command().map(Path::of).filter(expected::equals).isPresent()).findFirst().orElseThrow(
                            () -> new AssertionError("Candidate did not match the packaged process owning the tailnet UDP socket."));
            check.stopLocal();
            handle.onExit().get(4,TimeUnit.SECONDS);
            System.out.println("PASS packaged Java/child signaling, owned Tailnet IPv4 UDP endpoint, cancellation; no remote peer contacted");
        }
    }
}
