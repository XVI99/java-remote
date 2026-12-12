package localremote;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.channels.DatagramChannel;
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;

/** Pure selection fixtures and one temporary loopback UDP bind. Never sends a datagram. */
public final class TailnetRtcCandidatesTest {
    private static final String TAILNET = "100.64.9.10";
    private static final String HEADER = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 102\r\na=sendonly\r\n";
    private static final LongPredicate BROWSER = pid -> pid == 11;
    private static int checked;

    private static String candidate(String address,int port,String transport) {
        return "a=candidate:4 1 "+transport+" 2122260223 "+address+" "+port+" typ host\r\n";
    }

    private static void check(boolean result,String context) {
        checked++;
        if (!result) throw new AssertionError(context);
    }

    private static TailnetRtcCandidates.Endpoint udp(String address,int port,long owner) {
        return new TailnetRtcCandidates.Endpoint(address,port,owner);
    }

    public static void main(String[] args) throws Exception {
        String original = HEADER + candidate("opaque-name.local", 52601, "udp")
                + candidate("10.99.1.3", 52602, "udp") + candidate(TAILNET, 52603, "tcp");
        var selected = TailnetRtcCandidates.select(original,TAILNET,List.of(udp(TAILNET,52601,11)),BROWSER);
        check(selected.path().equals(TailnetRtcCandidates.VERIFIED)
                && selected.sdp().equals(HEADER+candidate(TAILNET,52601,"udp")), "forward only proven original UDP port on existing tailnet bind");
        String literal=HEADER+candidate(TAILNET,52601,"udp");
        check(TailnetRtcCandidates.select(literal,TAILNET,List.of(udp(TAILNET,52601,11)),BROWSER).sdp().equals(literal),
                "literal candidate remains unchanged");
        for(var rows:List.of(List.<TailnetRtcCandidates.Endpoint>of(),List.of(udp("10.99.1.3",52601,11)),
                List.of(udp("0.0.0.0",52601,11)),List.of(udp(TAILNET,52601,5)),List.of(udp(TAILNET,52602,11)),
                List.of(udp(TAILNET,52601,11),udp(null,52601,11)),List.of(udp(TAILNET,52601,11),udp("10.99.1.3",52601,11)))) {
            var rejected=TailnetRtcCandidates.select(original,TAILNET,rows,BROWSER);
            check(TailnetRtcCandidates.UNVERIFIED.equals(rejected.path())&&original.equals(rejected.sdp()),
                    "a missing, wildcard, wrong-owner or ambiguous endpoint never rewrites SDP");
        }
        String duplicate=original+candidate("second-name.local",52601,"udp");
        check(duplicate.equals(TailnetRtcCandidates.select(duplicate,TAILNET,List.of(udp(TAILNET,52601,11)),BROWSER).sdp()),
                "ambiguous browser aliases are left unchanged");
        check(TailnetRtcCandidates.forLocalSender(original,null).path()==null,"a different HTTP peer never triggers the lookup");
        check(TailnetRtcCandidates.forLocalSender(original,InetAddress.getByAddress(new byte[]{127,0,0,1})).path()==null,
                "local demo does not advertise a tailnet route");
        if (NativeDisplays.supportsPlatform()) {
            try(DatagramChannel own=DatagramChannel.open(StandardProtocolFamily.INET)) {
                own.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),0));
                int port=((InetSocketAddress)own.getLocalAddress()).getPort();
                check(TailnetRtcCandidates.read(Set.of(port)).contains(udp("127.0.0.1",port,ProcessHandle.current().pid())),
                        "IP Helper ABI yields correct local address, big-endian port and PID on Windows");
            }
        }
        System.out.println("PASS "+checked+" private endpoint checks (read-only metadata; no UDP packets)");
    }
}
