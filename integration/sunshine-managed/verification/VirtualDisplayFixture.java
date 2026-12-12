package localremote;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Run the modifying checks only in an approved Windows desktop with the reviewed driver already staged. */
public final class VirtualDisplayFixture {
    private static final int START = 1;
    private static final String READY = "VDD_READY";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("driver=" + VirtualDisplayPackage.detect() + " device=" + VirtualDisplayStatus.detect());
            return;
        }
        if (args.length == 2 && args[0].equals("--inspect-driver-archive")) {
            validateDriverArchive(Path.of(args[1]));
            return;
        }
        if (args.length == 4 && (args[0].equals("--stage-capture") || args[0].equals("--stage-headless-capture"))) {
            stageCapture(Path.of(args[1]).toAbsolutePath(), Path.of(args[2]).toAbsolutePath(), Integer.parseInt(args[3]),
                    args[0].equals("--stage-headless-capture"));
            return;
        }
        if (args.length != 1) throw new IllegalArgumentException("Expected exactly one action");
        switch (args[0]) {
            case "--reject-foreign-privacy-source" -> rejectForeignPrivacySource();
            case "--inspect-vdd-baseline" -> System.out.println("Active outputs before VDD: "
                    + Win32DisplayTopology.inspectForVirtualDisplay().size());
            case "--validate-active-topology" -> {
                Win32DisplayTopology.validateActiveConfiguration();
                System.out.println("CCD_VALIDATE passed for the unchanged active topology");
            }
            case "--inspect-desktop" -> {
                for (var output : Win32DisplayTopology.inspectWithAdapters()) {
                    var adapter = output.adapter();
                    String driver = adapter == null ? null : VirtualDisplayStatus.activeDriverInf(adapter.instanceId());
                    System.out.printf("%s %s driver=%s%n", output.desktop().deviceName(), output.kind(), driver);
                }
            }
            case "--create-and-remove", "--headless-lifecycle" -> {
                boolean headless = args[0].equals("--headless-lifecycle");
                if (headless) requireEmptyBaseline(Win32DisplayTopology.inspectForVirtualDisplay());
                VirtualDisplaySession session = VirtualDisplaySession.open();
                try (session) {
                    if (headless) requireHeadlessTarget(session.target());
                    showTarget(session);
                }
                session.verifyRemoval();
                if (headless) requireEmptyBaseline(Win32DisplayTopology.inspectForVirtualDisplay());
                System.out.println("VDD_REMOVED");
            }
            case "--force-worker-exit", "--force-headless-worker-exit" ->
                forceExit(args[0].equals("--force-headless-worker-exit"));
            case "--lease-worker", "--headless-lease-worker" -> {
                if (System.in.read() != START) throw new IOException("Supervisor did not release the worker");
                boolean headless = args[0].equals("--headless-lease-worker");
                if (headless) requireEmptyBaseline(Win32DisplayTopology.inspectForVirtualDisplay());
                try (var session = VirtualDisplaySession.open()) {
                    if (headless) requireHeadlessTarget(session.target());
                    showTarget(session);
                    System.out.println(READY);
                    System.out.flush();
                    System.in.read();
                }
            }
            default -> throw new IllegalArgumentException("Unknown acceptance action");
        }
    }

    private static void validateDriverArchive(Path archive) throws IOException {
        var driverBefore = VirtualDisplayPackage.inspect();
        var deviceBefore = VirtualDisplayStatus.detect();
        var directory = Files.createTempDirectory("JavaRemote-vdd-preflight-");
        var extracted = Files.createDirectory(directory.resolve("checked payload"));
        var modified = directory.resolve("modified.zip");
        try {
            VirtualDisplayPackage.extractReviewedArchive(archive, extracted);
            if (!VirtualDisplayPackage.reviewedFiles(extracted)) throw new IOException("Extracted driver hashes changed.");
            try (var paths = Files.list(extracted)) {
                var names = paths.map(path -> path.getFileName().toString()).sorted().toList();
                if (!names.equals(List.of("MttVDD.cat", "MttVDD.dll", "MttVDD.inf"))) {
                    throw new IOException("Unexpected driver staging file.");
                }
            }
            byte[] changed = VirtualDisplayPackage.reviewedArchive(archive);
            changed[changed.length / 2] ^= 1;
            Files.write(modified, changed);
            boolean rejected = false;
            try { VirtualDisplayPackage.reviewedArchive(modified); }
            catch (IOException expected) { rejected = true; }
            if (!rejected) throw new IOException("A modified driver archive passed verification.");
            if (!driverBefore.equals(VirtualDisplayPackage.inspect()) || deviceBefore != VirtualDisplayStatus.detect()) {
                throw new IOException("Driver storage or device state changed during preflight.");
            }
            System.out.println("PASS official VDD ZIP, exact INF/CAT/DLL payload, modified ZIP refusal and unchanged driver/device state");
        } finally {
            VirtualDisplayPackage.clearExtractedPackage(extracted);
            Files.deleteIfExists(modified);
            Files.delete(directory);
        }
    }

    private static void rejectForeignPrivacySource() throws Exception {
        var layout = Win32DisplayTopology.inspectWithAdapters();
        var primary = layout.stream().filter(output -> output.desktop().primary()
                && output.kind() == Win32DisplayTopology.Kind.PHYSICAL).findFirst().orElseThrow();
        String fakeInstance = "SWD\\JAVAREMOTE\\" + UUID.randomUUID();
        try (var authorization = VirtualDisplayBinding.open(fakeInstance, primary.targetPath())) {
            var feed = new WorkerBridge.PrivacyFeed(1, primary.desktop().width(), primary.desktop().height(),
                    authorization.target(), Win32DisplayTopology.privacyTopologyProof(layout));
            Process guard = PrivacyController.launchLocal(feed);
            try (var commands = guard.getOutputStream()) {
                commands.write("START\n".getBytes(StandardCharsets.US_ASCII));
                commands.flush();
                if (!guard.waitFor(5, TimeUnit.SECONDS)) throw new IOException("Guard did not reject the wrong display");
                String report = new String(guard.getInputStream().readNBytes(128), StandardCharsets.US_ASCII).strip();
                if (!"END DISPLAY_UNSUPPORTED".equals(report))
                    throw new IOException("Guard did not reject the foreign display before activation: " + report);
                System.out.println("A live capture authorization for a foreign display was rejected before covering any screen");
            } finally {
                if (guard.isAlive()) guard.destroyForcibly();
            }
        }
    }

    private static void stageCapture(Path manifest, Path instance, int port, boolean headless) throws Exception {
        var build = SunshineManagedProfile.inspectBuild(manifest);
        if (!build.supportsVirtualDisplay()) throw new IOException("The reviewed build lacks virtual display binding");
        if (headless) requireEmptyBaseline(Win32DisplayTopology.inspectForVirtualDisplay());
        VirtualDisplaySession session = VirtualDisplaySession.open();
        try (session) {
            if (headless) requireHeadlessTarget(session.target());
            SunshineManagedProfile.stageWithVirtualDisplay(build, instance, build.manifestSha256(), "127.0.0.1", port,
                    SunshineSecretStore.windows(), session);
            showTarget(session);
            System.out.println("VDD_CAPTURE_PROFILE " + instance);
            System.out.flush();
            System.in.read(); // The caller keeps this worker alive for the approved capture session.
        }
        session.verifyRemoval();
        if (headless) requireEmptyBaseline(Win32DisplayTopology.inspectForVirtualDisplay());
    }

    private static void forceExit(boolean headless) throws Exception {
        var baseline = Win32DisplayTopology.inspectForVirtualDisplay();
        if (headless) requireEmptyBaseline(baseline);
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        try (var job = SunshineOwnedProcess.WindowsJob.create()) {
            Process worker = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    VirtualDisplayFixture.class.getName(), headless ? "--headless-lease-worker" : "--lease-worker")
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                job.assign(worker);
                var release = worker.getOutputStream();
                release.write(START);
                release.flush();
                CompletableFuture.runAsync(() -> awaitReady(worker)).get(36, TimeUnit.SECONDS);
                worker.destroyForcibly();
                if (!worker.waitFor(5, TimeUnit.SECONDS)) throw new IOException("Owned VDD worker did not terminate");
                VirtualDisplaySession.verifyRemoval(baseline);
                System.out.println("VDD_REMOVED_AFTER_FORCED_EXIT");
            } finally {
                if (worker.isAlive()) worker.destroyForcibly();
            }
        }
    }

    private static void requireEmptyBaseline(List<Win32DisplayTopology.Output> baseline) throws IOException {
        if (!baseline.isEmpty()) throw new IOException("The active Windows desktop must expose zero display outputs");
    }

    private static void requireHeadlessTarget(Win32DisplayTopology.Output target) throws IOException {
        var current = Win32DisplayTopology.inspectForVirtualDisplay();
        if (current.size() != 1 || !current.get(0).equals(target) || !target.desktop().primary()
                || target.desktop().x() != 0 || target.desktop().y() != 0) {
            throw new IOException("The VDD did not become the only primary display at the desktop origin");
        }
    }

    private static void awaitReady(Process worker) {
        try (var output = new BufferedReader(new InputStreamReader(worker.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = output.readLine()) != null;) {
                if (line.equals(READY)) return;
                System.out.println(line);
            }
            throw new IOException("Owned VDD worker exited before confirming its display");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void showTarget(VirtualDisplaySession session) {
        var output = session.target();
        var monitor = output.desktop();
        long rate = output.refresh();
        System.out.printf("VDD_READY_TARGET %s %dx%d %d/%d Hz (%d,%d)%n", monitor.deviceName(), monitor.width(),
                monitor.height(), Integer.toUnsignedLong((int) rate), rate >>> 32, monitor.x(), monitor.y());
    }
}
