package localremote;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;

/** Optional userspace tsnet/Funnel child. Construction never starts a process or creates state. */
final class NetworkBridge implements AutoCloseable {
    @FunctionalInterface interface Launcher { Process launch(ProcessBuilder builder) throws IOException; }
    private static final int MAX_LINE = 2048, MAX_RESTARTS = 3;
    private final Path executable, stateDir;
    private final int backendPort;
    private final String proxy;
    private final Launcher launcher;
    private final long retryMillis;
    private final Object lock = new Object();
    private final ExecutorService supervisor = Executors.newSingleThreadExecutor(daemon("network-supervisor"));
    private boolean started, closed;
    private int restarts;
    private String state = "disabled", publicUrl = "", error = "";
    private Child current;

    NetworkBridge(Path executable, int backendPort, String proxy) {
        this(executable, backendPort, proxy, defaultStateDirectory(), ProcessBuilder::start, 1000);
    }

    // Package-private injection: tests never execute an actual helper, contact a network, or touch user state.
    NetworkBridge(Path executable, int backendPort, String proxy, Path stateDir, Launcher launcher, long retryMillis) {
        if (executable == null || stateDir == null || launcher == null) throw new IllegalArgumentException("网络组件配置无效");
        if (backendPort < 1024 || backendPort > 65535) throw new IllegalArgumentException("本机端口无效");
        validateProxy(proxy);
        if (!stateDir.isAbsolute() || retryMillis < 1 || retryMillis > 60_000) throw new IllegalArgumentException("网络组件配置无效");
        this.executable = executable.toAbsolutePath().normalize();
        this.backendPort = backendPort;
        this.proxy = proxy;
        this.stateDir = stateDir.normalize();
        this.launcher = launcher;
        this.retryMillis = retryMillis;
    }

    /** Explicit opt-in; asynchronous and idempotent. A closed bridge cannot be restarted. */
    void start() {
        synchronized (lock) {
            if (closed || started) return;
            started = true;
            state = "starting";
            supervisor.execute(this::supervise);
        }
    }

    Map<String, Object> status() {
        synchronized (lock) {
            // Do not keep advertising an endpoint between child exit and the next supervisor tick.
            if (!closed && current != null && !current.process.isAlive()) {
                publicUrl = "";
                if (state.equals("ready")) { state = "retrying"; error = "网络组件已退出，本机服务仍可使用"; }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("enabled", started && !closed);
            result.put("state", state);
            result.put("publicUrl", publicUrl);
            result.put("error", error);
            result.put("restarts", restarts);
            return result;
        }
    }

    private void supervise() {
        for (int attempt = 0; attempt <= MAX_RESTARTS; attempt++) {
            synchronized (lock) {
                if (closed) return;
                restarts = attempt;
                state = "starting";
                publicUrl = "";
            }
            Child child = null;
            String failure = "网络组件启动失败，本机服务仍可使用";
            try {
                if (!Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS)) {
                    failPermanently("未找到网络组件，请安装可选组件后重新启动");
                    return;
                }
                String hostname = hostname();
                ProcessBuilder builder = new ProcessBuilder(executable.toString(),
                        "--backend", "http://127.0.0.1:" + backendPort,
                        "--state-dir", stateDir.toString(), "--hostname", hostname,
                        "--proxy", proxy, "--public");
                builder.redirectError(ProcessBuilder.Redirect.INHERIT);
                builder.redirectOutput(ProcessBuilder.Redirect.PIPE);
                builder.redirectInput(ProcessBuilder.Redirect.PIPE);
                // Windows environment keys are case insensitive; be equally conservative on every OS.
                builder.environment().keySet().removeIf(k -> k.equalsIgnoreCase("LOCALREMOTE_TOKEN"));
                synchronized (lock) { if (closed) return; }
                child = new Child(launcher.launch(builder));
                synchronized (lock) {
                    if (!closed) { current = child; state = "waiting"; error = ""; }
                }
                if (isClosed()) { terminate(child.process); return; }
                Child reading = child;
                daemon("network-stdout").newThread(() -> read(reading)).start();
                // A live helper can spend arbitrarily long waiting for terminal login approval.
                while (!isClosed() && child.problem == null && !child.process.waitFor(100, TimeUnit.MILLISECONDS)) { }
                failure = child.problem == null ? "网络组件已退出，本机服务仍可使用" : child.problem;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException ex) {
                // Never copy exception text, helper output, login links, or state paths to status/logs.
            } finally {
                synchronized (lock) {
                    if (current == child) current = null;
                    publicUrl = "";
                    if (!closed && !state.equals("failed")) state = "retrying";
                }
                if (child != null) terminate(child.process);
            }
            synchronized (lock) {
                if (closed) return;
                error = failure;
                if (attempt == MAX_RESTARTS) {
                    state = "failed";
                    error = "网络组件多次失败，已停止重试；请检查终端提示后重新启动，本机服务仍可使用";
                    return;
                }
                state = "retrying";
                try { lock.wait(retryMillis * (1L << attempt)); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void failPermanently(String message) {
        synchronized (lock) { if (!closed) { state = "failed"; error = message; publicUrl = ""; } }
    }

    private void read(Child child) {
        try (InputStream in = new BufferedInputStream(child.process.getInputStream(), MAX_LINE)) {
            byte[] line = new byte[MAX_LINE];
            int size = 0, b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    if (size > 0 && line[size - 1] == '\r') size--;
                    String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(line, 0, size)).toString();
                    if (!message(child, text)) return;
                    size = 0;
                } else {
                    if (size == MAX_LINE) throw new IOException("line limit");
                    line[size++] = (byte)b;
                }
            }
            // EOF, including an unterminated line, is a broken protocol, not an endless login wait.
            protocolFailure(child, "网络组件输出已中断，本机服务仍可使用");
        } catch (IOException | RuntimeException ex) {
            protocolFailure(child, "网络组件输出无效，本机服务仍可使用");
        }
    }

    private boolean message(Child child, String text) {
        Map<String, Object> event = Json.object(text);
        if ("error".equals(event.get("type"))) {
            // Even supposedly safe messages from a third-party component are not trusted.
            protocolFailure(child, "网络组件报告错误，请检查终端提示；本机服务仍可使用");
            return false;
        }
        if (!"ready".equals(event.get("type")) || !"funnel".equals(event.get("mode"))
                || !(event.get("url") instanceof String url) || !validPublicUrl(url)) {
            protocolFailure(child, "网络组件输出无效，本机服务仍可使用");
            return false;
        }
        boolean announce;
        synchronized (lock) {
            if (closed || current != child || child.problem != null || !child.process.isAlive()) return false;
            announce = !state.equals("ready") || !publicUrl.equals(url);
            publicUrl = url;
            state = "ready";
            error = "";
        }
        if (announce) System.out.println("公网访问地址（仍需远控口令）: " + url);
        return true;
    }

    private void protocolFailure(Child child, String message) {
        synchronized (lock) {
            if (closed || current != child) return;
            child.problem = message;
            publicUrl = "";
            error = message;
            state = "retrying";
        }
        // Supervisor owns termination, including descendants, and bounded waits.
    }

    static boolean validPublicUrl(String value) {
        if (value == null || value.length() > 512) return false;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().isEmpty()
                    || !(uri.getRawAuthority().equals(host) || uri.getRawAuthority().equals(host + ":443"))) return false;
            host = host.toLowerCase(Locale.ROOT);
            if (!host.endsWith(".ts.net") || host.length() <= ".ts.net".length() || host.length() > 253) return false;
            for (String label : host.split("\\.", -1)) {
                if (!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) return false;
            }
            return true;
        } catch (Exception ex) { return false; }
    }

    private static void validateProxy(String value) {
        if ("direct".equals(value)) return;
        try {
            URI uri = new URI(value);
            if ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                    && uri.getPort() >= 1 && uri.getPort() <= 65535 && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null && uri.getRawPath().isEmpty()) return;
        } catch (Exception ignored) { }
        throw new IllegalArgumentException("代理只允许direct或本机HTTP端口");
    }

    private static Path defaultStateDirectory() {
        String local = System.getenv("LOCALAPPDATA");
        if (local != null && !local.isBlank()) {
            Path base = Path.of(local);
            if (base.isAbsolute()) return base.resolve("JavaRemote").resolve("tsnet");
        }
        String home = System.getProperty("user.home", "");
        if (home.isBlank() || !Path.of(home).isAbsolute()) throw new IllegalArgumentException("无法确定用户数据目录");
        return Path.of(home, ".java-remote", "tsnet");
    }

    private String hostname() throws IOException {
        Files.createDirectories(stateDir);
        if (!Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("state directory");
        // On POSIX use owner-only state; Windows inherits the user's LOCALAPPDATA ACL, never HKLM/service state.
        if (stateDir.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------"));
        Path id = stateDir.resolve("java-host-id");
        String generated = UUID.randomUUID().toString().replace("-", "");
        Set<OpenOption> createOptions = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        var attributes = id.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? new java.nio.file.attribute.FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                : new java.nio.file.attribute.FileAttribute<?>[0];
        // Atomic CREATE_NEW opens the same file we write: never replace/follow an existing identifier.
        try (var out = Files.newByteChannel(id, createOptions, attributes)) {
            ByteBuffer bytes = StandardCharsets.US_ASCII.encode(generated);
            while (bytes.hasRemaining()) out.write(bytes);
        } catch (FileAlreadyExistsException ignored) { }
        if (!Files.isRegularFile(id, LinkOption.NOFOLLOW_LINKS)) throw new IOException("hostname identity");
        byte[] bytes;
        try (InputStream in = Files.newInputStream(id, LinkOption.NOFOLLOW_LINKS)) { bytes = in.readNBytes(65); }
        String text = new String(bytes, StandardCharsets.US_ASCII);
        if (!text.matches("[0-9a-f]{32}")) throw new IOException("hostname identity");
        return "java-remote-" + text;
    }

    private boolean isClosed() { synchronized (lock) { return closed; } }

    @Override public void close() {
        Child child;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            state = "closed";
            publicUrl = "";
            error = "";
            child = current;
            lock.notifyAll();
        }
        supervisor.shutdownNow();
        if (child != null) terminate(child.process);
        // A launch racing close is adopted and terminated by the supervisor as soon as start() returns.
        try { supervisor.awaitTermination(1500, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    private static void terminate(Process process) {
        // Snapshot descendants before stopping their parent; never enumerate by executable name.
        List<ProcessHandle> descendants;
        try (var stream = process.descendants()) { descendants = stream.toList(); }
        catch (UnsupportedOperationException | SecurityException ex) { descendants = List.of(); }
        for (ProcessHandle handle : descendants) { try { handle.destroy(); } catch (RuntimeException ignored) { } }
        try { process.destroy(); } catch (RuntimeException ignored) { }
        boolean interrupted = Thread.interrupted();
        try {
            if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly();
            for (ProcessHandle handle : descendants) { try { if (handle.isAlive()) handle.destroyForcibly(); } catch (RuntimeException ignored) { } }
            process.waitFor(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            interrupted = true;
            process.destroyForcibly();
            for (ProcessHandle handle : descendants) { try { handle.destroyForcibly(); } catch (RuntimeException ignored) { } }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private static ThreadFactory daemon(String name) {
        return task -> { Thread thread = new Thread(task, name); thread.setDaemon(true); return thread; };
    }
    private static final class Child {
        final Process process;
        volatile String problem;
        Child(Process process) { this.process = Objects.requireNonNull(process); }
    }
}
