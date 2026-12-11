package localremote;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Opt-in app-image check: only display metadata and one exact private UDP bind per attempt. */
public final class DesktopVideoBindTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].equals(DesktopLauncher.findTailscaleAddress()) || args[0].equals(args[1])
                || !args[1].matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))
            throw new IllegalArgumentException("This host's Tailscale IPv4 plus a different private fixture peer required.");
        var local=InetAddress.getByName(args[0]);var peer=InetAddress.getByName(args[1]);
        if (!NativeVideoSdp.tailnet(peer)) throw new IllegalArgumentException("Invalid fixture peer.");
        List<NativeDisplays.Display> displays;
        try (var pm=NativeDisplays.enterPmV2()) { displays=NativeDisplays.read(); }
        int checked=0;
        for (var display:displays) {
            var identity=new DisplayCatalog.CaptureIdentity(display.monitorHandle(),display.deviceName());
            if (!identity.valid()) continue;
            var source=new DisplayCatalog.Source(display.id(),display.x(),display.y(),display.width(),display.height(),
                    display.dpiX(),display.dpiY(),display.primary(),identity);
            if (!source.valid()) continue;
            verify(local,peer,source);
            checked++;
        }
        if (checked==0) throw new AssertionError("No verified display metadata read for fixture.");
        System.out.println("PASS "+checked+" packaged HD bind/format checks; no RTC peer contacted, no desktop frame captured");
    }
    private static void verify(InetAddress local,InetAddress peer,DisplayCatalog.Source source) throws Exception {
        var available=DesktopVideoSession.bundled(local);
        if (available==null) throw new AssertionError("Packaged native desktop binary and runtime closure missing.");
        try(var sender=available) {
            // Artificial SDP secrets, no remote candidate. No remote SDP delivery, DTLS or desktop capture.
            var started=sender.start(peer,17,source,DesktopVideoSessionTest.sdp("recvonly","actpass"));
            if (started.status()!=202) throw new AssertionError("Native fixture admission failed: "+started.status());
            String key=(String)started.body().get("key");
            int port=0,w=0,h=0;
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            do {
                var status=sender.poll(peer,key,0).body();
                if (status.get("reason") instanceof String reason)throw new AssertionError("Native setup ended: "+reason);
                if (status.get("sdp") instanceof String sdp) {
                    var line=Pattern.compile("(?m)^a=candidate:[^ ]+ 1 UDP [0-9]+ "+Pattern.quote(local.getHostAddress())+" ([0-9]+) typ host$").matcher(sdp);
                    if(!line.find())throw new AssertionError("Missing one exact private ICE candidate.");
                    port=Integer.parseInt(line.group(1));
                    w=(Integer)status.get("width");h=(Integer)status.get("height");
                    if(!Integer.valueOf(30).equals(status.get("fps"))||!Integer.valueOf(8_000_000).equals(status.get("bitrate"))
                            ||!Integer.valueOf(0).equals(status.get("captured"))||!Integer.valueOf(0).equals(status.get("submitted"))
                            ||!Boolean.FALSE.equals(status.get("viewReady")))throw new AssertionError("Native pre-connection output stats.");
                    break;
                }
                Thread.sleep(80);
            }while (System.nanoTime()<deadline);
            if (port==0)throw new AssertionError("No answer within test deadline.");
            var rows=TailnetRtcCandidates.read(Set.of(port));
            if(rows.size()!=1||!local.getHostAddress().equals(rows.get(0).ipv4()))
                throw new AssertionError("ICE is not one exact, uniquely bound UDP endpoint.");
            var owner=ProcessHandle.of(rows.get(0).owner()).orElseThrow();
            Path jar=Path.of(DesktopVideoSession.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            Path binary=jar.getParent().resolve("native-video").resolve("rtc-desktop.exe");
            if(!owner.info().command().map(Path::of).filter(binary::equals).isPresent())
                throw new AssertionError("UDP endpoint belongs to a different application.");
            sender.closeRequest(peer,key);
            owner.onExit().get(4,TimeUnit.SECONDS);
            System.out.printf("%s %dx%d -> %dx%d @ target 30 FPS/8 Mbps, validated owned UDP bind and child reaped%n",
                    source.id(),source.width(),source.height(),w,h);
        }
    }
}
