package localremote;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Pure process/pipe fixtures: never starts PrivacyGuard or accesses the display. */
public final class PrivacyControllerTest {
    private static int checks;
    private static final WorkerBridge.PrivacyFeed FEED = new WorkerBridge.PrivacyFeed(4, 2560, 1440);

    public static void main(String[] args) throws Exception {
        activeThenLoss();
        liveHostPermission();
        revokedDuringSpawn();
        timeoutAndHotkey();
        topologyEvents();
        cancelledSpawn();
        guardFixture();
        System.out.println("PASS " + checks + " privacy lifecycle checks (fake guard/memory only, no Windows display)");
    }

    private static void guardFixture() throws IOException {
        check(DxgiDesktopCapture.syntheticProbeCheck(), "probe checks only four known and distinct synthetic samples");
        check(PrivacyGuard.syntheticLayoutCheck(), "dual physical output layout, including negative origins and invalid mappings");
        check(PrivacyGuard.readCommand(new ByteArrayInputStream("START\n".getBytes(StandardCharsets.US_ASCII)))
                == PrivacyGuard.Command.START, "exact startup command");
        check(PrivacyGuard.readCommand(new ByteArrayInputStream("START 1\n".getBytes(StandardCharsets.US_ASCII)))
                == PrivacyGuard.Command.INVALID, "unexpected guard payload denied");
        long now = 1_000_000_000L;
        PrivacyGuard.Session dormant = new PrivacyGuard.Session();
        dormant.command(PrivacyGuard.Command.PING, now);
        check(dormant.state.phase() == PrivacyGuard.Phase.WAITING, "heartbeat alone cannot show a privacy cover");
        dormant.command(PrivacyGuard.Command.EOF, now);
        check(dormant.state.phase() == PrivacyGuard.Phase.ENDED && dormant.state.end() == PrivacyGuard.End.OFF,
                "closed parent pipe does not activate a cover");
        PrivacyGuard.Session guard = new PrivacyGuard.Session();
        guard.command(PrivacyGuard.Command.START, now);
        guard.activate(now);
        check(guard.state.phase() == PrivacyGuard.Phase.STARTING, "can never arm without registered hotkey");
        guard.hotkeyReady = true;
        guard.activate(now);
        check(guard.state.phase() == PrivacyGuard.Phase.ACTIVE, "verification completion after hotkey registration");
        guard.command(PrivacyGuard.Command.PING, now + TimeUnit.SECONDS.toNanos(3));
        check(guard.state.phase() == PrivacyGuard.Phase.ENDED && guard.state.end() == PrivacyGuard.End.TIMEOUT,
                "an expired cover cannot be renewed after the fact");
    }

    private static void activeThenLoss() throws Exception {
        FakeChild child = new FakeChild();
        BlockingQueue<WorkerBridge.PrivacyFeed> launches = new LinkedBlockingQueue<>();
        try (PrivacyController controller = new PrivacyController(feed -> { launches.add(feed); return child; })) {
            controller.enable(null);
            check(controller.view().phase() == PrivacyController.Phase.FAILED && launches.isEmpty(),
                    "no healthy DXGI feed, no guard launch");
            controller.enable(FEED);
            check(FEED.equals(launches.poll(1, TimeUnit.SECONDS)), "uses current source dimensions");
            check("START".equals(child.commands.poll(1, TimeUnit.SECONDS)), "explicit start to owned child");
            controller.sustain(FEED);
            check("PING".equals(child.commands.poll(1, TimeUnit.SECONDS)), "renew during preflight");
            check(controller.view().phase() == PrivacyController.Phase.STARTING, "not active before confirmation");
            long pending = controller.view().revision();
            child.emit("ACTIVE");
            eventually(() -> controller.view().phase() == PrivacyController.Phase.ON, "confirmed black cover state");
            check(controller.view().revision() > pending, "new revision for browser race fencing");
            controller.sustain(new WorkerBridge.PrivacyFeed(5, 2560, 1440));
            eventually(() -> !child.isAlive(), "original capture epoch gone, restore local display");
            eventually(() -> controller.view().phase() == PrivacyController.Phase.FAILED,
                    "after child exits, expose capture failure");
            check("capture_lost".equals(controller.view().reason()), "capture loss is actionable");
        }
    }

    private static void liveHostPermission() throws Exception {
        FakeChild first = new FakeChild(), second = new FakeChild();
        BlockingQueue<FakeChild> children = new LinkedBlockingQueue<>();
        children.add(first); children.add(second);
        try (PrivacyController controller = new PrivacyController(false, feed -> children.remove())) {
            long initial = controller.view().revision();
            check(!controller.allowed() && !controller.canEnable(initial) && "host_disabled".equals(controller.view().reason()),
                    "default-off host permission cannot be bypassed by an authenticated viewer");
            controller.enable(FEED);
            check(children.size()==2 && controller.view().phase()==PrivacyController.Phase.OFF, "denied user cannot open covers");
            controller.setHostAllowed(true);
            long firstGrant = controller.view().revision();
            check(controller.allowed() && controller.canEnable(firstGrant) && !controller.canEnable(initial), "local grant changes request revision");
            check(children.size()==2 && controller.view().phase()==PrivacyController.Phase.OFF, "grant does not activate privacy");
            controller.enable(FEED);
            check("START".equals(first.commands.poll(1, TimeUnit.SECONDS)), "explicit viewer enable after live grant");
            first.emit("ACTIVE");
            eventually(() -> controller.view().phase()==PrivacyController.Phase.ON, "guard proved active");
            long activeRevision = controller.view().revision();
            controller.setHostAllowed(false);
            check(!controller.allowed() && controller.view().revision()>activeRevision, "live revocation fences queued requests");
            eventually(() -> !first.isAlive() && controller.view().phase()==PrivacyController.Phase.OFF, "revoking while active retires the entire guard");
            check("host_disabled".equals(controller.view().reason()), "revocation confirmed after child exited");
            controller.setHostAllowed(true);
            check(controller.allowed() && !controller.canEnable(firstGrant) && !controller.canEnable(activeRevision)
                    && children.size()==1, "regrant doesn't replay previously queued viewer requests");
            controller.enable(FEED);
            check("START".equals(second.commands.poll(1, TimeUnit.SECONDS)), "iPad may explicitly enable again in the same listener");
            controller.disable();
            eventually(() -> !second.isAlive() && controller.view().phase()==PrivacyController.Phase.OFF, "viewer can still turn privacy off");
            check(controller.allowed() && "off".equals(controller.view().reason()), "viewer off does not revoke Windows authorization");
        }
    }

    private static void revokedDuringSpawn() throws Exception {
        FakeChild child = new FakeChild();
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        try (PrivacyController controller = new PrivacyController(true, feed -> {
            entered.countDown();
            try {
                if (!resume.await(2, TimeUnit.SECONDS)) throw new IOException("test cancelled");
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
            return child;
        })) {
            controller.enable(FEED);
            check(entered.await(1, TimeUnit.SECONDS), "pending native spawn");
            controller.setHostAllowed(false);
            controller.setHostAllowed(true);
            resume.countDown();
            eventually(() -> !child.isAlive() && controller.view().phase()==PrivacyController.Phase.OFF, "regrant does not revive a revoked spawn");
            check(child.commands.isEmpty() && controller.allowed(), "old child never receives START, grant remains available for a fresh request");
        }
    }

    private static void timeoutAndHotkey() throws Exception {
        FakeChild timeout = new FakeChild();
        FakeChild localExit = new FakeChild();
        BlockingQueue<FakeChild> children = new LinkedBlockingQueue<>();
        children.add(timeout); children.add(localExit);
        try (PrivacyController controller = new PrivacyController(feed -> children.remove())) {
            controller.enable(FEED);
            check("START".equals(timeout.commands.poll(1, TimeUnit.SECONDS)), "start before timeout");
            eventually(() -> !timeout.isAlive() && "timeout".equals(controller.view().reason()),
                    "stop even if server never renews the authorization");
            eventually(() -> controller.view().phase() == PrivacyController.Phase.FAILED, "timeout completes teardown");
            controller.enable(FEED);
            check("START".equals(localExit.commands.poll(1, TimeUnit.SECONDS)), "fresh explicit activation can retry");
            localExit.emit("ACTIVE");
            eventually(() -> controller.view().phase() == PrivacyController.Phase.ON, "new helper opens after activation");
            localExit.emit("END LOCAL_EXIT");
            localExit.destroy();
            eventually(() -> controller.view().phase() == PrivacyController.Phase.FAILED, "hotkey reports actual off");
            check("local_exit".equals(controller.view().reason()) && children.isEmpty(), "no restart after local exit");
            controller.resetIfIdle();
            controller.setHostAllowed(false);
            controller.setHostAllowed(true);
            controller.enable(FEED);
            check(controller.view().phase() == PrivacyController.Phase.FAILED
                    && Boolean.FALSE.equals(controller.status().get("allowed")),
                    "local escape disarms privacy until the owner restarts the listener");
        }
    }

    private static void topologyEvents() throws Exception {
        FakeChild initial = new FakeChild(), changed = new FakeChild();
        BlockingQueue<FakeChild> children = new LinkedBlockingQueue<>();
        children.add(initial); children.add(changed);
        try (PrivacyController controller = new PrivacyController(feed -> children.remove())) {
            controller.enable(FEED);
            check("START".equals(initial.commands.poll(1, TimeUnit.SECONDS)), "initial display check starts parked guard");
            initial.emit("END DISPLAY_UNSUPPORTED"); initial.destroy();
            eventually(() -> controller.view().phase() == PrivacyController.Phase.FAILED, "no partial success for unsupported output");
            check("display_unsupported".equals(controller.view().reason()), "initial topology is not a hotplug");
            controller.enable(FEED);
            check("START".equals(changed.commands.poll(1, TimeUnit.SECONDS)), "new attempt after correcting display layout");
            changed.emit("ACTIVE");
            eventually(() -> controller.view().phase() == PrivacyController.Phase.ON, "all covered displays confirmed");
            changed.emit("END TOPOLOGY_CHANGED"); changed.destroy();
            eventually(() -> controller.view().phase() == PrivacyController.Phase.FAILED, "layout change exits all covers");
            check("topology_changed".equals(controller.view().reason()), "actual layout change is distinct from initial rejection");
        }
    }

    private static void cancelledSpawn() throws Exception {
        FakeChild child = new FakeChild();
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        try (PrivacyController controller = new PrivacyController(feed -> {
            entered.countDown();
            try {
                if (!resume.await(2, TimeUnit.SECONDS)) throw new IOException("test cancelled");
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
            return child;
        })) {
            controller.enable(FEED);
            check(entered.await(1, TimeUnit.SECONDS), "spawn in progress");
            controller.disable(); resume.countDown();
            eventually(() -> controller.view().phase() == PrivacyController.Phase.OFF, "disconnect during spawn retires child");
            check(!child.isAlive() && child.commands.isEmpty(), "late child never receives START");
        } finally { resume.countDown(); }
    }

    private static void check(boolean pass, String note) {
        if (!pass) throw new AssertionError(note);
        ++checks;
    }

    private static void eventually(BooleanSupplier condition, String note) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        do {
            if (condition.getAsBoolean()) { ++checks; return; }
            Thread.sleep(20);
        } while (System.nanoTime() - until < 0);
        check(false, note);
    }

    private static final class FakeChild extends Process {
        final BlockingQueue<String> commands = new LinkedBlockingQueue<>();
        final CountDownLatch exited = new CountDownLatch(1);
        final PipedInputStream input = new PipedInputStream();
        final PipedOutputStream childStatus;
        final OutputStream output = new OutputStream() {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            @Override public synchronized void write(int b) throws IOException {
                if (!isAlive()) throw new IOException("fixture exited");
                if (b == '\n') { commands.add(line.toString(StandardCharsets.US_ASCII)); line.reset(); }
                else line.write(b);
            }
        };
        FakeChild() throws IOException { childStatus = new PipedOutputStream(input); }
        void emit(String line) throws IOException {
            childStatus.write((line + '\n').getBytes(StandardCharsets.US_ASCII)); childStatus.flush();
        }
        @Override public OutputStream getOutputStream() { return output; }
        @Override public InputStream getInputStream() { return input; }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() throws InterruptedException { exited.await(); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return exited.await(timeout, unit); }
        @Override public int exitValue() { if (isAlive()) throw new IllegalThreadStateException(); return 0; }
        @Override public boolean isAlive() { return exited.getCount() != 0; }
        @Override public void destroy() { exited.countDown(); try { childStatus.close(); } catch (IOException ignored) { } }
        @Override public Process destroyForcibly() { destroy(); return this; }
    }
}
