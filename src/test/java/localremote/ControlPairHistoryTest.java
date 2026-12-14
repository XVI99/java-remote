package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Probes only synthetic pairing identities in an isolated temporary folder. */
public final class ControlPairHistoryTest {
    private static final String SCOPE="1".repeat(64), OTHER="2".repeat(64);
    private static final String CLIENT="a".repeat(64), NEW="b".repeat(64), DISABLED="c".repeat(64);
    private static final String ID=UUID.randomUUID().toString(), FRESH=UUID.randomUUID().toString();
    private static int checks;
    private static void check(boolean condition,String label){
        if(!condition)throw new AssertionError(label);
        checks++;
    }

    private static ControlPairHistory open(Path root,String scope,SunshineSecretStore store){
        return new ControlPairHistory(root,scope,store);
    }

    private static Path file(Path root,String scope){
        return root.resolve(".file-pairs-"+scope).resolve("history.dpapi");
    }

    private static void disabled(ControlPairHistory history)throws Exception{
        try{
            history.first(NEW,FRESH);
            throw new AssertionError("unavailable history issued a first-pair hint");
        }catch(ControlPairHistory.Unavailable closed){
            check(ControlPairHistory.WARNING.equals(closed.getMessage()),"fixed actionable warning only");
        }
    }

    private static final class Counter implements SunshineSecretStore {
        int reads,writes;
        boolean reject;
        @Override public byte[] protect(byte[] plain,String binding)throws IOException{
            if(reject)throw new IOException("fixture error containing sensitive text");
            writes++;return plain.clone();
        }
        @Override public byte[] unprotect(byte[] protectedBytes,String binding){
            reads++;return protectedBytes.clone();
        }
    }

    private static void run(Path root)throws Exception{
        var store=new Counter();
        var first=open(root,SCOPE,store);
        disabled(first);
        first.observe(List.of());
        check(first.first(CLIENT,ID),"verified fresh roster can invite a new machine");
        var live=new SunshineAdminClient.Client(ID,"fixture computer",true,CLIENT);
        var off=new SunshineAdminClient.Client(FRESH,"fixture tablet",false,DISABLED);
        first.observe(List.of(live,off));
        first.approved(CLIENT,ID);
        first.observe(List.of());
        check(!first.first(CLIENT,FRESH),"revoked certificate stays known");
        check(!first.first(DISABLED,FRESH),"disabled certificate stays known");
        check(!first.first(NEW,ID),"a changed certificate does not silently restore the same machine");
        check(first.first(NEW,FRESH),"unrelated machine stays eligible");
        byte[] encoded=Files.readAllBytes(file(root,SCOPE));
        String data=new String(encoded,StandardCharsets.US_ASCII);
        for(String sensitive:List.of("fixture",CLIENT,DISABLED,ID,SCOPE))
            check(!data.contains(sensitive),"no raw device or account information in history");
        int writes=store.writes;
        for(int i=0;i<50;i++)first.observe(List.of(live,off));
        check(store.reads==0&&store.writes==writes,"no repeated secret access on healthy polling");
        var restart=open(root,SCOPE,store);
        restart.observe(List.of());
        check(!restart.first(CLIENT,FRESH)&&!restart.first(DISABLED,FRESH)&&!restart.first(NEW,ID),
                "restart retains every refusal without a fresh approval");
        check(store.reads==1&&store.writes==writes,"restart loads once and never rewrites stable evidence");
        var separate=open(root,OTHER,store);
        separate.observe(List.of());
        check(separate.first(CLIENT,ID),"new local account is isolated");
        Files.write(file(root,OTHER),encoded);
        var copied=open(root,OTHER,store);
        copied.observe(List.of());
        disabled(copied);
        check(copied.unavailable(),"cross-account substitution rejected");

        encoded[encoded.length-1]=(byte)(encoded[encoded.length-1]=='a'?'b':'a');
        Files.write(file(root,SCOPE),encoded);
        var broken=open(root,SCOPE,store);
        broken.observe(List.of(live));
        broken.approved(NEW,FRESH);
        disabled(broken);
        check(broken.unavailable()&&Arrays.equals(encoded,Files.readAllBytes(file(root,SCOPE))),
                "corrupt record never reset or overwritten");
        Files.delete(file(root,SCOPE));
        var missing=open(root,SCOPE,store);
        missing.observe(List.of());
        disabled(missing);
        check(!Files.exists(file(root,SCOPE))&&missing.unavailable(),"missing record is not a new login");
        Files.createDirectory(file(root,SCOPE));
        var wrongType=open(root,SCOPE,store);
        wrongType.observe(List.of());
        disabled(wrongType);

        var failed=open(root,"3".repeat(64),store);
        failed.observe(List.of());
        store.reject=true;
        failed.approved(CLIENT,ID);
        disabled(failed);
        check(failed.unavailable(),"DPAPI failure disables automatic pairing");
        store.reject=false;
        var interrupted=open(root,"3".repeat(64),store);
        interrupted.observe(List.of());
        disabled(interrupted);
        check(interrupted.unavailable(),"interrupted update cannot revive the previous history on restart");

        var legacy=open(root,"4".repeat(64),store);
        legacy.observe(List.of(new SunshineAdminClient.Client(ID,"fixture legacy",true)));
        disabled(legacy);
        check(legacy.unavailable(),"missing administrative certificate cannot indicate first pairing");

        if(NativeDisplays.supportsPlatform()){
            var scope="5".repeat(64);
            var protectedStore=SunshineSecretStore.windows();
            var user=open(root,scope,protectedStore);
            user.approved(CLIENT,ID);
            var reloaded=open(root,scope,protectedStore);
            reloaded.observe(List.of());
            check(!reloaded.first(CLIENT,FRESH)&&reloaded.first(NEW,FRESH),"current-user DPAPI round trip");
            var blob=Files.readAllBytes(file(root,scope));
            blob[blob.length/2]^=1;
            Files.write(file(root,scope),blob);
            var rejected=open(root,scope,protectedStore);
            rejected.observe(List.of());
            disabled(rejected);
        }
    }

    public static void main(String[] args)throws Exception{
        var root=Files.createTempDirectory("jrc-pair-evidence-");
        try{run(root);}
        finally{
            try(var paths=Files.walk(root)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS "+checks+" persistent control-pair history checks (synthetic identities)");
    }
}
