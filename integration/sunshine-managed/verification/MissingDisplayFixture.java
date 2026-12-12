package localremote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Injects an absent target into a new disposable owned instance to test engine-side refusal. */
public final class MissingDisplayFixture {
    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2
                || (args.length == 2 && !Set.of("canvas", "virtual", "virtual-privacy").contains(args[1]))) {
            throw new IllegalArgumentException("Expected the reviewed manifest and optional canvas or virtual selector");
        }
        String mode = args.length == 2 ? args[1] : "single";
        Path scratch = Files.createTempDirectory("JavaRemote-missing-display-").toRealPath();
        var build = SunshineManagedProfile.inspectBuild(Path.of(args[0]).toAbsolutePath());
        if (mode.startsWith("virtual") ? !build.supportsVirtualDisplay()
                : mode.equals("canvas") ? !build.supportsCanvas() : !build.supportsDisplayTarget()) {
            throw new IllegalArgumentException("The engine lacks the requested display binding");
        }
        var base = SunshineManagedProfile.stage(build, scratch.resolve("host"), build.manifestSha256(),
                "127.0.0.1", 55079, SunshineSecretStore.windows());
        if (mode.startsWith("virtual")) {
            // Pass the path of a real active physical monitor with a different PnP instance.
            // The live event allows the engine to reach the native adapter identity check.
            var main = Win32DisplayTopology.inspect().stream().filter(output -> output.desktop().primary())
                    .findFirst().orElseThrow();
            SunshineManagedProfile.Instance test;
            try (var binding = VirtualDisplayBinding.open("SWD\\JAVAREMOTE\\" + UUID.randomUUID(), main.targetPath())) {
                test = withSelection(base, binding.target().selection(), main.targetPath());
                boolean privacyAvailable = mode.equals("virtual-privacy");
                if (test.supportsPhysicalCaptureLease() != privacyAvailable || test.supportsManagedPrivacy() != privacyAvailable)
                    throw new AssertionError("Unexpected virtual source privacy capability");
                verifyMissing(test, mode);
            }
            verifyRevoked(test);
            System.out.println("PASS virtual source refused the physical monitor and restored the saved source after revocation");
            return;
        }

        String absent = "\\\\?\\DISPLAY#JRC-MISSING-TEST#" + UUID.randomUUID();
        if (mode.equals("canvas")) {
            var approved = SunshineManagedProfile.canvasSelection(Win32DisplayTopology.inspect());
            if (approved.isEmpty()) throw new AssertionError("The host needs two or more physical displays");
            var targets = approved.substring("canvas|".length()).split("\\|");
            targets[targets.length - 1] = absent;
            java.util.Arrays.sort(targets);
            absent = "canvas|" + String.join("|", targets);
        }
        verifyMissing(withSelection(base, absent, ""), mode);
        System.out.println("PASS missing physical display failed native encoder validation without falling back"
                + (mode.equals("canvas") ? " from combined desktop" : ""));
    }

    private static SunshineManagedProfile.Instance withSelection(SunshineManagedProfile.Instance base, String absent,
                                                                 String fallback)
            throws Exception {
        Files.writeString(base.config(), Files.readString(base.config()) + "output_name = "
                + SunshineManagedProfile.displayTargetSetting(absent) + "\n");
        // Emulate a saved, approved target that went away while this disposable instance was stopped.
        Path receipt = base.root().resolve("jrc-instance.json");
        var saved = new LinkedHashMap<>(Json.object(Files.readString(receipt)));
        saved.put("displayTarget", absent);
        if (!fallback.isEmpty()) saved.put("physicalFallback", fallback);
        saved.put("configSha256", SunshineManagedProfile.digest(base.config()));
        Files.writeString(receipt, Json.stringify(saved));
        return SunshineManagedProfile.load(base.root());
    }

    private static void verifyMissing(SunshineManagedProfile.Instance test, String mode) throws Exception {
        var approval = new SunshineBackend.Approval(test.id(), test.executable().sha256(), true);
        try (var backend = new SunshineBackend()) {
            try {
                backend.configure(test);
                if (!backend.verifyIntegration(approval).get(15, TimeUnit.SECONDS).integrationVerified()) {
                    throw new AssertionError("The candidate did not declare display binding");
                }
                backend.start(approval).get(15, TimeUnit.SECONDS);
                requireMissingTarget(test.root().resolve("config/sunshine.log"), mode);
            } finally {
                if (backend.status().managedProcessAlive()
                        && backend.stop().get(18, TimeUnit.SECONDS).managedProcessAlive()) {
                    backend.forceStop(approval).get(8, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static void verifyRevoked(SunshineManagedProfile.Instance test) throws Exception {
        var approval = new SunshineBackend.Approval(test.id(), test.executable().sha256(), true);
        String certificate = SunshineManagedProfile.digest(test.certificate());
        try (var backend = new SunshineBackend()) {
            backend.configure(test);
            if (!backend.verifyIntegration(approval).get(15, TimeUnit.SECONDS).integrationVerified())
                throw new AssertionError("Capabilities probe failed after revocation");
            try {
                backend.start(approval).get(15, TimeUnit.SECONDS);
                throw new AssertionError("Revoked virtual display allowed a launch");
            } catch (IOException refused) {
                if (!refused.getMessage().contains("超级屏捕获授权已结束") || backend.status().managedProcessAlive())
                    throw refused;
            }
            var restored = backend.changeDisplay(test, test.physicalFallback()).get(15, TimeUnit.SECONDS);
            if (restored.virtualDisplay() || !restored.physicalFallback().isEmpty()
                    || !restored.displayTarget().equals(test.physicalFallback())
                    || !restored.id().equals(test.id())
                    || !SunshineManagedProfile.digest(restored.certificate()).equals(certificate)) {
                throw new AssertionError("Previous physical source and pairing identity were not restored");
            }
        }
    }

    private static void requireMissingTarget(Path log, String mode) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        String refusal = switch (mode) {
            case "canvas" -> "JavaRemote canvas needs the approved extended physical displays on one capture adapter";
            case "virtual", "virtual-privacy" -> "JavaRemote virtual display target is unavailable";
            default -> "JavaRemote display target is unavailable";
        };
        while (System.nanoTime() < deadline) {
            String contents = Files.exists(log) ? Files.readString(log) : "";
            if (contents.contains("JavaRemote display target bound to") || contents.contains("Found H.264 encoder:")
                    || contents.contains("JavaRemote combined desktop produced live pixels")
                    || contents.contains("JavaRemote virtual desktop produced live pixels")) {
                throw new AssertionError("An absent display unexpectedly admitted capture. " + log);
            }
            if (contents.contains(refusal)
                    && contents.contains("Video failed to find working encoder")) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Expected missing display diagnostic did not arrive. " + log);
    }
}
