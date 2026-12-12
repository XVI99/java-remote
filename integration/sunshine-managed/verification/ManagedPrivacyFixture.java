package localremote;

import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Uses the real host authorization and transport with a process witness in place of full-screen curtains. */
public final class ManagedPrivacyFixture implements AutoCloseable {
    private final SunshineBackend backend;
    private final SunshinePrivacy privacy;
    private final boolean fullCurtains;
    private volatile Process child;
    private volatile int starts;

    ManagedPrivacyFixture(SunshineBackend backend,boolean enabled,boolean fullCurtains){
        this.backend=backend;
        this.fullCurtains=fullCurtains;
        privacy=enabled?new SunshinePrivacy(backend,feed->startGuard(feed,fullCurtains)):null;
    }

    void advance(Path root) throws Exception {
        if(privacy==null)return;
        if(Files.deleteIfExists(root.resolve("managed-authorize.request"))){
            if(backend.probePhysicalCapture().get(2600,TimeUnit.MILLISECONDS)==null||!privacy.authorize())
                throw new AssertionError("Unable to authorize the current physical capture");
        }
        if(Files.deleteIfExists(root.resolve("managed-revoke.request")))privacy.revoke();
        if (Files.deleteIfExists(root.resolve("managed-emergency.request"))) {
            var guard = child;
            if (!fullCurtains || guard == null || !guard.isAlive() || privacy.view().phase() != PrivacyController.Phase.ON) {
                throw new AssertionError("The owned full-screen curtain guard must be active for the emergency hotkey");
            }
            RecoveryFixture.invokePrivacyEmergencyHotkey();
        }
        var view=privacy.view();
        var guard=child;
        Files.writeString(root.resolve("managed-privacy.json"),Json.stringify(Map.of("phase",view.phase().name(),
                "authorized",view.canRevoke(),"starts",starts,"alive",guard!=null&&guard.isAlive(),"message",view.message(),
                "owner",ProcessHandle.current().pid(),"guardPid",guard==null?0:guard.pid())));
    }

    private Process startGuard(WorkerBridge.PrivacyFeed feed,boolean fullCurtains) throws IOException {
        if (feed.topologyProof().isEmpty()) throw new IOException("Expected a verified layout on the guard launch");
        var java=Path.of(System.getProperty("java.home"),"bin","javaw.exe");
        Process process=fullCurtains?PrivacyController.launchLocal(feed):new ProcessBuilder(java.toString(),"-cp",System.getProperty("java.class.path"),
                ManagedPrivacyFixture.class.getName()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        child=process;
        ++starts;
        return process;
    }

    SunshinePrivacy controller() { return privacy; }

    Process activeGuard() {
        var guard = child;
        if (privacy == null || privacy.view().phase() != PrivacyController.Phase.ON || guard == null || !guard.isAlive()) {
            throw new AssertionError("Expected an active independent privacy guard");
        }
        return guard;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--reject-stale-physical-layout")) {
            rejectStalePhysicalLayout();
            return;
        }
        try(var input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.US_ASCII))){
            if(!"START".equals(input.readLine()))return;
            System.out.println("ACTIVE");
            System.out.flush();
            while("PING".equals(input.readLine())){ }
        }
    }

    private static void rejectStalePhysicalLayout() throws Exception {
        var outputs = Win32DisplayTopology.inspect();
        var primary = outputs.stream().map(Win32DisplayTopology.Output::desktop)
                .filter(NativeDisplays.Display::primary).findFirst().orElseThrow();
        String proof = Win32DisplayTopology.privacyTopologyProof(outputs);
        try (var dpi = NativeDisplays.enterPmV2()) {
            var layout = Win32DisplayTopology.curtainLayout(PrivacyLayoutApi.INSTANCE, primary.width(), primary.height(), null, true);
            if (!proof.equals(Win32DisplayTopology.privacyTopologyProof(layout.identified()))) {
                throw new AssertionError("The physical approval differs from the native guard's current layout");
            }
        }
        String stale = (proof.charAt(0) == '0' ? '1' : '0') + proof.substring(1);
        var guard = PrivacyController.launchLocal(new WorkerBridge.PrivacyFeed(1, primary.width(), primary.height(), null, stale));
        try (var command = guard.getOutputStream()) {
            command.write("START\n".getBytes(StandardCharsets.US_ASCII));
            command.flush();
            if (!guard.waitFor(3, TimeUnit.SECONDS)) throw new AssertionError("The stale layout was not promptly refused");
            String status = new String(guard.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).strip();
            if (guard.exitValue() != 1 || !"END TOPOLOGY_CHANGED".equals(status)) {
                throw new AssertionError("Expected topology mismatch before curtain activation, got: " + status);
            }
            System.out.println("PASS native privacy guard rejected changed physical layout before showing curtains");
        } finally {
            if (guard.isAlive()) guard.destroyForcibly();
        }
    }

    private interface PrivacyLayoutApi extends StdCallLibrary, Win32DisplayTopology.Api {
        PrivacyLayoutApi INSTANCE = Native.load(NativeDisplays.systemDll("user32"), PrivacyLayoutApi.class);
    }

    @Override public void close(){if(privacy!=null)privacy.close();}
}
