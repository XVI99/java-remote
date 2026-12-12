package localremote;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/** Pure fake-Process tests: no helper execution, login, network, browser, Robot or real desktop. */
public final class NetworkBridgeTest {
    private static int checks;
    private static Path temp, executable;
    private static void check(boolean condition, String name) {
        checks++;
        if (!condition) throw new AssertionError(name);
    }
    private static void reject(Runnable operation) {
        try { operation.run(); throw new AssertionError("invalid configuration accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static void await(BooleanSupplier condition, String name) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) { checks++; return; }
            Thread.sleep(5);
        }
        throw new AssertionError("timeout: " + name);
    }
    private static NetworkBridge bridge(String directory, NetworkBridge.Launcher launcher, long delay) {
        return new NetworkBridge(executable, 8080, "direct", temp.resolve(directory), launcher, delay);
    }
    private static String state(NetworkBridge bridge) { return (String)bridge.status().get("state"); }
    private static String argument(ProcessBuilder builder, String option) {
        return builder.command().get(builder.command().indexOf(option) + 1);
    }
    private static void validation() {
        for (int port : new int[]{-1, 0, 1023, 65536}) reject(() -> new NetworkBridge(executable, port, "direct"));
        for (String proxy : Arrays.asList(null, "", "DIRECT", "http://localhost:7890", "https://127.0.0.1:7890",
                "http://user:password@127.0.0.1:7890", "http://127.0.0.1:0", "http://127.0.0.1:65536",
                "http://127.0.0.1:7890/", "http://127.0.0.1:7890/a", "http://127.0.0.1:7890?q=a",
                "http://127.0.0.1:7890#secret", "http://127.0.0.1", "http://example.com:7890"))
            reject(() -> new NetworkBridge(executable, 8080, proxy));
        for (String proxy : List.of("direct", "http://127.0.0.1:1", "http://127.0.0.1:65535")) {
            try (NetworkBridge bridge = new NetworkBridge(executable, 1024, proxy)) {
                check(state(bridge).equals("disabled"), "construct disabled");
                check(bridge.status().get("enabled").equals(false), "construct not enabled");
            }
        }
        for (String url : List.of("https://host.tail.ts.net", "https://host.ts.net:443", "https://HOST.ts.net"))
            check(NetworkBridge.validPublicUrl(url), "official https URL");
        for (String url : Arrays.asList(null, "", "http://host.ts.net", "https://ts.net", "https://.ts.net",
                "https://host.ts.net.attacker.com", "https://host.ts.net/", "https://host.ts.net/path",
                "https://host.ts.net?secret=1", "https://host.ts.net#login", "https://user@host.ts.net",
                "https://host.ts.net:444", "https://host.ts.net.", "https://-host.ts.net", "https://host_.ts.net",
                "https://host..ts.net", "https://host.ts.net\\@evil.com", "https://" + "a".repeat(505) + ".ts.net"))
            check(!NetworkBridge.validPublicUrl(url), "unsafe URL rejected");
    }
    private static void commandAndIdentity() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<String> identity = new AtomicReference<>();
        FakeProcess process = new FakeProcess();
        Path stateDir = temp.resolve("identity");
        try (NetworkBridge bridge = new NetworkBridge(executable, 65535, "http://127.0.0.1:7890", stateDir, builder -> {
            launches.incrementAndGet();
            check(builder.command().size() == 10, "exact CLI arity");
            check(builder.command().get(0).equals(executable.toString()), "exact executable");
            check(argument(builder, "--backend").equals("http://127.0.0.1:65535"), "loopback backend");
            check(argument(builder, "--proxy").equals("http://127.0.0.1:7890"), "validated proxy");
            check(argument(builder, "--state-dir").equals(stateDir.toString()), "dedicated state");
            check(builder.command().get(9).equals("--public"), "explicit public flag");
            String host = argument(builder, "--hostname");
            check(host.matches("java-remote-[0-9a-f]{32}"), "opaque hostname");
            identity.set(host);
            check(builder.environment().keySet().stream().noneMatch(k -> k.equalsIgnoreCase("LOCALREMOTE_TOKEN")), "token removed");
            check(builder.redirectError() == ProcessBuilder.Redirect.INHERIT, "stderr only inherited by terminal");
            check(!builder.redirectErrorStream(), "stderr never parsed or stored");
            return process;
        }, 10)) {
            check(!Files.exists(stateDir), "constructor does not create state");
            check(launches.get() == 0, "constructor never launches");
            bridge.start(); bridge.start();
            await(() -> launches.get() == 1 && state(bridge).equals("waiting"), "explicit start");
            // No short readiness deadline: a live, silent helper waits for interactive authorization.
            Thread.sleep(8250);
            check(process.isAlive() && state(bridge).equals("waiting"), "login wait exceeds eight seconds");
            process.emit("{\"type\":\"ready\",\"mode\":\"funnel\",\"url\":\"https://host.tail.ts.net\"}\n");
            await(() -> state(bridge).equals("ready"), "ready protocol");
            Map<String,Object> status = bridge.status();
            check(status.keySet().equals(Set.of("enabled", "state", "publicUrl", "error", "restarts")), "safe status field allowlist");
            check(status.get("publicUrl").equals("https://host.tail.ts.net"), "public endpoint reported");
            check(!Json.stringify(status).contains(stateDir.toString()), "state path not exposed");
        }
        check(!process.isAlive(), "close terminates owned process");
        FakeProcess next = new FakeProcess();
        AtomicReference<String> reused = new AtomicReference<>();
        try (NetworkBridge bridge = bridge("identity", builder -> {
            reused.set(argument(builder, "--hostname")); return next;
        }, 10)) {
            bridge.start(); await(() -> reused.get() != null, "second identity read");
            check(identity.get().equals(reused.get()), "stable identity across bridge instances");
        }
    }
    private static void badOutput() throws Exception {
        int index = 0;
        for (String output : List.of("not-json\n", "[]\n", "{\"type\":\"ready\",\"mode\":\"funnel\",\"url\":\"https://evil.com\"}\n",
                "{\"type\":\"ready\",\"mode\":\"private\",\"url\":\"https://host.ts.net\"}\n",
                "{\"type\":\"error\",\"message\":\"SECRET https://login.example/token\"}\n", "x".repeat(3000) + "\n")) {
            List<FakeProcess> children = new CopyOnWriteArrayList<>();
            try (NetworkBridge bridge = bridge("bad" + index++, builder -> {
                FakeProcess process = new FakeProcess(); children.add(process); process.emit(output); return process;
            }, 10)) {
                bridge.start(); await(() -> state(bridge).equals("failed"), "bounded retries for invalid stdout");
                check(children.size() == 4 && bridge.status().get("restarts").equals(3), "at most three restarts");
                check(children.stream().noneMatch(Process::isAlive), "bad children all stopped");
                check(bridge.status().get("publicUrl").equals(""), "failure invalidates URL");
                String status = Json.stringify(bridge.status());
                check(!status.contains("SECRET") && !status.contains("login.example") && !status.contains("evil.com"), "no arbitrary helper content");
            }
        }
        FakeProcess malformed = new FakeProcess();
        try (NetworkBridge bridge = bridge("utf8", builder -> malformed, 60_000)) {
            bridge.start(); await(() -> state(bridge).equals("waiting"), "utf8 process started");
            malformed.emitBytes(new byte[]{(byte)0xff, '\n'});
            await(() -> state(bridge).equals("retrying"), "strict utf8");
        }
        FakeProcess eof = new FakeProcess();
        try (NetworkBridge bridge = bridge("eof", builder -> eof, 60_000)) {
            bridge.start(); await(() -> state(bridge).equals("waiting"), "EOF process started");
            eof.stdout.end(); await(() -> state(bridge).equals("retrying"), "EOF rejected");
        }
    }
    private static void lifecycle() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        List<FakeProcess> children = new CopyOnWriteArrayList<>();
        NetworkBridge bridge = bridge("retry-close", builder -> {
            launches.incrementAndGet(); FakeProcess process = new FakeProcess(); children.add(process); return process;
        }, 1000);
        bridge.start(); await(() -> state(bridge).equals("waiting"), "retry process started");
        children.get(0).emit("{\"type\":\"ready\",\"mode\":\"funnel\",\"url\":\"https://host.ts.net\"}\n");
        await(() -> state(bridge).equals("ready"), "ready before death");
        children.get(0).destroy();
        check(bridge.status().get("publicUrl").equals(""), "exit URL immediately invalidated");
        await(() -> state(bridge).equals("retrying"), "retry scheduled");
        long start = System.nanoTime(); bridge.close();
        check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000, "close bounded");
        Thread.sleep(1100);
        check(launches.get() == 1 && state(bridge).equals("closed"), "close cancels backoff");
        bridge.start(); bridge.close(); check(launches.get() == 1, "cannot restart closed bridge");

        CountDownLatch entering = new CountDownLatch(1), release = new CountDownLatch(1);
        FakeProcess late = new FakeProcess();
        NetworkBridge concurrent = bridge("concurrent", builder -> {
            entering.countDown();
            // Model a native launch that does not complete immediately on interruption.
            boolean interrupted = false;
            while (true) { try { release.await(); break; } catch (InterruptedException ex) { interrupted = true; } }
            if (interrupted) Thread.currentThread().interrupt();
            return late;
        }, 10);
        concurrent.start(); check(entering.await(3, TimeUnit.SECONDS), "startup entered");
        Thread closer = new Thread(concurrent::close); closer.start();
        await(() -> state(concurrent).equals("closed"), "close racing launch");
        release.countDown(); closer.join(3000);
        check(!closer.isAlive(), "concurrent close returns");
        await(() -> !late.isAlive(), "late process reaped");
        check(concurrent.status().get("publicUrl").equals(""), "late startup cannot publish");

        AtomicInteger missingLaunches = new AtomicInteger();
        try (NetworkBridge missing = new NetworkBridge(temp.resolve("missing.exe"), 8080, "direct", temp.resolve("missing-state"),
                builder -> { missingLaunches.incrementAndGet(); return new FakeProcess(); }, 10)) {
            missing.start(); await(() -> state(missing).equals("failed"), "missing helper fails safely");
            check(missingLaunches.get() == 0, "missing helper never executed");
        }
        Path badId = Files.createDirectories(temp.resolve("bad-id"));
        Files.writeString(badId.resolve("java-host-id"), "x".repeat(10000));
        try (NetworkBridge invalidId = bridge("bad-id", builder -> { throw new AssertionError("invalid id launched"); }, 10)) {
            invalidId.start(); await(() -> state(invalidId).equals("failed"), "oversized identity rejected");
        }
        try (NetworkBridge failedLaunch = bridge("launch-io", builder -> { throw new IOException("SECRET login URL"); }, 10)) {
            failedLaunch.start(); await(() -> state(failedLaunch).equals("failed"), "launcher exception bounded retry");
            check(!Json.stringify(failedLaunch.status()).contains("SECRET"), "exception text hidden");
        }
    }
    public static void main(String[] args) throws Exception {
        temp = Files.createTempDirectory("java-remote-network-test-").toAbsolutePath();
        executable = Files.createFile(temp.resolve("network-helper.exe")); // Inert marker, NEVER executed.
        try {
            validation(); commandAndIdentity(); badOutput(); lifecycle();
            System.out.println("PASS " + checks + " network checks (fake Process only; no network/login/desktop)");
        } finally {
            // Only this test's newly-created, known absolute temporary tree is removed.
            try (Stream<Path> paths = Files.walk(temp)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
    private static final class FakeProcess extends Process {
        final Pipe stdout = new Pipe();
        private boolean alive = true;
        void emit(String text) { emitBytes(text.getBytes(StandardCharsets.UTF_8)); }
        void emitBytes(byte[] bytes) { for (byte b : bytes) stdout.queue.add(b & 255); }
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public synchronized int waitFor() throws InterruptedException { while (alive) wait(); return 1; }
        @Override public synchronized boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            long end = System.nanoTime() + unit.toNanos(timeout);
            while (alive) { long remaining = end - System.nanoTime(); if (remaining <= 0) break; TimeUnit.NANOSECONDS.timedWait(this, remaining); }
            return !alive;
        }
        @Override public synchronized int exitValue() { if (alive) throw new IllegalThreadStateException(); return 1; }
        @Override public synchronized void destroy() { alive = false; stdout.end(); notifyAll(); }
        @Override public Process destroyForcibly() { destroy(); return this; }
        @Override public synchronized boolean isAlive() { return alive; }
        @Override public Stream<ProcessHandle> descendants() { return Stream.empty(); }
    }
    private static final class Pipe extends InputStream {
        final BlockingQueue<Integer> queue = new LinkedBlockingQueue<>();
        private boolean ended;
        void end() { queue.offer(-1); }
        @Override public int read() throws IOException {
            if (ended) return -1;
            try { int value = queue.take(); if (value == -1) ended = true; return value; }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int first = read(); if (first == -1) return -1;
            bytes[offset] = (byte)first; int count = 1;
            while (count < length) { Integer value = queue.poll(); if (value == null) break;
                if (value == -1) { ended = true; break; } bytes[offset + count++] = (byte)(int)value;
            }
            return count;
        }
        @Override public void close() { end(); }
    }
}
