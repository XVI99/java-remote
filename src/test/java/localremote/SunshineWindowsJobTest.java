package localremote;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Force-ends a synthetic owner process on Windows. No Sunshine, network or desktop. */
public final class SunshineWindowsJobTest {
    private record Children(long gate, long worker) {}

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            Path marker = Path.of(args[1]);
            switch (args[0]) {
                case "before" -> ownGate(marker, false);
                case "after" -> ownGate(marker, true);
                case "gate" -> System.exit(SunshineLaunchGate.run(System.in, System.out, false,
                        () -> child("worker", marker).start()));
                case "worker" -> {
                    Files.createFile(marker);
                    Thread.sleep(30_000);
                }
                default -> throw new AssertionError("unknown synthetic process role");
            }
            return;
        }
        if (!NativeDisplays.supportsPlatform()) {
            System.out.println("SKIP real process-reaping checks (Windows x64 only)");
            return;
        }
        killOwner(false);
        killOwner(true);
        System.out.println("PASS 2 Windows job checks (forced exit of a synthetic owner before and after launch)");
    }

    private static void killOwner(boolean launched) throws Exception {
        Path root = Files.createTempDirectory("jrc-windows-job-");
        Path marker = root.resolve("started");
        Process owner = child(launched ? "after" : "before", marker).start();
        ProcessHandle gate = null;
        ProcessHandle worker = null;
        try (var output = new DataInputStream(owner.getInputStream())) {
            Children pids = CompletableFuture.supplyAsync(() -> {
                try {
                    return new Children(output.readLong(), output.readLong());
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }).get(10, TimeUnit.SECONDS);
            gate = ProcessHandle.of(pids.gate()).orElseThrow();
            if (launched) {
                worker = ProcessHandle.of(pids.worker()).orElseThrow();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(20);
                if (!Files.exists(marker) || !worker.isAlive()) throw new AssertionError("synthetic worker never started");
            }
            owner.destroyForcibly();
            if (!owner.waitFor(5, TimeUnit.SECONDS)) throw new AssertionError("synthetic owner never exited");
            gate.onExit().get(5, TimeUnit.SECONDS);
            if (launched) worker.onExit().get(5, TimeUnit.SECONDS);
            else if (Files.exists(marker)) throw new AssertionError("worker started without permission");
        } finally {
            // Only handles obtained from the synthetic owner's private pipe are used for cleanup.
            if (owner.isAlive()) owner.destroyForcibly();
            if (gate != null && gate.isAlive()) gate.destroyForcibly();
            if (worker != null && worker.isAlive()) worker.destroyForcibly();
            Files.deleteIfExists(marker);
            Files.deleteIfExists(root);
        }
    }

    private static void ownGate(Path marker, boolean launch) throws Exception {
        try (var job = SunshineOwnedProcess.WindowsJob.create()) {
            Process gate = child("gate", marker).start();
            try {
                long worker = 0;
                if (launch) {
                    job.assign(gate);
                    try (var permission = gate.getOutputStream()) {
                        permission.write(SunshineLaunchGate.START);
                    }
                    worker = new DataInputStream(gate.getInputStream()).readLong();
                }
                var output = new DataOutputStream(System.out);
                output.writeLong(gate.pid());
                output.writeLong(worker);
                output.flush();
                Thread.sleep(30_000);
            } finally {
                if (gate.isAlive()) gate.destroyForcibly();
            }
        }
    }

    private static ProcessBuilder child(String role, Path marker) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                SunshineWindowsJobTest.class.getName(), role, marker.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT);
    }
}
