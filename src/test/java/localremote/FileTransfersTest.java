package localremote;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/** Real signed HTTP on two isolated loopback ports. No Tailscale, capture or clipboard access. */
public final class FileTransfersTest {
    private static final String LEFT="100.64.5.21", RIGHT="100.64.5.22";
    private static final String LEFT_ID="11111111-1111-4111-8111-111111111111", RIGHT_ID="22222222-2222-4222-8222-222222222222";
    private static int checks;

    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("jrc-file-http-").toRealPath();
        try { run(root); }
        finally {
            try(var paths=Files.walk(root)){
                for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
        System.out.println("PASS "+checks+" signed file transfer checks (loopback only, no personal files or clipboard)");
    }

    private static void run(Path root)throws Exception {
        var ports=new ConcurrentHashMap<String,Integer>();
        Function<String,InetSocketAddress> route=address->new InetSocketAddress("127.0.0.1",ports.get(address));
        var source=new AtomicReference<>(LEFT);
        var link=new AtomicReference<AccountPeers>();
        var fast=Clock.fixed(Instant.now().plusSeconds(86400),ZoneOffset.UTC);
        var slow=Clock.fixed(Instant.now().minusSeconds(86400),ZoneOffset.UTC);
        var leftDevice=new AccountDevices.Device(LEFT_ID,"Left",LEFT,47989,"1".repeat(64),fast.millis());
        var rightDevice=new AccountDevices.Device(RIGHT_ID,"Right",RIGHT,47989,"2".repeat(64),slow.millis());
        var loopback=new InetSocketAddress("127.0.0.1",0);
        try(var a=UserAccount.fromPassword("file-fixture","fixture-secret".toCharArray());
            var b=UserAccount.fromPassword("file-fixture","fixture-secret".toCharArray())){
            var one=new AccountDevices(Files.createDirectory(root.resolve("a")),a.scope(),LEFT_ID,SunshineTestFixture.IDENTITY_STORE);
            var two=new AccountDevices(Files.createDirectory(root.resolve("b")),b.scope(),RIGHT_ID,SunshineTestFixture.IDENTITY_STORE);
            try(var left=new AccountPeers(a,one,leftDevice,fast,loopback,route,ip->RIGHT);
                var right=new AccountPeers(b,two,rightDevice,slow,loopback,route,ip->source.get());
                var upload=new FileTransfers(root.resolve("in-left"),a.scope(),link::get,null);
                var download=new FileTransfers(root.resolve("in-right"),b.scope(),()->right,null)){
                ports.put(LEFT,left.listeningPort());ports.put(RIGHT,right.listeningPort());
                link.set(left);
                left.attach(upload);right.attach(download);
                var first=new Client(upload,RIGHT);
                var second=new Client(download,LEFT);

                var file=Files.writeString(root.resolve("说明.txt"),"Synthetic fixture\n说明\n");
                var unknown=upload.command(Map.of("action","send","address",RIGHT,"paths",List.of(file.toString())));
                check(!"".equals(unknown.get("error"))&&first.jobs().isEmpty(),"unverified devices cannot receive files");
                left.add(RIGHT);right.add(LEFT);
                check(left.fileTarget(RIGHT).equals(RIGHT_ID)&&right.fileTarget(LEFT).equals(LEFT_ID),"two-way login sync");

                var header=Map.<String,Object>of("op","start","id",UUID.randomUUID().toString(),
                        "attempt",UUID.randomUUID().toString(),"name","unexpected.txt","key","a".repeat(64),"count",1,"total",0);
                boolean refused=false;
                try {left.file(RIGHT,LEFT_ID,header,new byte[0]);}catch(IOException expected){refused=true;}
                check(refused,"wrong device ID cannot substitute for the verified target");
                source.set("100.64.5.23");
                var spoofed=left.file(RIGHT,RIGHT_ID,header,new byte[0]);
                source.set(LEFT);
                check("error".equals(spoofed.get("status"))&&second.jobs().isEmpty(),"signed request from different source rejected");

                try { restartReceiver(root.resolve("recover"),b.scope(),left,right); }
                finally { right.attach(download); }

                Path tree=Files.createDirectory(root.resolve("文件夹 1"));
                Files.createDirectories(tree.resolve("nested/empty"));
                Files.createFile(tree.resolve("empty.bin"));
                Path binary=binary(tree.resolve("nested/测试.bin"),AccountPeerProtocol.FILE_CHUNK+137);
                String folderId=first.send(tree), reverseId=second.send(file);
                var folder=second.await(folderId,"completed");
                var reverse=first.await(reverseId,"completed");
                first.await(folderId,"completed");second.await(reverseId,"completed");
                var received=Path.of((String)folder.get("path"));
                check(received.equals(root.resolve("in-right").resolve(tree.getFileName())),"inbox chosen by receiver");
                check(Files.isDirectory(received.resolve("nested/empty"))&&Files.size(received.resolve("empty.bin"))==0,"empty directory and empty file");
                check(Files.mismatch(binary,received.resolve("nested/测试.bin"))==-1,"binary crossing the chunk boundary");
                check(Files.mismatch(file,Path.of((String)reverse.get("path")))==-1,"simultaneous transfer in reverse");
                check(Boolean.TRUE.equals(reverse.get("incoming"))&&!first.job(folderId).containsKey("path"),"only receiver exports published path");
                first.call("clear",Map.of());second.call("clear",Map.of());
                check(first.jobs().isEmpty()&&second.jobs().isEmpty()&&Files.exists(received),"clearing history leaves deliveries intact");

                // Only the receiving endpoint is viewing a stream. Its limit travels in signed acknowledgements.
                second.congested=true;
                check(Boolean.TRUE.equals(second.status().get("limited"))&&Boolean.FALSE.equals(first.status().get("limited")),"viewer limit advertised");
                var large=binary(root.resolve("resume.bin"),2*1024*1024+11);
                String id=first.send(large);
                var live=first.await(id,row->number(row,"speed")>0&&number(row,"eta")>0);
                check(number(live,"speed")<400*1024&&number(live,"total")==Files.size(large),"congestion slows sender and reports live ETA");
                first.control(id,"pause");
                first.await(id,"paused");
                long saved=number(second.await(id,"waiting"),"bytes");
                check(saved>0&&saved<Files.size(large)&&!Files.exists(root.resolve("in-right/resume.bin")),"sender pause keeps unpublished prefix");
                first.control(id,"resume");
                first.await(id,row->number(row,"bytes")>saved);
                second.control(id,"pause");
                long next=number(second.await(id,"paused"),"bytes");
                first.await(id,"waiting");
                check(next>=saved&&next<Files.size(large),"receiver pause propagates back to sender");
                second.control(id,"resume");
                first.await(id,row->number(row,"bytes")>next);
                link.set(null); // Simulate the local Tailscale endpoint going away during an upload.
                long interrupted=number(first.await(id,"waiting"),"bytes");
                check(interrupted>=next&&interrupted<Files.size(large),"mid-file outage keeps resumable progress");
                second.congested=false;
                check(Boolean.FALSE.equals(second.status().get("limited")),"closing viewer releases limit");
                link.set(left);
                var delivered=second.await(id,"completed");
                var done=first.await(id,"completed");
                check(number(done,"bytes")==Files.size(large)&&number(delivered,"bytes")==Files.size(large),"automatic retry finishes with exact byte counts");
                check(Files.mismatch(large,Path.of((String)delivered.get("path")))==-1,"resume preserves complete byte sequence");

                first.congested=true;
                for(boolean receiverCancels:new boolean[]{true,false}){
                    var sourceFile=binary(root.resolve("cancel-"+receiverCancels+".bin"),1024*1024);
                    var cancelId=first.send(sourceFile);
                    second.await(cancelId,row->number(row,"bytes")>0);
                    (receiverCancels?second:first).control(cancelId,"cancel");
                    first.await(cancelId,"cancelled");second.await(cancelId,"cancelled");
                    check(Files.notExists(root.resolve("in-right").resolve(sourceFile.getFileName())),"cancel from either side prevents publish");
                }
            }
        }
    }

    /** Exercise a receiver restart and loss of the last acknowledgement at the protocol boundary. */
    private static void restartReceiver(Path inbox,String scope,AccountPeers sender,AccountPeers receiver)throws Exception {
        String name="restart.bin";
        byte[] content=new byte[65537];
        new Random(982).nextBytes(content);
        int prefix=29013;
        var start=Map.<String,Object>of("key","b".repeat(64),"name",name,"count",1,"total",content.length);
        var begin=Map.<String,Object>of("path",name,"dir",false,"size",content.length,"modified",4567);
        var previous=new Wire(sender);
        try(var partial=new FileTransfers(inbox,scope,()->receiver,null)){
            receiver.attach(partial);
            previous.send("start",start);
            check(number(previous.send("begin",begin),"offset")==0,"first attempt starts from zero");
            previous.data(0,Arrays.copyOf(content,prefix));
        }
        check(Files.notExists(inbox.resolve(name)),"closing the receiver does not expose a partial file");
        try(var fresh=new FileTransfers(inbox,scope,()->receiver,null)){
            receiver.attach(fresh);
            var retry=new Wire(sender); // New delivery and attempt IDs, same peer and content key.
            retry.send("start",start);
            check(number(retry.send("begin",begin),"offset")==prefix,"fresh receiver advertises exact durable prefix");
            retry.data(prefix,Arrays.copyOfRange(content,prefix,content.length));
            retry.send("finish",Map.of("sha",UserAccount.hexHash(content)));
            retry.send("publish",Map.of());
            var repeated=sender.file(RIGHT,RIGHT_ID,retry.header("publish",Map.of()),new byte[0]);
            check("completed".equals(repeated.get("status")),"duplicate publish acknowledged");
            check(Arrays.equals(content,Files.readAllBytes(inbox.resolve(name))),"resumed suffix joins the exact saved prefix");
            try(var paths=Files.list(inbox)){
                check(paths.filter(Files::isRegularFile).count()==1,"duplicate publish never creates a second delivery");
            }
        }
    }

    private record Wire(AccountPeers sender,String id,String attempt) {
        Wire(AccountPeers sender){this(sender,UUID.randomUUID().toString(),UUID.randomUUID().toString());}
        Map<String,Object> header(String op,Map<String,Object> attrs){
            var h=new LinkedHashMap<>(attrs);
            h.put("op",op);h.put("id",id);h.put("attempt",attempt);h.put("index",op.equals("publish")?1:0);
            return h;
        }
        void data(long offset,byte[] bytes)throws IOException{
            var response=sender.file(RIGHT,RIGHT_ID,header("data",Map.of("offset",offset)),bytes);
            check("ok".equals(response.get("status")),"receiver accepts expected data block");
        }
        Map<String,Object> send(String op,Map<String,Object> attrs)throws IOException{
            var response=sender.file(RIGHT,RIGHT_ID,header(op,attrs),new byte[0]);
            check("ok".equals(response.get("status")),op+" accepted");
            return response;
        }
    }

    private static Path binary(Path target,int size)throws IOException {
        byte[] bytes=new byte[size];new Random(713).nextBytes(bytes);
        return Files.write(target,bytes);
    }

    private static final class Client {
        final FileTransfers manager;
        final String address;
        boolean congested;
        Client(FileTransfers manager,String address){this.manager=manager;this.address=address;}

        Map<String,Object> call(String action,Map<String,Object> fields) {
            var request=new LinkedHashMap<>(fields);
            request.put("action",action);request.put("address",address);
            request.put("viewer",congested?address:"");request.put("congested",congested);
            var response=manager.command(request);
            if(!Boolean.TRUE.equals(response.get("transfer"))||!"".equals(response.get("error")))
                throw new AssertionError(action+" error: "+response.get("error"));
            return response;
        }
        Map<String,Object> status(){return call("status",Map.of());}
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> jobs(){return (List<Map<String,Object>>)status().get("jobs");}
        String send(Path path){
            call("send",Map.of("paths",List.of(path.toString())));
            return (String)jobs().stream().filter(row->path.getFileName().toString().equals(row.get("name"))).findFirst().orElseThrow().get("id");
        }
        void control(String id,String action){call(action,Map.of("id",id));}
        Map<String,Object> job(String id){return jobs().stream().filter(row->id.equals(row.get("id"))).findFirst().orElse(null);}
        Map<String,Object> await(String id,String state)throws Exception{return await(id,row->state.equals(row.get("state")));}
        Map<String,Object> await(String id,Predicate<Map<String,Object>> ready)throws Exception{
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
            do {
                var row=job(id);
                if(row!=null&&ready.test(row))return row;
                if(row!=null&&"failed".equals(row.get("state")))throw new AssertionError("transfer failed "+row);
                Thread.sleep(15);
            }while(System.nanoTime()<until);
            throw new AssertionError("transfer timed out at "+address+" "+job(id));
        }
    }
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static void check(boolean condition,String message){checks++;if(!condition)throw new AssertionError(message);}
}
