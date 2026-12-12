package localremote;

import java.nio.file.Path;

/** Read-only acceptance check of a real jrc-managed-build.json through the launcher's own gate; executes nothing. */
public final class InspectManagedBuild {
    public static void main(String[] args) throws Exception {
        var build = SunshineManagedProfile.inspectBuild(Path.of(args[0]).toAbsolutePath().normalize());
        System.out.println("root=" + build.root());
        System.out.println("manifestSha256=" + build.manifestSha256());
        System.out.println("runtimeFiles=" + build.files().size());
        System.out.println("exeBytes=" + build.executable().bytes() + " machine=0x" + Integer.toHexString(build.executable().machine()));
        System.out.println("exeSha256=" + build.executable().sha256());
        long total = 0;
        for (var file : build.files()) total += java.nio.file.Files.size(build.root().resolve(file.path()));
        System.out.println("totalBytes=" + total);
        System.out.println("PASS launcher accepted the manifest (byte inspection only; nothing was executed)");
    }
}
