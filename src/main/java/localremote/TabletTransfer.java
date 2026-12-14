package localremote;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * Foreground tablet transfers over the existing signed account channel.
 * No inbound tablet listener. Explicit virtual paths are limited to a live share.
 */
final class TabletTransfer {
    private static final long IDLE = 120_000_000_000L;
    private static final int BLOCK = 42 * 1024; // Base64 and metadata fit the signed 64 KiB response.
    private static final Set<String> FETCH = Set.of("sender","source","target","op","id","attempt","offset");
    private static final Set<String> RECEIPT = Set.of("sender","source","target","op","id","attempt","sha");
    private static final Set<String> POLL = Set.of("sender","source","target","op");
    private static final Set<String> CANCEL = Set.of("sender","source","target","op","id","attempt");

    record Binding(String sender,String address,String certificate,String id,String attempt,String name,long size) {
        boolean owns(AccountDevices.Device device){
            return sender.equals(device.id()) && address.equals(device.address()) && certificate.equals(device.certificate());
        }

        boolean accepts(AccountDevices.Device device,Map<String,Object> data){
            return owns(device) && id.equals(data.get("id")) && attempt.equals(data.get("attempt"));
        }
    }

    static Binding incoming(AccountDevices.Device device,Map<String,Object> data)throws IOException{
        if(device.host() || device.files() || !(data.get("id") instanceof String id) || !TransferInboxes.customToken(id) ||
                !(data.get("attempt") instanceof String attempt) || !TransferInboxes.customToken(attempt) ||
                !(data.get("key") instanceof String key) || !key.matches("[a-f0-9]{64}") ||
                !(data.get("name") instanceof String name) || !(data.get("total") instanceof Long size) ||
                size<0 || size>9_007_199_254_740_991L || !Long.valueOf(1).equals(data.get("count")) ||
                !Long.valueOf(0).equals(data.get("index")) || !"".equals(data.get("copy")) ||
                !(data.get("inbox") instanceof String token) || token.isEmpty())throw new IOException();
        TransferStorage.validateFile(name);
        return new Binding(device.id(),device.address(),device.certificate(),id,attempt,name,size);
    }

    static void checkRequest(String op,Map<String,Object> data)throws IOException{
        var expected=switch(op){
            case "pending" -> POLL;
            case "pull" -> FETCH;
            case "received" -> RECEIPT;
            case "cancel" -> CANCEL;
            default -> throw new IOException();
        };
        if(!expected.equals(data.keySet()))throw new IOException();
    }

    private final Path source;
    private final TransferStorage.Entry entry;
    private final MessageDigest digest;
    private InputStream stream;
    private String sha;
    private Map<String,Object> previous;
    long position;
    private static final class QueueProgress {
        volatile long last;
        QueueProgress(long now){last=now;}
    }
    private final long enqueued;
    private QueueProgress queue;

    TabletTransfer(Path source,TransferStorage.Entry entry,long now){
        this.source=source;
        this.entry=entry;
        enqueued=now;
        queue=new QueueProgress(now);
        try{digest=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException unavailable){throw new IllegalStateException(unavailable);}
    }

    // Waiting siblings are not idle while the recipient is actually
    // consuming an earlier file. Polls and duplicate pulls never renew this.
    void join(TabletTransfer earlier){queue=earlier.queue;}
    boolean expired(long now){return now-enqueued>=IDLE && now-queue.last>=IDLE;}

    // Only the last block can be retransmitted. Arbitrary reads and seeking
    // are never exposed, and the file is held only during an active download.
    Map<String,Object> read(long offset,int limit,long now)throws IOException{
        if(previous!=null && Long.valueOf(offset).equals(previous.get("offset")))return previous;
        if(position!=offset || sha!=null)throw new IOException("文件传输位置错误。");
        if(stream==null)stream=TransferStorage.open(source,entry,0);
        int bytes=(int)Math.min(Math.min(BLOCK,TransferBudget.chunk(limit)),entry.size()-position);
        byte[] block=stream.readNBytes(bytes);
        if(block.length!=bytes)throw new IOException("源文件已变更。");
        digest.update(block);
        position+=bytes;
        boolean end=position==entry.size();
        if(end){
            if(stream.read()!=-1)throw new IOException("源文件已变更。");
            stream.close(); // re-check size and modification time before advertising the final digest
            stream=null;
            sha=HexFormat.of().formatHex(digest.digest());
        }
        queue.last=now;
        previous=Map.of("status","ok","offset",offset,"data",Base64.getEncoder().encodeToString(block),
                "eof",end,"sha",end?sha:"","limit",limit);
        return previous;
    }

    boolean verifies(Object value){return sha!=null && sha.equals(value);}

    void release(){
        if(stream!=null)try{stream.close();}catch(IOException ignored){ /* cancelling */ }
        stream=null;
        previous=null;
    }
}
