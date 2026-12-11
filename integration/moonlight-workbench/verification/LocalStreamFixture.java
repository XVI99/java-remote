package localremote;

import java.awt.Color;
import java.awt.Font;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** A loopback-only Windows stream lab. The fixture exits on stdin EOF and reaps its owned instance. */
public final class LocalStreamFixture {
    public static void main(String[] args) throws Exception {
        InteractiveDesktopCheck.requireUnlockedDefault();
        var build = SunshineManagedProfile.inspectBuild(Path.of(args[0]));
        Path root = Path.of(args[1]).toRealPath().resolve("host");
        var instance = SunshineManagedProfile.stage(build, root, build.manifestSha256(),
                "127.0.0.1", 54989, SunshineSecretStore.windows());
        var approval = new SunshineBackend.Approval(instance.id(), instance.executable().sha256(), true);
        JFrame[] display = new JFrame[1];
        try (var backend = new SunshineBackend()) {
            backend.configure(instance);
            if (!backend.verifyIntegration(approval).get(20, TimeUnit.SECONDS).integrationVerified()) {
                throw new AssertionError("Candidate capability gate failed");
            }
            try {
                SwingUtilities.invokeAndWait(() -> display[0] = showMarker());
                if (!backend.start(approval).get(20, TimeUnit.SECONDS).managedProcessAlive()) {
                    throw new AssertionError("Candidate did not start");
                }
                confirmAdmin(backend);
                System.out.println("READY private test fixture at 127.0.0.1:54989");
                interact(backend);
            } finally {
                if (backend.status().managedProcessAlive()) {
                    var stopped = backend.stop().get(12, TimeUnit.SECONDS);
                    if (stopped.managedProcessAlive()) backend.forceStop(approval).get(6, TimeUnit.SECONDS);
                }
                if (display[0] != null) SwingUtilities.invokeLater(() -> display[0].dispose());
            }
        }
    }

    private static void confirmAdmin(SunshineBackend backend) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
        while (System.nanoTime() < deadline && backend.status().managedProcessAlive()) {
            if (backend.probeManagement().get(6, TimeUnit.SECONDS).managementReady()) return;
            Thread.sleep(250);
        }
        throw new AssertionError("Local administration did not become ready");
    }

    private static void interact(SunshineBackend backend) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String command; (command = input.readLine()) != null; ) {
            if (command.equals("stop")) return;
            if (command.equals("devices")) {
                var state = backend.devices().get(8, TimeUnit.SECONDS);
                System.out.println("DEVICES pending=" + state.pending().size() + " paired=" + state.clients().size());
                continue;
            }
            if (command.startsWith("pair ")) {
                var state = backend.devices().get(8, TimeUnit.SECONDS);
                if (state.pending().size() != 1 || !state.pending().get(0).address().equals("127.0.0.1")) {
                    System.out.println("Pairing requires one loopback request in this disposable instance");
                    continue;
                }
                char[] pin = command.substring(5).toCharArray();
                try {
                    var pair = backend.approvePairing(state.pending().get(0).id(), pin, "JavaRemote loopback test").get(17, TimeUnit.SECONDS);
                    if (!pair.enabled()) throw new AssertionError("New certificate is not enabled");
                    System.out.println("PAIRED confirmed by real certificate readback");
                } finally {
                    Arrays.fill(pin, '\0');
                }
                continue;
            }
            if (command.equals("revoke")) {
                var state = backend.devices().get(8, TimeUnit.SECONDS);
                if (state.clients().size() != 1) throw new AssertionError("Expected a single disposable client");
                backend.revoke(state.clients().get(0).id()).get(12, TimeUnit.SECONDS);
                if (!backend.devices().get(8, TimeUnit.SECONDS).clients().isEmpty()) throw new AssertionError("Client still enrolled");
                System.out.println("REVOKED confirmed by real empty device list");
            }
        }
    }

    private static JFrame showMarker() {
        JFrame frame = new JFrame("JavaRemote loopback visual target");
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.setUndecorated(true);
        frame.setExtendedState(JFrame.MAXIMIZED_BOTH);
        JLabel marker = new JLabel("  JavaRemote · 真实帧验证  0");
        marker.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 38));
        marker.setForeground(new Color(241, 246, 255));
        marker.setVerticalAlignment(JLabel.TOP);
        marker.setOpaque(true);
        marker.setBackground(new Color(17, 39, 73));
        frame.add(marker);
        int[] frameCounter = {0};
        Timer clock = new Timer(250, event -> marker.setText("  JavaRemote · 真实帧验证  " + ++frameCounter[0]));
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent event) { clock.stop(); }
        });
        frame.setVisible(true);
        clock.start();
        return frame;
    }
}
