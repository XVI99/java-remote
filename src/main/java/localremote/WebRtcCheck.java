package localremote;

import java.net.InetAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Bounded, in-memory signaling for the synthetic video page. No desktop lease or server media sockets. */
final class WebRtcCheck {
    private static final int MAX_ROOMS = 4;
    private static final long TTL = TimeUnit.MINUTES.toNanos(3);
    private static final long ATTEMPT_WINDOW = TimeUnit.SECONDS.toNanos(30);
    private static final Pattern MEDIA = Pattern.compile("m=video [1-9][0-9]{0,4} UDP/TLS/RTP/SAVPF [0-9 ]+");
    private static final Pattern DIRECTION = Pattern.compile("a=(sendrecv|sendonly|recvonly|inactive)");
    private static final Pattern MDNS = Pattern.compile("[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.local");
    private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
    private static final Pattern LOCAL_IPV6 = Pattern.compile("(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):[0-9a-f:]+|::1");
    record Result(int status, Map<String,Object> body) {}
    private final SecureRandom random = new SecureRandom();
    private final Map<String,Room> rooms = new HashMap<>();
    private final LongSupplier clock;
    private long retryAt;
    private int attempts;
    private boolean closed;

    WebRtcCheck() { this(System::nanoTime); }
    WebRtcCheck(LongSupplier clock) { this.clock = clock; }

    Result route(Map<String,Object> request) { return route(request,null); }

    Result route(Map<String,Object> request, InetAddress sameHostSender) {
        if ("answer".equals(request.get("op"))) return publishAnswer(request,sameHostSender);
        return routeInMemory(request);
    }

    private synchronized Result routeInMemory(Map<String,Object> request) {
        if (closed) return error(410,"自检服务已停止。");
        long now = clock.getAsLong();
        expire(now);
        String op = field(request,"op");
        return switch (op) {
            case "open" -> {
                requireKeys(request,"op","sdp");
                if (rooms.size() >= MAX_ROOMS) yield error(429,"已有自检在等配对。请先关闭旧的自检页，或等短码到期。");
                String offer = checkedSdp(field(request,"sdp"),"recvonly");
                String code;
                do { code = String.format(Locale.ROOT,"%06d",random.nextInt(1_000_000)); } while (rooms.containsKey(code));
                Room room = new Room(code,secret(),offer,now + TTL);
                rooms.put(code,room);
                yield new Result(201,Map.of("code",code,"key",room.receiver));
            }
            case "join" -> {
                requireKeys(request,"op","code");
                if (attempts == 0 || now - retryAt >= 0) { attempts = 0; retryAt = now + ATTEMPT_WINDOW; }
                if (attempts >= 8) yield error(429,"短码试了太多次，请等 30 秒再试。");
                String code = field(request,"code");
                if (!code.matches("[0-9]{6}")) throw new IllegalArgumentException("请输入 iPad 页面显示的 6 位码。");
                Room room = rooms.get(code);
                if (room == null || room.sender != null) {
                    attempts++;
                    yield error(404,"配对码不对、已用过或已到期。请核对，或在 iPad 点停止后重新开始接收。");
                }
                room.sender = secret();
                String offer = room.offer;
                room.offer = null;
                yield new Result(200,Map.of("key",room.sender,"sdp",offer));
            }
            case "poll" -> {
                String key = field(request,"key");
                if (request.containsKey("stats")) {
                    requireKeys(request,"op","key","stats");
                    Room room=find(key,false);
                    if(room==null)yield error(410,"自检已停止或到期，请从 iPad 重新开始接收。");
                    room.stats=report(request.get("stats"));
                    yield new Result(200,Map.of("ok",true));
                }
                requireKeys(request,"op","key");
                Room room = find(key,true);
                if (room != null) {
                    Map<String,Object> result=new HashMap<>();
                    if(room.answer==null)result.put("pending",true);else result.put("sdp",room.answer);
                    if(room.candidatePath!=null)result.put("candidatePath",room.candidatePath);
                    if(room.stats!=null)result.put("sender",room.stats);
                    yield new Result(200,result);
                }
                if (find(key,false) != null) yield new Result(200,Map.of("ok",true));
                yield error(410,"自检已停止或到期，请从 iPad 重新开始接收。");
            }
            case "close" -> {
                requireKeys(request,"op","key");
                String key = field(request,"key");
                Room room = find(key,true);
                if (room == null) room = find(key,false);
                if (room != null) rooms.remove(room.code);
                yield new Result(200,Map.of("ok",true));
            }
            default -> error(400,"未知自检请求。");
        };
    }

    private Result publishAnswer(Map<String,Object> request, InetAddress sameHostSender) {
        requireKeys(request,"op","key","sdp");
        String key=field(request,"key");
        final Room room;
        final String sdp;
        synchronized (this) {
            expire(clock.getAsLong());
            room=find(key,false);
            if (room==null) return error(410,"配对已结束，请从 iPad 重新开始接收。");
            if (room.answer!=null||room.answerPending) return error(409,"此短码已经在处理发送端答复。");
            sdp=checkedSdp(field(request,"sdp"),"sendonly");
            room.answerPending=true;
        }
        // IP Helper is only a diagnostic lookup, performed outside the room/lease locks with a time budget.
        var selected=TailnetRtcCandidates.forLocalSender(sdp,sameHostSender);
        synchronized (this) {
            expire(clock.getAsLong());
            if (rooms.get(room.code)!=room) return error(410,"配对已结束，请从 iPad 重新开始接收。");
            room.answerPending=false;
            room.answer=selected.sdp();
            room.candidatePath=selected.path();
            return new Result(200,room.candidatePath==null ? Map.of("ok",true) : Map.of("ok",true,"candidatePath",room.candidatePath));
        }
    }

    synchronized void expire() { expire(clock.getAsLong()); }
    private void expire(long now) { rooms.values().removeIf(room -> now - room.until >= 0); }
    synchronized void close() { closed = true; rooms.clear(); }

    private Room find(String key, boolean receiver) {
        if (!key.matches("[A-Za-z0-9_-]{32}")) return null;
        byte[] raw = key.getBytes(StandardCharsets.US_ASCII);
        for (Room room : rooms.values()) {
            String known = receiver ? room.receiver : room.sender;
            if (known != null && MessageDigest.isEqual(raw,known.getBytes(StandardCharsets.US_ASCII))) return room;
        }
        return null;
    }
    private String secret() {
        byte[] key = new byte[24];
        random.nextBytes(key);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
    }
    private static final class Room {
        final String code,receiver;
        final long until;
        String sender,offer,answer,candidatePath;
        boolean answerPending;
        Map<String,Object> stats;
        Room(String code,String receiver,String offer,long until) {
            this.code=code;this.receiver=receiver;this.offer=offer;this.until=until;
        }
    }
    private static Result error(int status,String reason) { return new Result(status,Map.of("error",reason)); }
    private static String field(Map<String,Object> request,String name) {
        if (!(request.get(name) instanceof String text)) throw new IllegalArgumentException("自检请求参数不完整。");
        return text;
    }
    private static void requireKeys(Map<String,Object> request,String... keys) {
        if (!request.keySet().equals(Set.of(keys))) throw new IllegalArgumentException("自检请求参数不正确。");
    }

    /** Only diagnostic enums and counters can cross to the receiver. No addresses, text or session data. */
    private static Map<String,Object> report(Object value) {
        if(!(value instanceof Map<?,?> m)||!m.keySet().equals(Set.of("ice","peer","dtls","codec","frames","packets","card")))
            throw new IllegalArgumentException("测试诊断格式无效。");
        String ice=enumValue(m.get("ice"),Set.of("unknown","new","checking","connected","completed","disconnected","failed","closed"));
        String peer=enumValue(m.get("peer"),Set.of("unknown","new","connecting","connected","disconnected","failed","closed"));
        String dtls=enumValue(m.get("dtls"),Set.of("unknown","new","connecting","connected","failed","closed"));
        if(!(m.get("codec") instanceof String codec)||!Set.of("-","H264","H265","HEVC","VP8","VP9","AV1","AV1X").contains(codec))
            throw new IllegalArgumentException("测试诊断编码无效。");
        return Map.of("ice",ice,"peer",peer,"dtls",dtls,"codec",codec,"frames",counter(m.get("frames")),
                "packets",counter(m.get("packets")),"card",counter(m.get("card")));
    }
    private static String enumValue(Object value,Set<String> allowed) {
        if(value instanceof String s&&allowed.contains(s))return s;
        throw new IllegalArgumentException("测试诊断状态无效。");
    }
    private static long counter(Object value) {
        if(value instanceof Long n&&n>=-1&&n<=9_007_199_254_740_991L)return n;
        throw new IllegalArgumentException("测试诊断计数无效。");
    }

    static String checkedSdp(String sdp,String expectedDirection) {
        if (sdp.length() < 32 || sdp.length() > 16384 || !sdp.matches("[\\x20-\\x7e\\t\\r\\n]+"))
            throw new IllegalArgumentException("测试视频协商信息格式或长度不正确。");
        String[] lines = sdp.stripTrailing().split("\\r?\\n");
        int media=0, directions=0, candidates=0;
        if (!lines[0].equals("v=0") || lines.length > 256) throw new IllegalArgumentException("无效测试协商信息。");
        for (String line : lines) {
            if (line.indexOf('\r') >= 0 || line.length() > 1024) throw new IllegalArgumentException("无效测试协商信息。");
            if (line.startsWith("m=")) {
                if (++media != 1 || !MEDIA.matcher(line).matches()) throw new IllegalArgumentException("只支持单路测试视频。");
            } else if (DIRECTION.matcher(line).matches()) {
                if (++directions != 1 || !line.equals("a="+expectedDirection)) throw new IllegalArgumentException("测试视频方向不正确。");
            } else if (line.startsWith("a=candidate:")) {
                String[] parts=line.split("\\s+");
                if (++candidates > 32 || parts.length<8 || !parts[6].equals("typ") || !parts[7].equalsIgnoreCase("host")
                        || !localAddress(parts[4])) throw new IllegalArgumentException("测试只接受本地或私网 host 候选。");
            }
        }
        if (media!=1||directions!=1||candidates<1) throw new IllegalArgumentException("浏览器没有提供可用的私网视频候选。");
        return String.join("\r\n",lines)+"\r\n";
    }

    private static boolean localAddress(String address) {
        String a=address.toLowerCase(Locale.ROOT);
        if(a.length()>253)return false;
        if(MDNS.matcher(a).matches()||LOCAL_IPV6.matcher(a).matches())return true;
        if(!IPV4.matcher(a).matches())return false;
        String[] parts=a.split("\\.");
        int n=Integer.parseInt(parts[0]), m=Integer.parseInt(parts[1]);
        if(n>255||m>255||Integer.parseInt(parts[2])>255||Integer.parseInt(parts[3])>255)return false;
        return n==10||n==127||n==100&&m>=64&&m<=127||n==172&&m>=16&&m<=31||n==192&&m==168||n==169&&m==254;
    }
}
