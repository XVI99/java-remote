package localremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Privileged only to start our local, lease-bound, one-shot window guard. No remote command input. */
final class PrivacyController implements AutoCloseable {
    enum Phase {
        OFF, STARTING, ON, STOPPING, FAILED;
        boolean transition() { return this == STARTING || this == STOPPING; }
        boolean mayHaveCover() { return this == STARTING || this == ON || this == STOPPING; }
    }

    record View(Phase phase, String reason, long revision) {
        Map<String, Object> json(boolean allowed) { return json(allowed, false); }
        Map<String, Object> json(boolean allowed, boolean livePermission) {
            return Map.of("allowed", allowed, "livePermission", livePermission, "state", switch (phase) {
                case OFF -> "off";
                case STARTING -> "starting";
                case ON -> "on";
                case STOPPING -> "stopping";
                case FAILED -> "failed";
            }, "reason", reason, "revision", revision);
        }
    }

    @FunctionalInterface
    interface Launcher { Process start(WorkerBridge.PrivacyFeed feed) throws IOException; }
    private static final long PARENT_LEASE_NS = TimeUnit.MILLISECONDS.toNanos(2200);
    // Allow two outputs to finish their proof, below RemoteServer's 12-second viewer budget.
    private static final long START_LIMIT_NS = TimeUnit.SECONDS.toNanos(10);
    private static final int PING_MS = 500;
    private static final byte[] START = "START\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PING = "PING\n".getBytes(StandardCharsets.US_ASCII);
    static final View UNAVAILABLE = new View(Phase.OFF, "off", 0);

    private final ExecutorService runner = Executors.newSingleThreadExecutor(WorkerBridge.daemon("privacy-guard-manager"));
    private final Launcher launcher;
    private Attempt active;
    private View view = UNAVAILABLE;
    private boolean hostAllowed, closed, locallyDisarmed;

    PrivacyController(boolean hostAllowed) { this(hostAllowed, PrivacyController::launchLocal); }
    PrivacyController(Launcher launcher) { this(true, launcher); }
    PrivacyController(boolean hostAllowed, Launcher launcher) {
        this.launcher = launcher;
        this.hostAllowed = hostAllowed;
        if (!hostAllowed) view = new View(Phase.OFF, "host_disabled", 0);
    }

    static Process launchLocal(WorkerBridge.PrivacyFeed feed) throws IOException {
        String javaw = Path.of(System.getProperty("java.home"), "bin", "javaw.exe").toString();
        var command = new ArrayList<>(List.of(javaw, "-Dfile.encoding=UTF-8", "-Dsun.java2d.uiScale=1.0", "-Xmx128m",
                "-cp", System.getProperty("java.class.path"), "localremote.PrivacyGuard",
                Integer.toString(feed.width()), Integer.toString(feed.height())));
        if (feed.virtualTarget() != null) {
            command.add(feed.virtualTarget().selection());
        }
        if (feed.virtualTarget() != null || !feed.topologyProof().isEmpty()) command.add(feed.topologyProof());
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    synchronized View view() { return view; }
    synchronized boolean allowed() { return hostAllowed && !closed && !locallyDisarmed; }
    synchronized boolean canEnable(long revision) { return allowed() && revision == view.revision; }
    synchronized Map<String, Object> status() { return view.json(allowed(), true); }

    // This method is called only by the local Windows launcher. Granting permission never spawns a guard.
    synchronized void setHostAllowed(boolean allowed) {
        if (closed || hostAllowed == allowed) return;
        long revision = view.revision;
        hostAllowed = allowed;
        if (!allowed && active != null) stop(active, locallyDisarmed ? "local_exit" : "host_disabled");
        else if (active == null && !locallyDisarmed) setView(Phase.OFF, idleReason());
        if (view.revision == revision) view = new View(view.phase, view.reason, revision + 1);
    }

    private String idleReason() { return hostAllowed ? "off" : "host_disabled"; }

    synchronized void resetIfIdle() {
        if (active == null && !locallyDisarmed) setView(Phase.OFF, idleReason());
    }

    synchronized void enable(WorkerBridge.PrivacyFeed feed) {
        if (!allowed() || active != null) return;
        if (feed == null) { setView(Phase.FAILED, "not_ready"); return; }
        Attempt starting = new Attempt(feed, System.nanoTime());
        active = starting;
        setView(Phase.STARTING, "off");
        runner.execute(() -> run(starting));
    }

    synchronized void sustain(WorkerBridge.PrivacyFeed feed) {
        Attempt a = active;
        if (a == null || a.stopReason != null || a.childReason != null) return;
        if (!a.feed.equals(feed)) stop(a, "capture_lost");
        else {
            long now = System.nanoTime();
            if (now - a.permittedUntil >= 0) stop(a, "timeout");
            else a.permittedUntil = now + PARENT_LEASE_NS;
        }
    }

    synchronized void disable() {
        if (active == null) {
            if (!locallyDisarmed) setView(Phase.OFF, idleReason());
        } else stop(active, locallyDisarmed ? "local_exit" : idleReason());
    }

    private void stop(Attempt a, String reason) {
        // Called under this monitor. No stdin writes/joins here: loss of capture or lease must not wait on the child.
        if (a.stopReason != null) return;
        a.stopReason = reason;
        setView(Phase.STOPPING, reason);
        terminate(a.process);
    }

    private void setView(Phase phase, String reason) {
        if (view.phase != phase || !view.reason.equals(reason)) view = new View(phase, reason, view.revision + 1);
    }

    private synchronized boolean mayKeep(Attempt a) {
        if (!allowed() || a != active || a.stopReason != null || a.childReason != null) return false;
        long now = System.nanoTime();
        if (now - a.permittedUntil >= 0) { stop(a, "timeout"); return false; }
        if (view.phase == Phase.STARTING && now - a.started >= START_LIMIT_NS) {
            stop(a, "capture_check");
            return false;
        }
        return true;
    }

    private void run(Attempt a) {
        Process process = null;
        Thread reader = null;
        try {
            if (!mayKeep(a)) return;
            process = launcher.start(a.feed);
            synchronized (this) {
                a.process = process;
                if (!mayKeep(a)) return; // Spawn raced with disconnect; never send START to this child.
            }
            Process child = process;
            reader = WorkerBridge.daemon("privacy-guard-status").newThread(() -> read(a, child.getInputStream()));
            reader.start();
            try (OutputStream commands = process.getOutputStream()) {
                if (!mayKeep(a)) return;
                commands.write(START);
                commands.flush();
                while (!process.waitFor(PING_MS, TimeUnit.MILLISECONDS) && mayKeep(a)) {
                    commands.write(PING);
                    commands.flush();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failed) {
            // No secrets, command lines, pixels or native messages are exposed to the client.
        } finally {
            synchronized (this) {
                if (active == a && view.phase != Phase.STOPPING) {
                    setView(Phase.STOPPING, a.stopReason != null ? a.stopReason : "guard_failed");
                }
            }
            terminate(process);
            if (process != null && process.isAlive()) {
                // The independent guard also times out when this writer disappears.
                try { process.waitFor(3500, TimeUnit.MILLISECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (reader != null) {
                try { reader.join(300); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            synchronized (this) {
                if (active == a && (process == null || !process.isAlive())) finish(a);
            }
            // A native exit may be delayed; never report OFF while a guard window could still be alive.
            if (process != null && process.isAlive()) {
                process.onExit().thenRun(() -> { synchronized (this) { if (active == a) finish(a); } });
            }
        }
    }

    private void finish(Attempt a) {
        String reason = a.stopReason != null ? a.stopReason : a.childReason;
        if (reason == null) reason = "guard_failed";
        active = null;
        if (locallyDisarmed) setView(Phase.FAILED, "local_exit");
        else if (!hostAllowed || "off".equals(reason) || "host_disabled".equals(reason)) setView(Phase.OFF, idleReason());
        else setView(Phase.FAILED, reason);
    }

    private void read(Attempt a, InputStream status) {
        try (InputStream source = status) {
            String line;
            while ((line = asciiLine(source)) != null) {
                synchronized (this) {
                    if (a != active) return;
                    String childReason = line.startsWith("END ") ? reason(line.substring(4)) : null;
                    // The physical escape latches until a listener restart, even if a local switch races with the report.
                    if ("local_exit".equals(childReason)) locallyDisarmed = true;
                    else if (a.stopReason != null) return;
                    if ("ACTIVE".equals(line) && view.phase == Phase.STARTING && mayKeep(a)) {
                        setView(Phase.ON, "off");
                    } else if (childReason != null) {
                        a.childReason = childReason;
                        setView(Phase.STOPPING, a.childReason);
                        return;
                    } else {
                        stop(a, "guard_failed");
                        return;
                    }
                }
            }
            synchronized (this) { if (a == active) stop(a, "guard_failed"); }
        } catch (IOException | RuntimeException invalid) {
            synchronized (this) { if (a == active) stop(a, "guard_failed"); }
        }
    }

    private static String reason(String code) {
        return switch (code) {
            case "OFF" -> "off";
            case "LOCAL_EXIT" -> "local_exit";
            case "TIMEOUT" -> "timeout";
            case "MONITOR" -> "monitor";
            case "DISPLAY_UNSUPPORTED" -> "display_unsupported";
            case "TOPOLOGY_CHANGED" -> "topology_changed";
            case "HOTKEY" -> "hotkey";
            case "UNSUPPORTED" -> "unsupported";
            case "CAPTURE_CHECK" -> "capture_check";
            default -> "guard_failed";
        };
    }

    private static String asciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(24);
        for (int c; (c = in.read()) != -1;) {
            if (c == '\n') return bytes.toString(StandardCharsets.US_ASCII).stripTrailing();
            if (c != '\r' && (c < 32 || c > 126)) throw new IOException("Invalid privacy status");
            if (bytes.size() == 40) throw new IOException("Privacy status too long");
            bytes.write(c);
        }
        if (bytes.size() != 0) throw new IOException("Truncated privacy status");
        return null;
    }

    private static void terminate(Process process) {
        // Only the known Java-owned helper. Its own heartbeat/EOF handling is an independent backstop.
        try { if (process != null && process.isAlive()) process.destroyForcibly(); }
        catch (RuntimeException ignored) { }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            if (active != null) stop(active, "off");
        }
        runner.shutdown();
        try { runner.awaitTermination(1200, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static final class Attempt {
        final WorkerBridge.PrivacyFeed feed;
        final long started;
        long permittedUntil;
        Process process;
        String stopReason, childReason;
        Attempt(WorkerBridge.PrivacyFeed feed, long now) {
            this.feed = feed;
            started = now;
            permittedUntil = now + PARENT_LEASE_NS;
        }
    }
}
