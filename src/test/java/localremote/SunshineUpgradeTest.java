package localremote;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class SunshineUpgradeTest {
    public static void main(String[] args)throws Exception{
        var parent=SunshineTestFixture.temporary();
        var original=SunshineTestFixture.build(Files.createDirectory(parent.resolve("old-build")));
        var old=SunshineTestFixture.stage(original,parent.resolve("old-instance"),original.manifestSha256(),"127.0.0.1",57989);
        byte[] state="{\"uniqueid\":\"synthetic-device\",\"named_certs\":[\"synthetic-client\"]}".getBytes(StandardCharsets.UTF_8);
        Files.write(old.root().resolve("config/sunshine-state.json"),state);
        Files.writeString(old.root().resolve("config/keys/server.crt"),"synthetic-certificate");
        Files.writeString(old.root().resolve("config/keys/server.key"),"synthetic-private-key");
        Files.writeString(old.root().resolve("config/account-scope.txt"),"1".repeat(64));
        var oldReceipt=Files.readAllBytes(old.root().resolve("jrc-instance.json"));

        var replacement=SunshineTestFixture.build(Files.createDirectory(parent.resolve("new-build")));
        Files.write(replacement.root().resolve("assets/dummy.dat"),new byte[]{4,3,2,1});
        var manifest=Json.object(Files.readString(replacement.manifest()));
        var files=new ArrayList<Map<String,Object>>();
        var entries=new ArrayList<SunshineManagedProfile.Entry>();
        for(Object raw:(List<?>)manifest.get("files")){
            var row=(Map<?,?>)raw;
            String path=(String)row.get("path");
            String hash=SunshineTestFixture.sha(replacement.root().resolve(path));
            files.add(Map.of("path",path,"sha256",hash));
            if(!path.startsWith("config/"))entries.add(new SunshineManagedProfile.Entry(path,hash));
        }
        manifest.put("files",files);
        Files.writeString(replacement.manifest(),Json.stringify(manifest));
        var digest=MessageDigest.getInstance("SHA-256");
        entries.sort(Comparator.comparing(SunshineManagedProfile.Entry::path));
        for(var entry:entries)digest.update((entry.path()+"\t"+entry.sha256()+"\n").getBytes(StandardCharsets.UTF_8));
        String fingerprint=HexFormat.of().formatHex(digest.digest());
        var reviewed=SunshineManagedProfile.inspectBuild(replacement.manifest(),fingerprint);
        var upgraded=SunshineManagedProfile.upgrade(old,reviewed,parent.resolve("new-instance"),fingerprint);
        check(upgraded.id().equals(old.id()),"identity retained");
        check(upgraded.bindAddress().equals(old.bindAddress())&&upgraded.port()==old.port(),"address retained");
        for(String name:List.of("credentials.json","manager-admin.dpapi","keys/server.crt","keys/server.key","sunshine-state.json","account-scope.txt"))
            check(java.util.Arrays.equals(Files.readAllBytes(old.root().resolve("config").resolve(name)),
                    Files.readAllBytes(upgraded.root().resolve("config").resolve(name))),"authentication/pairing retained");
        check(java.util.Arrays.equals(oldReceipt,Files.readAllBytes(old.root().resolve("jrc-instance.json"))),"old profile untouched");
        check(Files.readString(upgraded.config()).contains(upgraded.root().toString().replace('\\','/')),"new controlled paths");
        old.revalidate();upgraded.revalidate();
        System.out.println("PASS safe runtime migration retains identity, credentials, certificate, paired state and old profile");
    }
    private static void check(boolean condition,String reason){if(!condition)throw new AssertionError(reason);}
}
