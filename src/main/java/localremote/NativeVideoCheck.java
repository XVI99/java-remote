package localremote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Locally armed, synthetic-only video. No desktop authentication, capture, input or pairing side effects. */
final class NativeVideoCheck implements AutoCloseable {
    record Result(int status, Map<String, Object> body) { }
    record Invite(String code, int seconds) { }
    record LocalView(String state, String reason, String code, long encoded, long submitted, int seconds) {
        boolean active() { return Set.of("starting", "connecting", "connected", "disconnected").contains(state); }
    }
    @FunctionalInterface interface Launcher { Process start(String bind, String peer) throws IOException; }

    private static final long CODE_LIFETIME = TimeUnit.MINUTES.toNanos(3);
    private static final long MEDIA_LIMIT = TimeUnit.SECONDS.toNanos(85);
    private static final long POLL_LEASE = TimeUnit.SECONDS.toNanos(10);
    private static final long RESULT_LIFETIME = TimeUnit.MINUTES.toNanos(1);
    private static final Set<String> STREAM_STATES = Set.of("connecting", "connected", "disconnected");
    private static final Set<String> END_REASONS = Set.of("ok", "stopped", "ice_timeout", "invalid_offer", "encode_failed", "internal_error");
    private static final int MAX_SAMPLES = 10_000;
    private static final String HELPER = "rtc-synthetic.exe";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String bind;
    private final Launcher launcher;
    private final LongSupplier clock;
    private final ExecutorService media = Executors.newSingleThreadExecutor(WorkerBridge.daemon("native-video-check"));
    private String code, lastCode;
    private long codeUntil, throttleUntil;
    private int misses;
    private boolean closed;
    private Attempt attempt;

    static NativeVideoCheck bundled(InetAddress address) {
        var bundle=NativeMediaBundle.available(address,HELPER);
        return bundle==null?null:new NativeVideoCheck(address.getHostAddress(),System::nanoTime,
                (host,peer)->bundle.start("--bind",host,"--peer",peer));
    }

    NativeVideoCheck(String bind, LongSupplier clock, Launcher launcher) {
        this.bind = bind;
        this.clock = clock;
        this.launcher = launcher;
    }

    /** Invoked by a physical Windows action, never by an HTTP route. */
    synchronized Invite arm() {
        long now = clock.getAsLong();
        tick(now);
        if (closed || attempt != null && !attempt.reaped) return null;
        if (code == null) {
            attempt = null;
            do { code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000)); }
            while (code.equals(lastCode));
            lastCode = code;
            codeUntil = now + CODE_LIFETIME;
            misses = 0;
        }
        return new Invite(code, secondsLeft(now));
    }

    private int secondsLeft(long now) { return (int) TimeUnit.NANOSECONDS.toSeconds(codeUntil - now + 999_999_999L); }

    synchronized LocalView localView() {
        long now = clock.getAsLong();
        tick(now);
        if (code != null) return new LocalView("waiting",null,code,0,0,secondsLeft(now));
        if (attempt == null) return new LocalView("idle",null,null,0,0,0);
        return new LocalView(attempt.state,attempt.reason,null,attempt.encoded,attempt.submitted,0);
    }

    synchronized void stopLocal() {
        code = null;
        if (attempt != null) finish(attempt, "finished", "stopped", clock.getAsLong());
    }

    synchronized Result route(InetAddress address, Map<String, Object> request) {
        long now = clock.getAsLong();
        tick(now);
        if (closed || !NativeVideoSdp.tailnet(address) || address.getHostAddress().equals(bind))
            return error(404, "此连接不支持原生视频自检。");
        String peer = address.getHostAddress(), op = text(request, "op");
        return switch (op) {
            case "start" -> {
                keys(request, "op", "code", "sdp");
                String supplied = text(request, "code");
                if (!supplied.matches("[0-9]{6}")) throw new IllegalArgumentException("请输入 Windows 上的 6 位自检码。");
                if (code == null) yield error(404, "测试码已失效，请在 Windows 点击原生视频自检。");
                if (misses >= 8 && now - throttleUntil < 0) yield error(429, "输入次数过多，请稍后再试或在 Windows 重新生成。");
                if (misses == 0 || now - throttleUntil >= 0) { misses = 0; throttleUntil = now + TimeUnit.SECONDS.toNanos(30); }
                if (!sameSecret(code, supplied)) {
                    misses++;
                    yield error(404, "测试码不正确或已用过，请核对 Windows 上的数字。");
                }
                String offer = NativeVideoSdp.offer(text(request, "sdp"), peer);
                code = null;  // A validated request consumes it before any worker can start.
                byte[] key = new byte[24];
                RANDOM.nextBytes(key);
                Attempt next = new Attempt(peer, Base64.getUrlEncoder().withoutPadding().encodeToString(key), now);
                attempt = next;
                media.execute(() -> run(next, offer));
                yield new Result(202, Map.of("key", next.key, "state", next.state));
            }
            case "poll", "close" -> {
                keys(request, "op", "key");
                String key = text(request, "key");
                Attempt active = attempt;
                if (active == null || !peer.equals(active.peer) || !key.matches("[A-Za-z0-9_-]{32}") || !sameSecret(active.key, key))
                    yield error(410, "这轮原生视频自检已结束，请在 Windows 重新生成测试码。");
                if (op.equals("close")) {
                    finish(active, "finished", "stopped", now);
                    yield new Result(200, Map.of("ok", true));
                }
                active.seen = now;
                yield new Result(200, active.snapshot());
            }
            default -> error(400, "无效的原生视频自检请求。");
        };
    }

    synchronized void tick() { tick(clock.getAsLong()); }
    private void tick(long now) {
        if (code != null && now - codeUntil >= 0) code = null;
        Attempt active = attempt;
        if (active == null) return;
        if (!active.done && (now - active.started >= MEDIA_LIMIT || now - active.seen >= POLL_LEASE))
            finish(active, "failed", "expired", now);
        if (active.done && active.reaped && now - active.ended >= RESULT_LIFETIME) attempt = null;
    }

    private boolean live(Attempt active) { return !closed && attempt == active && !active.done; }

    private void run(Attempt active, String offer) {
        Process process = null;
        try {
            synchronized(this) { if(!live(active)) return; }
            process = launcher.start(bind, active.peer);
            synchronized (this) {
                active.process = process;
                if (!live(active)) return;
            }
            // Keep stdin open while reading stdout. Guard on cancellation and parent pipe EOF independently.
            var input = process.getOutputStream();
            byte[] sdp = offer.getBytes(StandardCharsets.US_ASCII);
            input.write(("OFFER " + sdp.length + "\n").getBytes(StandardCharsets.US_ASCII));
            input.write(sdp);
            input.flush();
            try (var pipe = new BufferedInputStream(process.getInputStream(), 4096)) {
                while (true) {
                    String line = line(pipe);
                    if (line == null) throw new EOFException("native video message expected");
                    String[] fields = line.split(" ", -1);
                    switch (fields[0]) {
                        case "ANSWER" -> {
                            if (fields.length != 2 || !fields[1].matches("[1-9][0-9]{0,4}")) throw new IOException("answer length");
                            int length = Integer.parseInt(fields[1]);
                            if (length > NativeVideoSdp.MAX_BYTES) throw new IOException("answer too large");
                            byte[] packet = pipe.readNBytes(length);
                            if (packet.length != length) throw new EOFException("answer truncated");
                            String answer = NativeVideoSdp.answer(new String(packet,StandardCharsets.US_ASCII),bind);
                            synchronized (this) {
                                if (!live(active)) return;
                                if (active.answer != null) throw new IOException("duplicate answer");
                                active.answer = answer;
                                active.state = "connecting";
                            }
                        }
                        case "STAT" -> {
                            if (fields.length != 4 || !STREAM_STATES.contains(fields[1])) throw new IOException("state frame");
                            long encoded = count(fields[2]), submitted = count(fields[3]);
                            synchronized (this) {
                                if (!live(active)) return;
                                if (active.answer == null || encoded < active.encoded || submitted < active.submitted || submitted > encoded)
                                    throw new IOException("invalid media progress");
                                active.state = fields[1];
                                active.encoded = encoded;
                                active.submitted = submitted;
                            }
                        }
                        case "END" -> {
                            if (fields.length != 2 || !END_REASONS.contains(fields[1])) throw new IOException("exit reason");
                            String reason = fields[1];
                            synchronized (this) {
                                if (live(active)) finish(active, reason.equals("ok") || reason.equals("stopped") ? "finished" : "failed",
                                        reason,clock.getAsLong());
                            }
                            return;
                        }
                        default -> throw new IOException("unknown native video response");
                    }
                }
            }
        } catch (IOException | RuntimeException failure) {
            synchronized (this) {
                if (live(active)) finish(active,"failed",process==null?"child_start_failed":"protocol_error",clock.getAsLong());
            }
        } finally {
            terminate(process);
            if (process == null || !process.isAlive()) {
                synchronized (this) { active.reaped = true; }
            } else {
                Process exited = process;
                exited.onExit().thenRun(() -> { synchronized (this) { active.reaped = true; } });
            }
        }
    }

    private void finish(Attempt active, String state, String reason, long now) {
        if (active.done) return;
        active.done = true;
        active.state = state;
        active.reason = reason;
        active.ended = now;
        active.answer = null; // Keep metrics for the receiver, not ICE credentials after stopping.
        terminate(active.process);
    }

    private static void terminate(Process process) {
        // Only a process started for this invitation; never match executable names or stop the remote listener.
        try { if (process != null && process.isAlive()) process.destroyForcibly(); }
        catch (RuntimeException ignored) { /* Native process also enforces an independent EOF / elapsed deadline. */ }
    }
    private static String line(InputStream input) throws IOException {
        var out = new ByteArrayOutputStream(64);
        for (int next; (next = input.read()) != -1; ) {
            if (next == '\n') return out.toString(StandardCharsets.US_ASCII);
            if (out.size() == 96 || next < 32 || next > 126) throw new IOException("native video status line");
            out.write(next);
        }
        if (out.size() != 0) throw new EOFException("native video status line truncated");
        return null;
    }
    private static long count(String n) throws IOException {
        if (n.matches("[0-9]{1,5}")) {
            long value = Long.parseLong(n);
            if (value <= MAX_SAMPLES) return value;
        }
        throw new IOException("native video counter");
    }
    private static String text(Map<String, Object> request, String name) {
        if (request.get(name) instanceof String s) return s;
        throw new IllegalArgumentException("原生视频自检参数不完整。");
    }
    private static void keys(Map<String, Object> request, String... names) {
        if (!request.keySet().equals(Set.of(names))) throw new IllegalArgumentException("无效的原生视频自检字段。");
    }
    private static boolean sameSecret(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII),b.getBytes(StandardCharsets.US_ASCII));
    }
    private static Result error(int status, String message) { return new Result(status,Map.of("error",message)); }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        stopLocal();
        media.shutdown();
    }

    private static final class Attempt {
        final String peer, key;
        final long started;
        String state = "starting", reason, answer;
        long seen, ended, encoded, submitted;
        boolean done, reaped;
        Process process;
        Attempt(String peer, String key, long now) { this.peer = peer; this.key = key; started = seen = now; }
        Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("state", state);
            result.put("encoded", encoded);
            result.put("submitted", submitted);
            if (reason != null) result.put("reason", reason);
            if (answer != null) result.put("sdp", answer);
            return result;
        }
    }
}
