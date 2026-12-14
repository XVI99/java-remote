package localremote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Negative evidence only. It can suppress the one-time file pairing hint,
 * never authorize a sender. Reads and writes run on the receiver worker.
 */
final class ControlPairHistory {
    static final String WARNING="配对记录损坏或不可用，已停用自动配对。请在工作台手动连接设备。";
    static final class Unavailable extends IOException {
        Unavailable(){super(WARNING);}
    }

    // DPAPI in SunshineSecretStore has a 64 KiB limit including protection overhead.
    // On overflow, suppress silent pairing rather than dropping older revocations.
    private static final int LIMIT=768;
    private static final Pattern DIGEST=Pattern.compile("[0-9a-f]{64}");
    private final Path directory, record, pending;
    private final String binding;
    private final SunshineSecretStore secrets;
    private volatile Set<String> seen;
    private volatile boolean failed;

    ControlPairHistory(Path accounts,String scope,SunshineSecretStore secrets) {
        if(!DIGEST.matcher(scope).matches())throw new IllegalArgumentException("账号范围无效。");
        this.directory=accounts.resolve(".file-pairs-"+scope);
        this.record=directory.resolve("history.dpapi");
        this.pending=directory.resolve(".updating");
        this.binding="giantsRemote-FilePairs-v1-"+scope;
        this.secrets=secrets;
    }

    boolean unavailable(){return failed;}

    boolean first(String fingerprint,String deviceId)throws Unavailable{
        var snapshot=seen;
        if(failed||snapshot==null||snapshot.size()>=LIMIT)throw new Unavailable();
        try{
            return !snapshot.contains(digest("cert",fingerprint)) && !snapshot.contains(digest("device",deviceId));
        }catch(IOException invalid){throw new Unavailable();}
    }

    void observe(List<SunshineAdminClient.Client> clients){
        update(clients,null,null);
    }

    void approved(String fingerprint,String deviceId){
        update(List.of(),fingerprint,deviceId);
    }

    private void update(List<SunshineAdminClient.Client> clients,String fingerprint,String deviceId) {
        if(failed)return;
        try{
            if(seen==null)seen=load();
            var next=new TreeSet<>(seen);
            for(var client:clients){
                // Includes disabled clients as well as active ones.
                if(!DIGEST.matcher(client.fingerprint()).matches())throw new IOException();
                next.add(digest("cert",client.fingerprint()));
            }
            if(fingerprint!=null){
                if(!DIGEST.matcher(fingerprint).matches() || deviceId.isBlank())throw new IOException();
                next.add(digest("cert",fingerprint));
                next.add(digest("device",deviceId));
            }
            if(next.size()>LIMIT)throw new IOException();
            if(!next.equals(seen)){
                save(next);
                seen=Set.copyOf(next);
            }
            if(next.size()>=LIMIT)failed=true;
        }catch(IOException|RuntimeException invalid){
            // Never replace untrusted evidence. Existing live approvals are
            // still independently checked against the current admin snapshot.
            failed=true;
        }
    }

    private String digest(String kind,String value)throws IOException{
        return UserAccount.hexHash((binding+"\0"+kind+"\0"+value).getBytes(US_ASCII));
    }

    private Set<String> load()throws IOException{
        if(Files.notExists(directory,NOFOLLOW_LINKS)){
            Files.createDirectory(directory);
            SunshineManagedProfile.secureNew(directory);
            save(Set.of());
            return Set.of();
        }
        // A missing record in a pre-existing directory is not a clean install.
        if(!Files.isDirectory(directory,NOFOLLOW_LINKS) || !Files.notExists(pending,NOFOLLOW_LINKS) ||
                !Files.isRegularFile(record,NOFOLLOW_LINKS) ||
                Files.size(record)>65536)throw new IOException();
        byte[] plain=null;
        try(var in=Files.newInputStream(record,NOFOLLOW_LINKS)){
            var sealed=in.readNBytes(65537);
            if(sealed.length==0||sealed.length>65536)throw new IOException();
            plain=secrets.unprotect(sealed,binding);
            String data=new String(plain,US_ASCII);
            if(data.length()<65||data.charAt(64)!='\n')throw new IOException();
            String body=data.substring(65);
            if(!data.substring(0,64).equals(digest("record",body)))throw new IOException();
            var entries=new TreeSet<String>();
            if(!body.isEmpty())for(String entry:body.split("\n",-1)){
                if(!DIGEST.matcher(entry).matches()||!entries.add(entry)||entries.size()>LIMIT)throw new IOException();
            }
            return Set.copyOf(entries);
        }finally{
            if(plain!=null)Arrays.fill(plain,(byte)0);
        }
    }

    private void save(Set<String> entries)throws IOException{
        String body=String.join("\n",entries);
        byte[] plain=(digest("record",body)+"\n"+body).getBytes(US_ASCII);
        var temp=directory.resolve("."+UUID.randomUUID()+".tmp");
        try{
            if(!Files.isDirectory(directory,NOFOLLOW_LINKS))throw new IOException();
            // If protection or replacement is interrupted, a restart must not
            // mistake the previous record for the complete post-approval list.
            Files.createFile(pending);
            byte[] sealed=secrets.protect(plain,binding);
            Files.write(temp,sealed,StandardOpenOption.CREATE_NEW);
            SunshineManagedProfile.secureNew(temp);
            Files.move(temp,record,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            Files.delete(pending);
        }finally{
            Arrays.fill(plain,(byte)0);
            Files.deleteIfExists(temp);
        }
    }
}
