package localremote;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Canonical, bounded signaling for one H.264 track. The HTTP peer, not SDP, supplies remote network identity. */
final class NativeVideoSdp {
    static final int MAX_BYTES = 16_384;
    private static final Pattern ASCII = Pattern.compile("[\\x20-\\x7e\\t\\r\\n]+");
    private static final Pattern MEDIA = Pattern.compile("m=video [1-9][0-9]{0,4} UDP/TLS/RTP/SAVPF [0-9]+(?: +[0-9]+)*");
    private static final Pattern DIRECTIONS = Pattern.compile("a=(sendrecv|sendonly|recvonly|inactive)");
    private static final Pattern RTPMAP = Pattern.compile("a=rtpmap:([0-9]{1,3}) H264/90000", Pattern.CASE_INSENSITIVE);
    private static final Pattern FMTP = Pattern.compile("a=fmtp:([0-9]{1,3}) (.+)");
    private static final Pattern MODE1 = Pattern.compile("(?:^|;)\\s*packetization-mode=1\\s*(?:;|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MID = Pattern.compile("a=mid:[A-Za-z0-9_-]{1,32}");
    private static final Pattern UFRAG = Pattern.compile("a=ice-ufrag:[A-Za-z0-9+/]{4,256}");
    private static final Pattern PWD = Pattern.compile("a=ice-pwd:[A-Za-z0-9+/]{22,256}");
    private static final Pattern FINGERPRINT = Pattern.compile("a=fingerprint:sha-256 (?:[0-9a-f]{2}:){31}[0-9a-f]{2}", Pattern.CASE_INSENSITIVE);
    private static final Pattern CANDIDATE = Pattern.compile("[0-9A-Za-z+/_-]{1,32}");

    private NativeVideoSdp() { }

    static boolean tailnet(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        byte[] bytes = address.getAddress();
        return (bytes[0] & 255) == 100 && (bytes[1] & 0xc0) == 64;
    }

    static String offer(String input, String peer) { return checked(input, peer, false); }
    static String answer(String input, String host) { return checked(input, host, true); }

    private static String checked(String input, String expectedAddress, boolean answer) {
        if (input.length() < 32 || input.length() > MAX_BYTES || !ASCII.matcher(input).matches()) throw invalid();
        String[] lines = input.stripTrailing().split("\\r?\\n");
        if (lines.length < 6 || lines.length > 256 || !lines[0].equals("v=0")) throw invalid();
        List<String> out = new ArrayList<>(lines.length);
        Set<Integer> payloads = new LinkedHashSet<>(), h264 = new HashSet<>(), mode1 = new HashSet<>();
        Set<String> candidates = new LinkedHashSet<>();
        int mlines = 0, directions = 0, mids = 0, gatherLines = 0, mux = 0;
        boolean ufrag = false, pwd = false, fingerprint = false, setup = false, ended = false;
        String direction = answer ? "a=sendonly" : "a=recvonly";
        for (String original : lines) {
            if (original.length() > 1024 || original.indexOf('\r') != -1) throw invalid();
            String line = original.stripTrailing();
            if (line.isEmpty()) continue;
            if (line.startsWith("m=")) {
                if (++mlines != 1 || !MEDIA.matcher(line).matches()) throw invalid();
                String[] fields = line.split(" +");
                if (fields.length > 67 || Integer.parseInt(fields[1]) > 65_535) throw invalid();
                for (int i = 3; i < fields.length; i++) {
                    if (!fields[i].matches("[0-9]{1,3}")) throw invalid();
                    int id = Integer.parseInt(fields[i]);
                    if (id > 127 || !payloads.add(id)) throw invalid();
                }
            } else if (DIRECTIONS.matcher(line).matches()) {
                if (++directions != 1 || !line.equals(direction)) throw invalid();
            } else if (line.startsWith("a=candidate:")) {
                if (++gatherLines > 32) throw invalid();
                String allowed = candidate(line, expectedAddress);
                if (allowed != null && mlines == 1) candidates.add(allowed);
                else if (answer) throw invalid();
                continue;
            } else if (line.equals("a=end-of-candidates")) {
                ended = true;
                continue;
            } else if (line.startsWith("a=remote-candidates:") || line.startsWith("a=rtcp:") || line.equals("a=ice-lite")) {
                // The receiver initiates full ICE. Never pass SDP addresses other than the vetted UDP candidates.
                if (line.equals("a=ice-lite")) throw invalid();
                continue;
            } else if (line.startsWith("c=")) {
                if (mlines > 1) throw invalid();
                line = "c=IN IP4 0.0.0.0";
            } else if (MID.matcher(line).matches() && mlines == 1) {
                mids++;
            } else if (line.equals("a=rtcp-mux") && mlines == 1) {
                mux++;
            } else if (UFRAG.matcher(line).matches()) {
                ufrag = true;
            } else if (PWD.matcher(line).matches()) {
                pwd = true;
            } else if (FINGERPRINT.matcher(line).matches()) {
                fingerprint = true;
            } else if (line.startsWith("a=setup:")) {
                if (answer ? !line.equals("a=setup:active") && !line.equals("a=setup:passive")
                        : !line.equals("a=setup:actpass")) throw invalid();
                setup = true;
            }
            if (mlines == 1) {
                var map = RTPMAP.matcher(line);
                var fmtp = FMTP.matcher(line);
                if (map.matches()) h264.add(Integer.parseInt(map.group(1)));
                if (fmtp.matches() && MODE1.matcher(fmtp.group(2)).find()) mode1.add(Integer.parseInt(fmtp.group(1)));
            }
            out.add(line);
        }
        if (mlines != 1 || directions != 1 || mids != 1 || mux != 1 || !ufrag || !pwd || !fingerprint || !setup
                || candidates.size() > 8 || answer && (candidates.size() != 1 || payloads.size() != 1)) throw invalid();
        if (payloads.stream().noneMatch(p -> p >= 96 && h264.contains(p) && mode1.contains(p)))
            throw new IllegalArgumentException("此浏览器没有提供可用的 H.264 视频自检格式。");
        out.addAll(candidates);
        // Without a numeric iPad candidate, let iPad initiate ICE to the Windows host endpoint.
        if (answer && ended) out.add("a=end-of-candidates");
        String result = String.join("\r\n", out) + "\r\n";
        if (result.length() > MAX_BYTES) throw invalid();
        return result;
    }

    private static String candidate(String line, String address) {
        String[] fields = line.substring("a=candidate:".length()).split("[ \\t]+");
        if (fields.length < 8 || !CANDIDATE.matcher(fields[0]).matches() || !fields[1].equals("1")
                || !fields[2].equalsIgnoreCase("udp") || !fields[3].matches("[0-9]{1,10}") || !fields[4].equals(address)
                || !fields[5].matches("[1-9][0-9]{0,4}") || !fields[6].equals("typ") || !fields[7].equalsIgnoreCase("host")) return null;
        long priority = Long.parseLong(fields[3]);
        int port = Integer.parseInt(fields[5]);
        if (port < 1024 || port > 65_535 || priority < 1 || priority > 0xffff_ffffL) return null;
        return "a=candidate:" + fields[0] + " 1 UDP " + priority + " " + address + " " + port + " typ host";
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("视频自检的协商信息无效，或不符合单路私网 H.264 要求。");
    }
}
