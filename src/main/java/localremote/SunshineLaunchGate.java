package localremote;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;

/** Pipe-gated helper. The parent joins it to the owned Windows job before granting permission to start. */
final class SunshineLaunchGate {
    static final int START = 'G';

    @FunctionalInterface
    interface Launch {
        Process start() throws IOException;
    }

    private SunshineLaunchGate() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].equals("capabilities") && !args[0].equals("instance")) {
            System.exit(2);
            return;
        }
        boolean probe = args[0].equals("capabilities");
        System.exit(run(System.in, System.out, probe, () -> launchReviewed(Path.of(args[1]), probe)));
    }

    static int run(InputStream permission, OutputStream reply, boolean relayOutput, Launch launch)
            throws IOException, InterruptedException {
        if (permission.read() != START) return 2;
        Process child = launch.start();
        try {
            var output = new DataOutputStream(reply);
            output.writeLong(child.pid());
            output.flush();
            if (relayOutput) {
                try (var stream = child.getInputStream()) {
                    stream.transferTo(output);
                    output.flush();
                }
            }
            return child.waitFor();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private static Process launchReviewed(Path root, boolean probe) throws IOException {
        var instance = SunshineManagedProfile.load(root);
        ProcessBuilder builder = probe
                ? new ProcessBuilder(instance.executable().path().toString(), "--jrc-capabilities")
                : new ProcessBuilder(instance.command()).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.directory(instance.root().toFile());
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.equalsIgnoreCase("Path") || key.regionMatches(true, 0, "OPENSSL_", 0, 8));
        String system = System.getenv("SystemRoot");
        if (system == null) throw new IOException("SystemRoot 不可用。");
        env.put("Path", instance.root() + ";" + Path.of(system, "System32"));
        Process child = builder.start();
        try {
            child.getOutputStream().close();
            return child;
        } catch (IOException failed) {
            child.destroyForcibly();
            throw failed;
        }
    }
}
