package localremote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;

/** Consumes only the throwaway identity in a JRC_WORKBENCH_VERIFY_FILE_PROOF run. */
public final class NativeFileProofTest {
    public static void main(String[] args)throws Exception{
        var file=Path.of(args[0]).toRealPath();
        if(!file.getParent().getFileName().toString().startsWith("JavaRemote-workbench-qa-") ||
                !file.getFileName().toString().equals("test-proof.json"))throw new IllegalArgumentException();
        var decoded=Json.object(Files.readString(file));
        var peer=new AccountDevices.Device("77777777-7777-4777-8777-777777777777","Fixture",
                "100.64.2.3",47989,"c".repeat(64),1);
        var credentials=new FileControlProof();
        var cert=Base64.getDecoder().decode((String)decoded.get("controlPem"));
        credentials.received(peer,"a".repeat(64));
        credentials.accept(peer.id(),decoded);
        var header=new LinkedHashMap<String,Object>();
        credentials.sign(peer.id(),peer.address(),UserAccount.hexHash(cert),header);
        if(!header.get("controlProof").equals(decoded.get("controlProof")))throw new AssertionError();
        credentials.received(peer,"b".repeat(64));
        try{
            credentials.accept(peer.id(),decoded);
            throw new AssertionError("Cross-session proof accepted");
        }catch(java.io.IOException refused){/* expected */}
        System.out.println("PASS native Qt signature verified in Java, changed session rejected");
    }
}
