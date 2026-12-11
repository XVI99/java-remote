package localremote;

import java.nio.file.Path;

/** Read-only: can the launcher still load the real instance after Sunshine ran once? Hash checks only, executes nothing. */
public final class InspectManagedInstance {
    public static void main(String[] args) throws Exception {
        var instance = SunshineManagedProfile.load(Path.of(args[0]).toAbsolutePath().normalize());
        System.out.println("id=" + instance.id());
        System.out.println("root=" + instance.root());
        System.out.println("bind=" + instance.bindAddress() + " basePort=" + instance.port() + " adminPort=" + instance.adminPort());
        System.out.println("runtimeFiles=" + instance.runtimeFiles().size());
        System.out.println("exeSha256=" + instance.executable().sha256());
        instance.revalidate();
        System.out.println("PASS instance revalidates after a real run (config, credentials, secret and runtime hashes unchanged)");
    }
}
