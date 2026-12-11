package localremote;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Real Windows objects and synthetic helper processes. No software device or desktop changes. */
public final class VirtualDisplayChannelTest {
    private static final String ID = "SWD\\JAVAREMOTE\\TEST-HOLDER";
    private static final String MONITOR = "\\\\?\\DISPLAY#TEST-HOLDER";

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            if (args[0].equals("holder")) hold(args);
            else if (args[0].equals("owner")) actAsOwner();
            else throw new AssertionError("unknown fixture role");
            return;
        }
        if (!NativeDisplays.supportsPlatform()) return;
        normalCancellation();
        forcedOwnerExit();
        wrongCreationStamp();
        System.out.println("PASS Windows VDD helper channel cancellation, forced owner exit and PID creation-time checks");
    }

    private static void normalCancellation() throws Exception {
        var owner = SunshineRecovery.currentOwner();
        var token = token();
        try (var channel = VirtualDisplayChannel.attach(token, true)) {
            Process helper = holder(owner, token);
            try (var child = SunshineRecovery.open(helper.pid())) {
                check(child != null, "helper process handle");
                var target = target(channel.awaitReply(child.handle(), 6000));
                check(target.isLive(), "named events and the mapped reply work across processes");
                try (var duplicate = VirtualDisplayChannel.attach(token, true)) {
                    throw new AssertionError("duplicate channel was accepted");
                } catch (IOException expected) {
                    check(target.isLive(), "duplicate attempt did not revoke the original authorization");
                }
                channel.cancel();
                check(helper.waitFor(5, TimeUnit.SECONDS) && helper.exitValue() == 0, "helper acknowledged cancellation");
                awaitRevoked(target);
            } finally {
                if (helper.isAlive()) helper.destroyForcibly();
            }
        }
    }

    private static void forcedOwnerExit() throws Exception {
        Process owner = child("owner").start();
        var report = owner.inputReader();
        ProcessHandle worker = null;
        try {
            String[] fields = readLine(report).split(" ", 2);
            worker = ProcessHandle.of(Long.parseLong(fields[0])).orElseThrow();
            var target = VirtualDisplayBinding.parse(fields[1]);
            check(target.isLive() && worker.isAlive(), "synthetic helper owns a live lease");
            owner.destroyForcibly();
            check(owner.waitFor(5, TimeUnit.SECONDS), "controller's forced exit was observed");
            worker.onExit().get(5, TimeUnit.SECONDS);
            awaitRevoked(target);
        } finally {
            if (owner.isAlive()) owner.destroyForcibly();
            if (worker != null && worker.isAlive()) worker.destroyForcibly();
            report.close();
        }
    }

    private static void wrongCreationStamp() throws Exception {
        var self = SunshineRecovery.currentOwner();
        String token = token();
        try (var channel = VirtualDisplayChannel.attach(token, true)) {
            var wrong = new SunshineRecovery.Owner(self.pid(), self.started() + 1);
            Process helper = holder(wrong, token);
            try {
                check(helper.waitFor(5, TimeUnit.SECONDS) && helper.exitValue() == 7,
                        "matching PID with a different creation time was rejected");
            } finally {
                if (helper.isAlive()) helper.destroyForcibly();
            }
        }
    }

    private static void actAsOwner() throws Exception {
        var self = SunshineRecovery.currentOwner();
        String token = token();
        try (var channel = VirtualDisplayChannel.attach(token, true)) {
            Process helper = holder(self, token);
            try (var child = SunshineRecovery.open(helper.pid())) {
                check(child != null, "synthetic helper process handle");
                var target = target(channel.awaitReply(child.handle(), 6000));
                System.out.println(helper.pid() + " " + target.selection());
                System.out.flush();
                System.in.read();
            } finally {
                channel.cancel();
            }
        }
    }

    private static void hold(String[] args) throws Exception {
        var expected = new SunshineRecovery.Owner(Long.parseLong(args[1]), Long.parseLong(args[2]));
        try (var owner = SunshineRecovery.open(expected)) {
            if (owner == null) {
                System.exit(7);
                return;
            }
            try (var channel = VirtualDisplayChannel.attach(args[3], false);
                    var binding = VirtualDisplayBinding.open(ID, MONITOR)) {
                if (channel.stopping(owner.handle())) throw new AssertionError("controller exited before creation");
                channel.reply(true, binding.target().selection());
                channel.awaitStop(owner.handle());
            }
        }
    }

    private static VirtualDisplayBinding.Target target(VirtualDisplayChannel.Reply reply) throws IOException {
        check(reply.ok(), "worker returned a live authorization");
        return VirtualDisplayBinding.parse(reply.message());
    }

    private static void awaitRevoked(VirtualDisplayBinding.Target target) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (target.isLive() && System.nanoTime() < deadline) Thread.sleep(10);
        check(!target.isLive(), "lease was removed");
    }

    private static String readLine(BufferedReader reader) throws Exception {
        String line = CompletableFuture.supplyAsync(() -> {
            try { return reader.readLine(); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }).get(10, TimeUnit.SECONDS);
        check(line != null, "owner announced its synthetic child");
        return line;
    }

    private static Process holder(SunshineRecovery.Owner owner, String token) throws IOException {
        return child("holder", Long.toString(owner.pid()), Long.toString(owner.started()), token).start();
    }

    private static ProcessBuilder child(String... args) {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        var launch = new ProcessBuilder(javaExe, "-cp", System.getProperty("java.class.path"),
                VirtualDisplayChannelTest.class.getName());
        launch.command().addAll(java.util.List.of(args));
        return launch.redirectError(ProcessBuilder.Redirect.INHERIT);
    }

    private static String token() { return UUID.randomUUID().toString().replace("-", ""); }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
