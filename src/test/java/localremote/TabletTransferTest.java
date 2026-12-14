package localremote;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Signed v1 requests over isolated loopback. No real account, pairing service, files or clipboard. */
public final class TabletTransferTest {
    private static final String TABLET="100.64.5.21", DESKTOP="100.64.5.22", SECOND="100.64.5.23";
    private static final String DEFAULT=TransferInboxes.DEFAULT;
    private static final byte[] EMPTY=new byte[0], CONTENT="测试\n\0sample".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> REPLY_KEYS=Set.of("status","error","limit","offset","inbox","destination","reason");
    private static final Set<String> PENDING_KEYS=Set.of("status","id","attempt","name","total","inbox","limit");
    private static final Set<String> PULL_KEYS=Set.of("status","offset","data","limit","eof","sha");
    private static final Map<String,Object> PENDING=Map.of("op","pending");
    private static int checks;

    private static final class TestClock extends Clock {
        volatile long now=System.currentTimeMillis();
        volatile long transferNanos=1_000_000_000L;
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return Clock.fixed(instant(),zone);}
        @Override public Instant instant(){return Instant.ofEpochMilli(now);}
    }

    /** Match JavaRemoteFileProtocol.h, including the minimal cancellation header. */
    private record Task(String id,String attempt,String name,long size,String inbox) {
        Task(String name,long size,String inbox){this(uuid(),uuid(),name,size,inbox);}
        Map<String,Object> header(String op){
            var fields=new LinkedHashMap<String,Object>();
            fields.put("op",op);fields.put("id",id);fields.put("attempt",attempt);
            if(op.equals("cancel")||op.equals("pull")||op.equals("received"))return fields;
            fields.put("index",op.equals("publish")?1L:0L);
            switch(op){
                case "start" -> {
                    fields.put("name",name);fields.put("total",size);fields.put("inbox",inbox);
                    fields.put("key","c".repeat(64));fields.put("count",1L);fields.put("copy","");
                }
                case "begin" -> {
                    fields.put("dir",false);fields.put("path",name);fields.put("size",size);
                    fields.put("modified",1_700_000_000_000L);
                }
                case "publish" -> fields.put("group",1L);
            }
            return fields;
        }
        Map<String,Object> with(String op,String field,Object value){
            var data=header(op);data.put(field,value);return data;
        }
    }

    private record Fixture(Path root,AccountPeers sender,AccountPeers receiver,AccountDevices.Device desktop,
                           FileTransfers download) {
        Path standard(){return root.resolve("default-inbox");}
        Map<String,Object> status(){return download.command(Map.of("action","status"));}
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> jobs(){return (List<Map<String,Object>>)status().get("jobs");}
        Map<String,Object> row(String id){
            return jobs().stream().filter(r->id.equals(r.get("id"))).findFirst().orElseThrow();
        }
        boolean command(String action,String id){
            return "".equals(download.command(Map.of("action",action,"id",id)).get("error"));
        }
        Map<String,Object> send(AccountPeers from,Map<String,Object> header,byte[] bytes,String expected)throws IOException{
            var reply=from.file(DESKTOP,desktop.id(),header,bytes);
            String op=(String)header.get("op");
            var redacted=new LinkedHashMap<>(reply);
            // Acknowledge only the exact destination the sender already chose.
            if("start".equals(op)&&header.containsKey("destination")&&
                    header.get("destination").equals(reply.get("destination")))redacted.remove("destination");
            String wire=Json.stringify(redacted);
            var keys=expected.equals("ok")&&op.equals("pending")?PENDING_KEYS:
                    expected.equals("ok")&&op.equals("pull")?PULL_KEYS:REPLY_KEYS;
            check(keys.containsAll(reply.keySet())&&!wire.contains(root.getFileName().toString())&&
                    !wire.contains(desktop.certificate())&&!wire.contains(desktop.id())&&!wire.contains("tablet-fixture"),
                    op+" reply exposes unexpected fields, paths, identity or settings");
            check(expected.equals(reply.get("status")),op+" expected "+expected+", got "+reply.get("status"));
            if(expected.equals("ok")){
                check(reply.get("limit") instanceof Long n&&n>=0&&n<=TransferBudget.NORMAL,"bounded rate hint");
                if(!op.equals("pending")){
                    long offset=op.equals("pull")?((Number)header.get("offset")).longValue():0L;
                    check(Long.valueOf(offset).equals(reply.get("offset")),"protocol offset");
                }
                if(op.equals("start"))check(header.get("inbox").equals(reply.get("inbox"))&&
                        java.util.Objects.equals(header.get("destination"),reply.get("destination")),"route acknowledged exactly");
            }
            return reply;
        }
        Map<String,Object> expect(Task task,String op,String expected)throws IOException{
            return send(sender,task.header(op),EMPTY,expected);
        }
        void reject(Map<String,Object> header)throws IOException{send(sender,header,EMPTY,"error");}
        boolean select(AccountDevices.Device target,String token,Path... paths){
            var result=download.command(Map.of("action","send","address",target.address(),"target",target.id(),
                    "paths",Arrays.stream(paths).map(Path::toString).toList(),"inbox",token));
            return "".equals(result.get("error"));
        }
        Task pending(Path file,String token)throws IOException{
            var reply=send(sender,PENDING,EMPTY,"ok");
            var task=new Task((String)reply.get("id"),(String)reply.get("attempt"),
                    (String)reply.get("name"),(Long)reply.get("total"),(String)reply.get("inbox"));
            check(TransferInboxes.customToken(task.id)&&TransferInboxes.customToken(task.attempt)&&
                    file.getFileName().toString().equals(task.name)&&Files.size(file)==task.size&&token.equals(task.inbox),
                    "sender selects the file and route locally, no source directory exposed");
            return task;
        }
    }

    /** Sign the extra sync fields exactly as a tablet does, without a listening client socket. */
    private record Tablet(UserAccount account,AccountDevices.Device device,AccountDevices known,
                          TestClock clock,AtomicReference<String> source){
        String sync(Fixture f,String token)throws IOException{return sync(f,token,null);}
        String sync(Fixture f,String token,String share)throws IOException{
            source.set(device.address());
            var payload=new LinkedHashMap<String,Object>();
            payload.put("self",device.json());
            if(token!=null){
                payload.put("tabletFiles",1);
                if(share!=null)payload.put("tabletShare",share);
                payload.put("fileInbox",token);
            }
            return exchange(f,"sync",payload,200);
        }
        String screen(Fixture f,Map<String,Object> proof,int expected)throws IOException{
            var payload=new LinkedHashMap<>(proof);
            payload.put("sender",device.id());
            payload.put("source",device.address());
            payload.put("target",f.desktop.id());
            return exchange(f,"screen",payload,expected);
        }
        private String exchange(Fixture f,String action,Map<String,Object> payload,int expected)throws IOException{
            byte[] body=Json.stringify(payload).getBytes(StandardCharsets.UTF_8);
            var protocol=new AccountPeerProtocol(account,clock);
            var signed=protocol.request(DESKTOP,action,body);
            var url=new URL("http://127.0.0.1:"+f.receiver.listeningPort()+"/v1/"+action);
            var connection=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
            try{
                connection.setConnectTimeout(3000);connection.setReadTimeout(3000);
                connection.setInstanceFollowRedirects(false);connection.setRequestMethod("POST");
                connection.setDoOutput(true);connection.setFixedLengthStreamingMode(body.length);
                connection.setRequestProperty("Content-Type","application/json");
                connection.setRequestProperty("X-JRC-Account",account.id());
                connection.setRequestProperty("X-JRC-Nonce",signed.nonce());
                connection.setRequestProperty("X-JRC-Time",signed.timestamp());
                connection.setRequestProperty("X-JRC-Proof",signed.proof());
                try(var output=connection.getOutputStream()){output.write(body);}
                check(connection.getResponseCode()==expected,"direct signed tablet "+action);
                if(expected!=200)return "";
                byte[] reply;
                try(var input=connection.getInputStream()){reply=input.readNBytes(AccountPeerProtocol.MAX_BODY+1);}
                check(protocol.verifiesResponse(DESKTOP,action,signed,reply,connection.getHeaderField("X-JRC-Proof")),
                        "verify desktop sync proof");
                var data=Json.object(new String(reply,StandardCharsets.UTF_8));
                if(action.equals("screen"))return (String)data.get("status");
                var desktop=AccountDevices.parse(data.get("self"),clock.now);
                check(desktop.id().equals(f.desktop.id())&&desktop.address().equals(DESKTOP)&&
                        known.direct(desktop,clock.now,false,data.get("fileInbox")),"signed reply binds the intended desktop");
                return data.get("fileChallenge") instanceof String value?value:"";
            }finally{connection.disconnect();}
        }
    }

    public static void main(String[] args)throws Exception{
        var build=Path.of(TabletTransferTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
        Path root=Files.createTempDirectory(build,"jrc-tablet-http-").toRealPath();
        try{run(root);}
        finally{
            try(var paths=Files.walk(root)){
                for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
        System.out.println("PASS "+checks+" signed tablet file checks (loopback and synthetic files only)");
    }

    private static String uuid(){return UUID.randomUUID().toString();}
    private static void check(boolean condition,String message){
        if(!condition)throw new AssertionError(message);
        checks++;
    }
    private static AccountDevices.Device tablet(UserAccount account,String address,String certificate,long now)throws IOException{
        String hex=HexFormat.of().formatHex(account.sign("ipad-device-v1",certificate.getBytes(StandardCharsets.US_ASCII)),0,16);
        String id=hex.substring(0,8)+"-"+hex.substring(8,12)+"-"+hex.substring(12,16)+"-"+hex.substring(16,20)+"-"+hex.substring(20);
        return new AccountDevices.Device(id,"iPad",address,47989,certificate,now,false,0,false,false);
    }
    private static SunshineAdminClient.Client paired(AccountDevices.Device tablet,boolean enabled){
        return new SunshineAdminClient.Client(tablet.id(),tablet.name(),enabled,tablet.certificate());
    }
    private static AccountDevices devices(Path path,UserAccount account,AccountDevices.Device self)throws IOException{
        return new AccountDevices(Files.createDirectory(path),account.scope(),self.id(),SunshineTestFixture.IDENTITY_STORE);
    }
    private static void run(Path root)throws Exception{
        var time=new TestClock();
        var loopback=new InetSocketAddress("127.0.0.1",0);
        var source=new AtomicReference<>(TABLET);
        try(var a=UserAccount.fromPassword("tablet-fixture","shared-fixture".toCharArray());
            var b=UserAccount.fromPassword("tablet-fixture","shared-fixture".toCharArray());
            var wrong=UserAccount.fromPassword("tablet-fixture","other-fixture".toCharArray())){
            var signing=FileIdentityFixture.create(root);
            var ipad=tablet(a,TABLET,signing.fingerprint(),time.now);
            var other=tablet(a,SECOND,"b".repeat(64),time.now);
            var desktop=new AccountDevices.Device(uuid(),"Desktop",DESKTOP,47989,"d".repeat(64),time.now);
            var from=devices(root.resolve("tablet"),a,ipad);
            var to=devices(root.resolve("desktop"),b,desktop);
            var more=devices(root.resolve("second"),a,other);
            var callbacks=new java.util.concurrent.atomic.AtomicInteger();
            try(var receiver=new AccountPeers(b,to,desktop,time,loopback,address->{
                    callbacks.incrementAndGet();
                    throw new IllegalStateException("unexpected outbound connection to a tablet");
                },ip->source.get());
                var download=new FileTransfers(new TransferInboxes(root.resolve("default-inbox")),b.scope(),()->receiver,
                        null,()->time.transferNanos)){
                receiver.attach(download);
                Function<String,InetSocketAddress> route=address->{
                    if(!DESKTOP.equals(address))throw new AssertionError("unexpected route");
                    return new InetSocketAddress("127.0.0.1",receiver.listeningPort());
                };
                try(var sender=new AccountPeers(a,from,ipad,time,null,route,ip->DESKTOP);
                    var second=new AccountPeers(a,more,other,time,null,route,ip->DESKTOP)){
                    var f=new Fixture(root,sender,receiver,desktop,download);
                    check(!sender.receiving()&&sender.listeningPort()==0,"tablet needs no incoming socket");
                    var tablet=new Tablet(a,ipad,from,time,source);
                    var alternate=new Tablet(a,other,more,time,source);
                    var task=new Task("未验证.txt",CONTENT.length,DEFAULT);
                    from.direct(desktop,time.now);
                    receiver.pairedSenders(List.of(paired(ipad,true)));
                    f.expect(task,"start","error"); // No direct presence yet.
                    try(var invalid=new AccountPeers(wrong,from,ipad,time,null,route,ip->DESKTOP)){
                        try{
                            invalid.file(DESKTOP,desktop.id(),task.header("start"),EMPTY);
                            throw new AssertionError("wrong password accepted");
                        }catch(AccountPeers.FilePairRequired expected){checks++;}
                    }
                    var challenge=tablet.sync(f,null);
                    var screens=new java.util.concurrent.atomic.AtomicInteger();
                    receiver.screenRequest(access->{
                        access.check();
                        screens.incrementAndGet();
                        return "pending";
                    });
                    var scoped=UserAccount.hexHash(("giantsRemote-screen-v1\n"+challenge).getBytes(StandardCharsets.US_ASCII));
                    var request=signing.sign(scoped);
                    tablet.screen(f,signing.sign(challenge),403);
                    check("pending".equals(tablet.screen(f,request,200)),"only dedicated display proof opens tablet screen");
                    receiver.pairedSenders(List.of());
                    tablet.screen(f,request,403);
                    check(screens.get()==1,"file signature and revoked device never reach display broker");
                    receiver.pairedSenders(List.of(paired(ipad,true)));
                    f.expect(task,"start","error");
                    f.reject(PENDING);
                    tablet.sync(f,DEFAULT);
                    source.set(SECOND);
                    f.expect(task,"start","error");
                    source.set(TABLET);
                    receiver.pairedSenders(List.of(paired(ipad,false),paired(other,true)));
                    tablet.sync(f,DEFAULT);
                    f.expect(task,"start","error");
                    receiver.pairedSenders(List.of(paired(ipad,true)));
                    f.expect(task,"start","error"); // A sync while disabled did not grant future access.
                    tablet.sync(f,DEFAULT);
                    time.now+=16_000;
                    f.expect(task,"start","error");
                    receiver.pairedSenders(List.of(paired(ipad,true)));
                    receiver.advertise(desktop.port(),null);
                    f.expect(task,"start","error");
                    receiver.publish(desktop);
                    f.expect(task,"start","error");
                    check(f.jobs().isEmpty()&&Files.notExists(f.standard()),"unverified requests create no jobs or inbox");
                    identity(f,task,ipad,to,tablet);
                    receiver.pairedSenders(List.of(paired(ipad,true),paired(other,true)));
                    alternate.sync(f,DEFAULT);
                    tablet.sync(f,DEFAULT);
                    receiver.discover(List.of(TABLET,SECOND));
                    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while(receiver.syncing()&&System.nanoTime()<deadline)Thread.sleep(10);
                    check(!receiver.syncing()&&callbacks.get()==0,"active tablets poll the desktop without a reverse connection");
                    declarations(f,task);
                    binding(f,tablet,alternate,second);
                    deliveries(f,tablet);
                    failures(f);
                    windowsBrowser(f,tablet,alternate,signing);
                    downloads(f,tablet,alternate,second,to);
                    browseTablet(f,tablet,alternate,second,to);
                    to.forget(ipad.id());
                    f.expect(task,"start","error");
                    f.reject(PENDING);
                    check(callbacks.get()==0,"no tablet exchange queued a desktop callback");
                }
            }
        }
    }

    private static void identity(Fixture f,Task task,AccountDevices.Device ipad,AccountDevices to,Tablet tablet)throws IOException{
        var time=tablet.clock;
        var promoted=new AccountDevices.Device(ipad.id(),ipad.name(),TABLET,ipad.port(),ipad.certificate(),time.now+1);
        to.merge(List.of(Json.object(Json.stringify(promoted.json()))),time.now);
        check(!to.authenticated(ipad.id(),TABLET,time.now),"gossip changing capabilities invalidates verified presence");
        f.expect(task,"start","restart");
        var spoofed=new Tablet(tablet.account,promoted,tablet.known,time,tablet.source);
        spoofed.sync(f,DEFAULT);
        var advertised=to.byAddress(TABLET);
        check(advertised!=null&&!advertised.host()&&!advertised.files(),"a tablet cannot become a listening desktop");
        f.expect(task,"start","error");
        f.receiver.pairedSenders(List.of());
        f.expect(task,"start","error");
        f.receiver.pairedSenders(List.of(paired(ipad,true)));
        var unbound=new AccountDevices.Device(uuid(),ipad.name(),TABLET,ipad.port(),ipad.certificate(),time.now,
                false,0,false,false);
        var impostor=new Tablet(tablet.account,unbound,tablet.known,time,tablet.source);
        impostor.sync(f,DEFAULT);
        try(var invalid=new AccountPeers(tablet.account,tablet.known,unbound,time,null,
                address->new InetSocketAddress("127.0.0.1",f.receiver.listeningPort()),ip->DESKTOP)){
            f.send(invalid,task.header("start"),EMPTY,"error");
        }
    }

    private static void declarations(Fixture f,Task task)throws IOException{
        f.download.hostActive();
        for(String op:List.of("copy","pressure","hold","prepare","probe"))
            f.expect(task,op,"error");
        check(Integer.valueOf(TransferBudget.NORMAL).equals(f.status().get("localLimit")),
                "rejected pressure cannot change a live stream budget");
        for(String name:List.of("../outside.txt","dir/file","dir\\file","NUL.txt","x:stream","a\u202etxt"))
            f.reject(task.with("start","name",name));
        for(var entry:Map.<String,Object>of("count",2,"copy",uuid(),"total",-1L,
                "index",1,"id","invalid","attempt","","key","invalid").entrySet())
            f.reject(task.with("start",entry.getKey(),entry.getValue()));
        f.reject(task.with("start","total",9_007_199_254_740_992L));
        f.reject(task.with("start","inbox",""));
        f.send(f.sender,task.header("start"),CONTENT,"error");
        f.send(f.sender,task.with("start","inbox",f.root.toString()),EMPTY,"destination");
        f.send(f.sender,task.with("data","offset",0),CONTENT,"restart");
        check(f.jobs().isEmpty()&&Files.notExists(f.standard()),"rejected declarations cannot write storage");
    }

    private static void binding(Fixture f,Tablet tablet,Tablet alternate,AccountPeers second)throws IOException{
        var task=new Task("绑定.bin",CONTENT.length,DEFAULT);
        f.receiver.pairedSenders(List.of(paired(alternate.device,true)));
        f.expect(task,"start","error");
        check(Files.notExists(f.standard()),"revoked pairing cannot open an upload");
        var both=List.of(paired(tablet.device,true),paired(alternate.device,true));
        f.receiver.pairedSenders(both);
        tablet.sync(f,DEFAULT);
        f.expect(task,"start","ok");
        var row=f.row(task.id);
        check(Boolean.TRUE.equals(row.get("tablet"))&&Boolean.TRUE.equals(row.get("incoming"))&&
                "running".equals(row.get("state"))&&task.name.equals(row.get("name"))&&
                Long.valueOf(task.size).equals(row.get("total")),"a valid start receives immediately");
        f.expect(task,"start","error");
        f.expect(task,"begin","ok");
        f.reject(task.with("cancel","attempt",uuid()));
        tablet.source.set(SECOND);
        f.send(second,task.with("data","offset",0),CONTENT,"error");
        f.send(second,task.header("cancel"),EMPTY,"error");
        tablet.source.set(TABLET);
        f.receiver.pairedSenders(List.of(paired(tablet.device,false),paired(alternate.device,true)));
        f.send(f.sender,task.with("data","offset",0),CONTENT,"error");
        check(Long.valueOf(0).equals(f.row(task.id).get("bytes"))&&"cancelled".equals(f.row(task.id).get("state")),
                "revoking a certificate immediately terminates its upload");
        f.receiver.pairedSenders(both);
        f.reject(PENDING);
        tablet.sync(f,DEFAULT);
        f.send(f.sender,task.with("data","offset",0),new byte[]{1},"cancelled");
        task=new Task("另一个文件.bin",CONTENT.length,DEFAULT);
        f.expect(task,"start","ok");
        f.expect(task,"begin","ok");
        f.send(f.sender,task.with("data","offset",0),new byte[]{1},"ok");
        f.expect(task,"cancel","cancelled");
        f.send(f.sender,task.with("data","offset",1),new byte[]{2},"cancelled");
        check("cancelled".equals(f.row(task.id).get("state"))&&Files.notExists(f.standard().resolve(task.name)),
                "sender cancellation prevents publication");
        check(f.command("clear","")&&f.jobs().isEmpty(),"history can be cleared");
    }

    private static void deliveries(Fixture f,Tablet tablet)throws IOException{
        var custom=Files.createDirectory(f.root.resolve("private-folder"));
        var selected=f.download.command(Map.of("action","chooseInbox","path",custom.toString()));
        String token=f.download.advertisedInbox();
        check(Boolean.TRUE.equals(selected.get("customInbox"))&&TransferInboxes.customToken(token),"custom inbox selected");
        tablet.sync(f,DEFAULT);
        check(f.sender.view().stream().anyMatch(r->token.equals(r.get("fileInbox")))&&
                !Json.stringify(f.sender.view()).contains("private-folder")&&!Json.stringify(tablet.known.gossip()).contains(token),
                "direct sync reveals only an opaque route and gossip never relays it");
        var task=new Task("报告.txt",CONTENT.length,token);
        check(f.command("resetInbox",""),"receiver can revoke a custom route before start");
        f.expect(task,"start","destination");
        f.download.command(Map.of("action","chooseInbox","path",custom.toString()));
        String next=f.download.advertisedInbox();
        check(!token.equals(next),"reselecting a folder never revives prior authority");
        var empty=new Task("空文件.txt",0,DEFAULT);
        f.expect(empty,"start","ok");
        f.expect(empty,"begin","ok");
        publish(f,empty,EMPTY,f.standard());
        var binary=new Task("报告.txt",CONTENT.length,next);
        f.download.hostActive();
        check(Long.valueOf(TransferBudget.NORMAL).equals(f.expect(binary,"start","ok").get("limit")),
                "tablet receives the same active-stream limit");
        check(f.command("resetInbox",""),"receiver may change the preference after start");
        f.expect(binary,"begin","ok");
        f.send(f.sender,binary.with("data","offset",0),Arrays.copyOfRange(CONTENT,0,3),"ok");
        f.send(f.sender,binary.with("data","offset",3),Arrays.copyOfRange(CONTENT,3,CONTENT.length),"ok");
        publish(f,binary,CONTENT,custom);
        check(Files.notExists(f.standard().resolve(binary.name))&&Files.notExists(custom.resolve(empty.name)),
                "default and custom addresses stay distinct");
        check(f.download.command(Map.of("action","openInbox","id",binary.id)).get("openInbox").equals(custom.toString()),
                "open completed job resolves its pinned location");
    }

    private static void publish(Fixture f,Task task,byte[] data,Path path)throws IOException{
        Path file=path.resolve(task.name);
        f.send(f.sender,task.with("finish","sha",UserAccount.hexHash(data)),EMPTY,"ok");
        check(Files.notExists(file),"verified content stays private until publish");
        f.expect(task,"publish","ok");
        f.expect(task,"publish","completed");
        var row=f.row(task.id);
        check("completed".equals(row.get("state"))&&Boolean.TRUE.equals(row.get("tablet"))&&
                file.toString().equals(row.get("path"))&&Arrays.equals(Files.readAllBytes(file),data),
                "only the receiver sees the published path and content is exact");
        f.expect(task,"start","error");
    }

    private static void failures(Fixture f)throws Exception{
        for(String field:List.of("dir","path","size","sha","cancel")){
            var task=new Task("invalid-"+field+".txt",CONTENT.length,DEFAULT);
            f.expect(task,"start","ok");
            if(field.equals("sha")||field.equals("cancel")){
                f.expect(task,"begin","ok");
                f.send(f.sender,task.with("data","offset",0),CONTENT,"ok");
                if(field.equals("cancel")){
                    check(f.command("cancel",task.id),"receiver cancellation");
                    f.expect(task,"publish","cancelled");
                }else f.reject(task.with("finish","sha","0".repeat(64)));
            }else{
                Object invalid=switch(field){case "dir" -> true;case "path" -> "another.txt";default -> 1L;};
                f.reject(task.with("begin",field,invalid));
            }
            String expected=field.equals("cancel")?"cancelled":"failed";
            check(expected.equals(f.row(task.id).get("state"))&&Files.notExists(f.standard().resolve(task.name)),
                    "invalid or cancelled "+field+" cannot publish");
        }
        // Local cancel releases the handle on the command executor.
        var partials=f.standard().resolve(".JavaRemote-partials");
        long deadline=System.nanoTime()+3_000_000_000L;
        while(true){
            try(var list=Files.list(partials)){if(list.findAny().isEmpty())break;}
            if(System.nanoTime()>=deadline)throw new AssertionError("tablet partials leaked");
            Thread.sleep(10);
        }
        checks++;
    }

    private static Map<String,Object> pollRequest(Fixture f,String kind)throws Exception{
        long deadline=System.nanoTime()+3_000_000_000L;
        while(System.nanoTime()<deadline){
            var item=f.sender.file(DESKTOP,f.desktop.id(),PENDING,EMPTY);
            if(kind.equals(item.get("status")))return item;
            if(!"empty".equals(item.get("status")))throw new AssertionError("wrong polling response: "+item.get("status"));
            Thread.sleep(15);
        }
        throw new AssertionError("no "+kind+" on authenticated tablet queue, worker error="+f.status().get("error"));
    }

    private static Map<?,?> page(Fixture f,String serial)throws Exception{
        long deadline=System.nanoTime()+3_000_000_000L;
        while(System.nanoTime()<deadline){
            if(f.status().get("browser") instanceof Map<?,?> page && serial.equals(page.get("serial")))return page;
            Thread.sleep(10);
        }
        throw new AssertionError("no browser page delivered");
    }

    private static void browseTablet(Fixture f,Tablet tablet,Tablet other,AccountPeers second,AccountDevices devices)throws Exception{
        String share=uuid(),route=uuid(),serial=uuid();
        String file="来自平板.txt";
        var dir=Files.createDirectory(f.root.resolve("browse-destination"));
        var cmd=Map.<String,Object>of("action","browse","side","remote","path","/工作","offset",0L,"serial",serial,
                "target",tablet.device.id(),"address",tablet.device.address());
        other.sync(f,DEFAULT);
        tablet.sync(f,route);
        f.download.command(cmd);
        check(page(f,serial).containsKey("error"),"unshared tablet does not advertise a filesystem");
        tablet.sync(f,route,share);
        check(f.receiver.view().stream().anyMatch(r->Boolean.TRUE.equals(r.get("tabletShare"))),"foreground share is active");
        check(!Json.stringify(f.receiver.view()).contains(share)&&!Json.stringify(devices.gossip()).contains(share),"share ID stays private");
        f.download.command(cmd);
        var pending=pollRequest(f,"directory");
        check(share.equals(pending.get("share"))&&"/工作".equals(pending.get("path")),"requested virtual path and lease");
        check(pending.equals(pollRequest(f,"directory")),"unacknowledged request is retryable");
        var response=new LinkedHashMap<String,Object>(pending);
        response.remove("status");
        response.put("op","directory");
        response.put("more",false);
        response.put("parent","/misleading");
        response.put("entries",List.of(Map.of("name",file,"path","/工作/../"+file,"directory",false,"size",CONTENT.length)));
        f.reject(response);
        response.put("entries",List.of(Map.of("name",file,"path","/工作/"+file,"directory",false,"size",CONTENT.length)));
        response.put("share",uuid());
        f.reject(response);
        response.put("share",share);
        tablet.source.set(SECOND);
        f.send(second,PENDING,EMPTY,"empty");
        f.send(second,response,EMPTY,"error");
        tablet.source.set(TABLET);
        check("ok".equals(f.sender.file(DESKTOP,f.desktop.id(),response,EMPTY).get("status")),"share owner may return a directory");
        f.reject(response);
        var result=page(f,serial);
        check("/".equals(result.get("parent"))&&"/工作".equals(result.get("path"))&&
                Json.stringify(result.get("entries")).contains(file)&&!Json.stringify(result).contains(share),"sanitized directory page");
        for(String bad:List.of("/..","not-absolute","/.private","/folder//sub","/x\\y","/x/")){
            try{TabletBrowser.path(bad);throw new AssertionError("invalid path accepted");}catch(IOException rejected){checks++;}
        }
        var pull=Map.<String,Object>of("action","pull","paths",List.of("/工作/"+file),
                "address",tablet.device.address(),"target",tablet.device.id(),"destination",dir.toString());
        f.download.command(pull);
        var request=pollRequest(f,"requestFile");
        check(!Json.stringify(request).contains(dir.getFileName().toString())&&share.equals(request.get("share")),
                "local write permission stays on the desktop");
        var task=new Task((String)request.get("id"),(String)request.get("attempt"),file,CONTENT.length,(String)request.get("inbox"));
        f.send(f.sender,task.with("start","share",uuid()),EMPTY,"destination");
        f.send(f.sender,task.with("start","share",share),EMPTY,"ok");
        f.expect(task,"begin","ok");
        f.send(f.sender,task.with("data","offset",0L),CONTENT,"ok");
        publish(f,task,CONTENT,dir);
        var upload=Map.<String,Object>of("action","send","paths",List.of(dir.resolve(file).toString()),
                "address",tablet.device.address(),"target",tablet.device.id(),"destination","/工作","inbox",route);
        check("".equals(f.download.command(upload).get("error")),"explicit tablet folder selected");
        var selected=pollRequest(f,"ok");
        check("/工作".equals(selected.get("destination"))&&share.equals(selected.get("share"))&&
                route.equals(selected.get("inbox")),"chosen tablet subfolder bound to foreground share");
        tablet.sync(f,route);
        var get=Map.<String,Object>of("op","pull","offset",0,"id",selected.get("id"),"attempt",selected.get("attempt"));
        f.send(f.sender,get,EMPTY,"cancelled");
        check(f.receiver.view().stream().noneMatch(r->r.containsKey("tabletShare")),"share revocation immediately reflected");
        check(!"".equals(f.download.command(upload).get("error")),"revoked destination never falls back silently");
        tablet.sync(f,route,share);
        f.download.command(cmd);
        pollRequest(f,"directory");
        f.receiver.pairedSenders(List.of());
        check(page(f,serial).containsKey("error"),"revocation interrupts an outstanding browse");
        f.receiver.pairedSenders(List.of(paired(tablet.device,true)));
        tablet.sync(f,DEFAULT);
    }

    private static Map<String,Object> signed(Map<String,Object> header,Map<String,Object> proof){
        var result=new LinkedHashMap<>(header);
        result.putAll(proof);
        return result;
    }

    private static void windowsBrowser(Fixture f,Tablet tablet,Tablet alternate,FileIdentityFixture signing)throws Exception{
        var dir=Files.createDirectory(f.root.resolve("windows-browse"));
        var path=Files.write(dir.resolve("windows.txt"),CONTENT);
        var hidden=Files.writeString(dir.resolve("secret.pem"),"test data");
        var challenge=tablet.sync(f,DEFAULT);
        check(challenge.matches("[0-9a-f]{64}"),"signed sync carries a desktop proof challenge");
        var proof=signing.sign(challenge);
        var plain=Map.<String,Object>of("op","browse","path",dir.toString(),"offset",0);
        f.reject(plain);
        f.reject(signed(plain,signing.sign("0".repeat(64))));
        f.reject(signed(plain,Map.of("controlPem",proof.get("controlPem"),"controlProof","invalid")));
        var browse=signed(plain,proof);
        var page=f.sender.file(DESKTOP,f.desktop.id(),browse,EMPTY);
        var remembered=f.sender.file(DESKTOP,f.desktop.id(),signed(Map.of(
                "op","browse","path",TransferPaths.RESUME,"offset",0),proof),EMPTY);
        check("ok".equals(remembered.get("status")) && dir.toString().equals(remembered.get("path")),
                "iPad reopens last verified desktop folder without another prompt");
        check("ok".equals(page.get("status"))&&dir.toString().equals(page.get("path"))&&
                page.get("entries") instanceof List<?> entries&&entries.size()==1&&entries.get(0) instanceof Map<?,?> item&&
                path.toString().equals(item.get("path")),"a paired tablet can browse only eligible desktop files");
        for(var invalid:List.of(dir,hidden))
            f.reject(signed(Map.of("op","pull","paths",List.of(invalid.toString()),"destination",""),proof));
        var request=Map.<String,Object>of("op","pull","paths",List.of(path.toString()),"destination","");
        f.reject(request);
        var pull=signed(request,proof);
        tablet.sync(f,"unavailable");
        f.reject(pull);
        check(challenge.equals(tablet.sync(f,DEFAULT)),"repeat sync preserves the active route challenge");
        var accepted=f.sender.file(DESKTOP,f.desktop.id(),pull,EMPTY);
        check("ok".equals(accepted.get("status"))&&Long.valueOf(1).equals(accepted.get("count")),
                "explicit tablet selection feeds the existing signed pull queue");
        f.download.hostActive();
        receive(f,f.pending(path,DEFAULT),CONTENT,tablet.clock);
        var inbound=new Task("uploaded.txt",CONTENT.length,DEFAULT);
        var start=inbound.with("start","destination",dir.toString());
        f.reject(start);
        f.send(f.sender,signed(start,proof),EMPTY,"ok");
        f.expect(inbound,"begin","ok");
        f.send(f.sender,inbound.with("data","offset",0L),CONTENT,"ok");
        publish(f,inbound,CONTENT,dir);
        check(Files.notExists(f.standard().resolve(inbound.name)),"tablet-specific destination cannot fall back silently");
        f.receiver.pairedSenders(List.of(paired(alternate.device,true)));
        var denied=f.sender.file(DESKTOP,f.desktop.id(),browse,EMPTY);
        check("error".equals(denied.get("status"))&&"pair".equals(denied.get("reason"))&&
                !denied.containsKey("entries"),"unpairing immediately blocks tablet browsing");
        f.receiver.pairedSenders(List.of(paired(tablet.device,true),paired(alternate.device,true)));
        tablet.sync(f,DEFAULT);
    }

    private static void downloads(Fixture f,Tablet tablet,Tablet alternate,AccountPeers second,AccountDevices local)throws Exception{
        var dir=Files.createDirectory(f.root.resolve("desktop-private"));
        Path unrelated=Files.writeString(dir.resolve("never-selected.txt"),"not selected by the user");
        Path empty=Files.createFile(dir.resolve("empty.txt"));
        byte[] content=new byte[1024*93+137];
        new Random(317).nextBytes(content);
        Path file=Files.write(dir.resolve("分块.bin"),content);
        String route=uuid();
        alternate.sync(f,DEFAULT);
        tablet.sync(f,route);
        check(f.receiver.view().stream().anyMatch(row->tablet.device.id().equals(row.get("id"))&&
                Boolean.TRUE.equals(row.get("tabletFiles"))&&Boolean.FALSE.equals(row.get("files"))&&
                route.equals(row.get("fileInbox"))),"a directly authenticated tablet advertises its receive route");
        check(!Json.stringify(local.gossip()).contains(route)&&!Json.stringify(local.gossip()).contains("tabletFiles"),
                "no tablet receive capability in forwarded device records");
        f.send(f.sender,PENDING,EMPTY,"empty");
        f.reject(Map.of("op","pending","path",unrelated.toString()));
        var unknown=new Task("guess.bin",1,DEFAULT);
        f.reject(unknown.with("pull","offset",0));
        check(!f.select(tablet.device,route,dir),"a tablet cannot be sent a folder");
        check(!f.select(tablet.device,route,empty,dir),"a rejected batch must not leak its first member");
        check(!f.select(tablet.device,uuid(),file),"stale custom route rejected before queuing");
        check(!f.select(tablet.device,dir.toString(),file),"a remote absolute path is not a destination token");
        f.send(f.sender,PENDING,EMPTY,"empty");
        var tail=Files.write(dir.resolve("queue-tail.txt"),CONTENT);
        check(f.select(tablet.device,route,empty,file,tail),"desktop sends its selected files without an inbound listener");
        Task zero=f.pending(empty,route);
        check(zero.equals(f.pending(empty,route)),"polling preserves the first file and attempt");
        receive(f,zero,EMPTY,tablet.clock);
        Task task=f.pending(file,route);
        check(!zero.id.equals(task.id)&&!zero.attempt.equals(task.attempt),"each file has independent routing IDs");
        var request=task.with("pull","offset",0L);
        request.put("path",unrelated.toString());
        f.reject(request);
        request.remove("path");
        request.put("attempt",zero.attempt);
        f.reject(request);
        tablet.source.set(SECOND);
        f.send(second,PENDING,EMPTY,"empty");
        f.send(second,task.with("pull","offset",0),EMPTY,"error");
        f.send(second,task.header("cancel"),EMPTY,"error");
        f.send(second,task.with("received","sha",UserAccount.hexHash(content)),EMPTY,"error");
        check(f.select(alternate.device,DEFAULT,empty),"a second tablet has an independent queue");
        tablet.source.set(TABLET);
        f.download.hostActive();
        long started=tablet.clock.transferNanos;
        receive(f,task,content,tablet.clock);
        check(tablet.clock.transferNanos-started>120_000_000_000L,"first large delivery exceeded the idle timeout");
        receive(f,f.pending(tail,route),CONTENT,tablet.clock);
        tablet.source.set(SECOND);
        f.send(second,PENDING,EMPTY,"empty");
        tablet.source.set(TABLET);
        f.send(f.sender,PENDING,EMPTY,"empty");
        check(Arrays.equals(Files.readAllBytes(file),content),"pulling never changes the desktop file");
        pullFailures(f,tablet,alternate,file);
        timeout(f,tablet,alternate,file);
    }

    private static void receive(Fixture f,Task task,byte[] content,TestClock clock)throws IOException{
        String hash=UserAccount.hexHash(content);
        int offset=0;
        do{
            // A multi-block file can run for more than two minutes while constantly progressing.
            if(offset!=0)clock.transferNanos+=61_000_000_000L;
            var request=task.with("pull","offset",(long)offset);
            var block=f.send(f.sender,request,EMPTY,"ok");
            byte[] bytes=Base64.getDecoder().decode((String)block.get("data"));
            int end=offset+bytes.length;
            check(bytes.length<=42*1024&&(bytes.length>0||content.length==0)&&end<=content.length&&
                    Arrays.equals(bytes,Arrays.copyOfRange(content,offset,end)),"bounded exact Base64 block");
            boolean eof=end==content.length;
            check(Boolean.valueOf(eof).equals(block.get("eof"))&&
                    (eof?hash.equals(block.get("sha")):"".equals(block.getOrDefault("sha",""))),
                    "SHA-256 appears only at the verified end of the file");
            if(offset==0&&content.length>0)
                check(Long.valueOf(TransferBudget.NORMAL).equals(block.get("limit")),"reverse transfer prioritizes capture");
            check(block.equals(f.send(f.sender,request,EMPTY,"ok")),"lost response can replay only the last block");
            check(((Number)f.row(task.id).get("bytes")).longValue()==end,"replaying a block cannot double progress");
            offset=end;
        }while(offset<content.length);
        check(!"completed".equals(f.row(task.id).get("state")),"EOF alone cannot confirm delivery");
        var receipt=task.with("received","sha",hash);
        f.send(f.sender,receipt,EMPTY,"completed");
        f.send(f.sender,receipt,EMPTY,"completed");
        f.reject(task.with("received","sha","0".repeat(64)));
        var row=f.row(task.id);
        check("completed".equals(row.get("state"))&&Boolean.FALSE.equals(row.get("incoming"))&&
                !row.containsKey("path"),"only an exact receipt completes the sender job");
        var after=f.sender.file(DESKTOP,f.desktop.id(),task.with("pull","offset",0),EMPTY);
        check(Set.of("completed","error").contains(after.get("status"))&&!after.containsKey("data"),
                "a completed job no longer serves bytes");
    }

    private static void pullFailures(Fixture f,Tablet tablet,Tablet alternate,Path file)throws IOException{
        check(f.select(tablet.device,DEFAULT,file),"default route remains available");
        Task cancelled=f.pending(file,DEFAULT);
        f.reject(cancelled.with("cancel","attempt",uuid()));
        f.expect(cancelled,"cancel","cancelled");
        f.send(f.sender,PENDING,EMPTY,"empty");
        check("cancelled".equals(f.row(cancelled.id).get("state")),"tablet can stop a queued download");
        check(f.select(tablet.device,DEFAULT,file),"reselect after cancellation");
        Task stopped=f.pending(file,DEFAULT);
        check(f.command("cancel",stopped.id),"sender can cancel a queued tablet delivery");
        var reply=f.sender.file(DESKTOP,f.desktop.id(),stopped.with("pull","offset",0),EMPTY);
        check(Set.of("error","cancelled").contains(reply.get("status"))&&!reply.containsKey("data"),
                "local cancellation takes effect before any further read");
        f.send(f.sender,PENDING,EMPTY,"empty");
        Path changed=Files.write(f.root.resolve("changed.txt"),CONTENT);
        check(f.select(tablet.device,DEFAULT,changed),"queue a snapshot of a selected file");
        Task stale=f.pending(changed,DEFAULT);
        Files.write(changed,EMPTY);
        f.reject(stale.with("pull","offset",0));
        check("cancelled".equals(f.row(stale.id).get("state")),"replacing the selected source stops reads");
        check(f.select(tablet.device,DEFAULT,file),"test nonsequential pull");
        Task skipped=f.pending(file,DEFAULT);
        f.reject(skipped.with("pull","offset",3));
        check("cancelled".equals(f.row(skipped.id).get("state")),"cannot skip the start of a file");
        var tiny=Files.write(f.root.resolve("receipt.txt"),CONTENT);
        check(f.select(tablet.device,DEFAULT,tiny),"send test receipt file");
        Task wrong=f.pending(tiny,DEFAULT);
        f.send(f.sender,wrong.with("pull","offset",0L),EMPTY,"ok");
        f.reject(wrong.with("received","sha","0".repeat(64)));
        check(!"completed".equals(f.row(wrong.id).get("state")),"wrong checksum is not a receipt");
        f.command("cancel",wrong.id);
        check(f.select(tablet.device,DEFAULT,file),"test revocation during transfer");
        Task task=f.pending(file,DEFAULT);
        f.send(f.sender,task.with("pull","offset",0L),EMPTY,"ok");
        f.receiver.pairedSenders(List.of(paired(alternate.device,true)));
        f.reject(PENDING);
        f.reject(task.with("pull","offset",0));
        check(!f.select(tablet.device,DEFAULT,tiny),"no new transfer after unpairing");
        var both=List.of(paired(tablet.device,true),paired(alternate.device,true));
        f.receiver.pairedSenders(both);
        f.reject(PENDING);
        f.reject(task.with("pull","offset",0));
        tablet.sync(f,DEFAULT);
        f.command("cancel",task.id);
    }

    private static void timeout(Fixture f,Tablet tablet,Tablet alternate,Path file)throws IOException{
        var time=tablet.clock;
        var both=List.of(paired(tablet.device,true),paired(alternate.device,true));
        check(f.select(tablet.device,DEFAULT,file),"expiry fixture selected by the sender");
        var abandoned=f.pending(file,DEFAULT);
        time.transferNanos+=119_000_000_000L;
        check(f.pending(file,DEFAULT).equals(abandoned),"queued job is accessible before timeout");
        time.transferNanos+=2_000_000_000L;
        f.send(f.sender,PENDING,EMPTY,"empty");
        var reply=f.sender.file(DESKTOP,f.desktop.id(),abandoned.with("pull","offset",0),EMPTY);
        check(Set.of("error","cancelled").contains(reply.get("status"))&&!reply.containsKey("data"),
                "polling cannot keep unclaimed files available indefinitely");
        check(f.select(tablet.device,DEFAULT,file),"sender selects a retry test file");
        var duplicate=f.pending(file,DEFAULT).with("pull","offset",0L);
        var block=f.send(f.sender,duplicate,EMPTY,"ok");
        time.transferNanos+=119_000_000_000L;
        check(block.equals(f.send(f.sender,duplicate,EMPTY,"ok")),"last block remains available for a transient retry");
        time.transferNanos+=2_000_000_000L;
        f.send(f.sender,duplicate,EMPTY,"cancelled");
        f.send(f.sender,PENDING,EMPTY,"empty");
        time.now+=16_000;
        f.reject(PENDING);
        check(!f.select(tablet.device,DEFAULT,file),"stale pairing evidence cannot enqueue");
        f.receiver.pairedSenders(both);
        tablet.sync(f,DEFAULT);
        time.now+=26_000;
        f.receiver.pairedSenders(both);
        // Renew only the tablet's knowledge of Windows to test the independent server-side expiry.
        tablet.known.direct(f.desktop,time.now);
        f.reject(PENDING);
        check(!f.select(tablet.device,DEFAULT,file),"expired direct presence cannot enqueue");
        tablet.sync(f,DEFAULT);
        f.send(f.sender,PENDING,EMPTY,"empty");
    }
}
