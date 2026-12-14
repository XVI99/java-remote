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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/** Real signed HTTP on two isolated loopback ports. No Tailscale, capture or clipboard access. */
public final class FileTransfersTest {
    private static final String LEFT="100.64.5.21", RIGHT="100.64.5.22";
    private static final String LEFT_ID="11111111-1111-4111-8111-111111111111", RIGHT_ID="22222222-2222-4222-8222-222222222222";
    private static int checks;

    public static void main(String[] args)throws Exception {
        budget();
        Path root=Files.createTempDirectory("jrc-file-http-").toRealPath();
        try { run(root); }
        finally {
            try(var paths=Files.walk(root)){
                for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
            }
        }
        System.out.println("PASS "+checks+" signed file transfer checks (loopback only, no personal files or clipboard)");
    }

    /** Exercise the monotonic budget without sleeping through the recovery window. */
    private static void budget() {
        final long second=TimeUnit.SECONDS.toNanos(1);
        final int high=TransferBudget.NORMAL,low=TransferBudget.CONGESTED;
        var budget=new TransferBudget();
        budget.hostPressure(0);
        check(budget.ceiling(0)==0,"a remote hint cannot start local stream priority");
        budget.hostActive(0);
        check(budget.ceiling(0)==high,"inbound capture alone activates stream priority");
        budget.hostPressure(second);
        check(budget.ceiling(second)==low,"confirmed capture honors the authenticated viewer hint");
        check(budget.ceiling(5*second)==0,"expired capture releases the cap");
        check(!budget.viewer(LEFT,false,6*second)&&budget.ceiling(6*second)==high,"healthy view-only session limits files");
        check(budget.viewer(LEFT,true,7*second)&&budget.ceiling(7*second)==low,"immediate congestion backoff");
        check(!budget.viewer(LEFT,true,8*second)&&budget.viewer(LEFT,true,9*second),"pressure hints coalesced");
        budget.viewer(LEFT,false,10*second);
        check(budget.ceiling(14*second)==low,"short clear period does not bounce to full rate");
        int previous=low;
        for(int i=15;i<=22;i++){
            int next=budget.ceiling(i*second);
            check(next>previous&&next<=high,"monotonic recovery");
            previous=next;
        }
        check(previous==high,"stable stream recovers the normal budget");
        budget.viewer(LEFT,true,23*second);
        budget.viewer(LEFT,false,24*second);
        budget.viewer(LEFT,true,30*second);
        check(budget.ceiling(30*second)==low,"renewed congestion cancels recovery");
        for(int i=0;i<FileTransfers.CAPACITY;i++)budget.share("job"+i,30*second);
        int share=budget.share("job0",30*second);
        check(share>0&&share*FileTransfers.CAPACITY==low,"full queue cannot multiply the budget");
        check(TransferBudget.remote(1)==share&&TransferBudget.remote(Long.MAX_VALUE)==high,"bounded remote hint");
        check(TransferBudget.chunk(share)<=share/2&&TransferBudget.spacing(share,TransferBudget.chunk(share))<=second/2,
                "many flows still make progress without long waits");
        check(budget.share("job0",32*second)==low,"idle flows expire");
        check(budget.share("job1",32*second)==low/2&&budget.share("job0",32*second)==low/2,"bidirectional fair sharing");
        budget.release("job1");
        check(budget.share("job0",32*second)==low,"paused flow relinquishes its share");
        check(TransferBudget.chunk(high)==48*1024&&TransferBudget.chunk(low)==6*1024,"short streaming chunks");
        check(TransferBudget.spacing(low,0)>0&&TransferBudget.spacing(low,TransferBudget.chunk(low))<second/20,
                "metadata charged and congested spacing bounded");
        budget.viewer("",false,33*second);
        check(budget.share("job0",33*second)==0&&TransferBudget.chunk(0)==AccountPeerProtocol.FILE_CHUNK
                &&TransferBudget.spacing(0,AccountPeerProtocol.FILE_CHUNK)==0,"closing the last stream removes file pacing");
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
            var secrets=NativeDisplays.supportsPlatform()?SunshineSecretStore.windows():SunshineTestFixture.IDENTITY_STORE;
            var inboxes=new TransferInboxes(root.resolve("in-right"),root.resolve("b"),b.scope(),secrets);
            try(var left=new AccountPeers(a,one,leftDevice,fast,loopback,route,ip->RIGHT);
                var right=new AccountPeers(b,two,rightDevice,slow,loopback,route,ip->source.get());
                var upload=new FileTransfers(root.resolve("in-left"),a.scope(),link::get,null);
                var download=new FileTransfers(inboxes,b.scope(),()->right,null)){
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
                check(Boolean.TRUE.equals(first.status().get("limited"))&&number(first.status(),"localLimit")==0,
                        "sender sees a remote-only limit");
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
                first.congested=false;
                customInboxes(root,first,second,left,right,one,b.scope(),secrets);
                streaming(root,left,first,second);
                delayedHint(root,left,second,a.scope());
                retryWindow(root,a.scope(),left,second);
                transportFailures(root,ports,first,second);
                restartPresence(root,b,slow,leftDevice,rightDevice,ports,one,left,first,second);
            }
        }
    }

    /** Use a monotonic test clock for the outage budget. The actual scheduler and HTTP are real. */
    private static void retryWindow(Path root,String scope,AccountPeers left,Client receiver)throws Exception {
        final long end=TimeUnit.MINUTES.toNanos(10);
        long now=0;
        FileTransfers.Recovery retry=null;
        int attempts=0;
        while(now<end&&attempts<80){
            retry=FileTransfers.Recovery.after(retry,now);
            if(retry.next()<=now||retry.next()>end||retry.remainingMillis(now)>18_000)
                throw new AssertionError("unbounded retry delay");
            now=retry.next();attempts++;
        }
        check(now==end&&attempts>30&&attempts<50&&retry.expired(now),"ten-minute retry deadline without a tight loop");
        var clock=new AtomicLong();
        var calls=new AtomicInteger();
        var connected=new AtomicBoolean();
        try(var manager=new FileTransfers(new TransferInboxes(root.resolve("recovery")),scope,
                ()->connected.get()||calls.incrementAndGet()==1?left:null,null,clock::get)){
            Client sender=new Client(manager,RIGHT);
            Path file=binary(root.resolve("outage.bin"),8192);
            String id=sender.send(file);
            var waiting=sender.await(id,"waiting");
            check(number(waiting,"retryCount")==1&&number(waiting,"retryIn")==1&&!waiting.get("error").toString().isEmpty(),
                    "observable next attempt and delay");
            clock.set(TimeUnit.SECONDS.toNanos(75));
            sender.await(id,row->"waiting".equals(row.get("state"))&&number(row,"retryCount")>=2);
            int probes=calls.get();
            clock.set(end);
            var expired=sender.await(id,"failed");
            check(calls.get()==probes&&!expired.containsKey("retryCount")&&receiver.job(id)==null,
                    "deadline stops before another request");
            connected.set(true);
            sender.control(id,"resume");
            sender.await(id,"completed");
            check(Files.mismatch(file,Path.of((String)receiver.await(id,"completed").get("path")))==-1,
                    "manual retry after expiry starts a fresh window");

            for(boolean cancel:new boolean[]{true,false}){
                calls.set(0);connected.set(false);
                String next=sender.send(file);
                sender.await(next,"waiting");
                sender.control(next,cancel?"cancel":"pause");
                connected.set(true);clock.addAndGet(end*2);
                Thread.sleep(700); // Let the superseded first backoff timer fire.
                check((cancel?"cancelled":"paused").equals(sender.job(next).get("state"))&&receiver.job(next)==null,
                        "manual action invalidates the pending retry");
                if(!cancel){
                    sender.control(next,"resume");
                    sender.await(next,"completed");
                    check(receiver.job(next)!=null,"deliberate pause does not consume the recovery window");
                }
            }
        }
    }

    /** Simulate transient HTTP service failures and permanent identity errors on loopback only. */
    private static void transportFailures(Path root,Map<String,Integer> ports,Client sender,Client receiver)throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        int previous=ports.get(RIGHT);
        var code=new AtomicInteger();
        var attempts=new AtomicInteger();
        server.createContext("/v1/file",exchange->{
            try(exchange){
                exchange.getRequestBody().readAllBytes();
                attempts.incrementAndGet();
                // A 200 response deliberately lacks a signed proof.
                exchange.sendResponseHeaders(code.get(),-1);
            }
        });
        server.start();
        try{
            ports.put(RIGHT,server.getAddress().getPort());
            Predicate<Map<String,Object>> stopped=row->List.of("failed","waiting").contains(row.get("state"));
            for(int status:new int[]{403,409,200,400}){
                code.set(status);
                String id=sender.send(binary(root.resolve("reject-"+status+".bin"),1024));
                check("failed".equals(sender.await(id,stopped).get("state"))&&receiver.job(id)==null,
                        "auth, clock, unsigned and invalid protocol failures are permanent");
            }
            check(attempts.get()==4,"no retry or hold sent after rejected requests");
            code.set(503);
            String id=sender.send(binary(root.resolve("busy.bin"),1024));
            check(number(sender.await(id,"waiting"),"retryCount")==1,"busy service is retryable");
            ports.put(RIGHT,previous);
            sender.await(id,"completed");
            check(receiver.job(id)!=null,"transfer resumes when the service recovers");
        }finally{
            ports.put(RIGHT,previous);
            server.stop(0);
        }
    }

    /** Restart both the listener and the registry with a partially received file on disk. */
    private static void restartPresence(Path root,UserAccount account,Clock clock,AccountDevices.Device source,
                                        AccountDevices.Device target,Map<String,Integer> ports,AccountDevices outgoing,
                                        AccountPeers left,Client first,Client second)throws Exception {
        Path settings=Files.createDirectory(root.resolve("cold")),inbox=root.resolve("in-right");
        var seed=new AccountDevices(settings,account.scope(),RIGHT_ID,SunshineTestFixture.IDENTITY_STORE);
        check(seed.direct(source,clock.millis()),"cold-start fixture has a known device");
        seed.save();
        Path file=binary(root.resolve("account-restart.bin"),512*1024);
        first.watching=true;
        String id=first.send(file,"default");
        first.await(id,row->number(row,"bytes")>0);
        first.control(id,"pause");
        long saved=number(second.await(id,"waiting"),"bytes");
        check(saved>0&&saved<Files.size(file),"durable prefix before account service restarts");
        var restored=new AccountDevices(settings,account.scope(),RIGHT_ID,SunshineTestFixture.IDENTITY_STORE);
        check(restored.byAddress(LEFT)!=null&&!restored.authenticated(LEFT_ID,LEFT,clock.millis()),
                "stored records do not restore live authentication");
        int previous=ports.get(RIGHT);
        try(var fresh=new AccountPeers(account,restored,target,clock,new InetSocketAddress("127.0.0.1",0),
                address->new InetSocketAddress("127.0.0.1",ports.get(address)),ip->LEFT);
            var downloads=new FileTransfers(inbox,account.scope(),()->fresh,null)){
            var peer=new Client(downloads,LEFT);
            fresh.attach(downloads);
            ports.put(RIGHT,fresh.listeningPort());
            var probe=new Wire(left).header("data",Map.of("offset",0));
            var before=left.file(RIGHT,RIGHT_ID,probe,new byte[]{1});
            check(before.equals(Map.of("status","restart")),"cold start returns only the signed retry status");
            first.control(id,"resume");
            first.await(id,"waiting");
            check(peer.jobs().isEmpty()&&Files.notExists(inbox.resolve(file.getFileName()))
                    &&!restored.authenticated(LEFT_ID,LEFT,clock.millis()),"no job or writes before direct authorization");
            fresh.add(LEFT); // Same signed sync as normal discovery, without relying on its timer.
            first.await(id,"completed");
            var delivered=peer.await(id,"completed");
            check(Files.mismatch(file,Path.of((String)delivered.get("path")))==-1,
                    "in-flight upload automatically recovers after a signed sync");
            restored.forget(LEFT_ID);
            String denied=first.send(file,"default");
            Predicate<Map<String,Object>> stopped=row->List.of("failed","waiting").contains(row.get("state"));
            check("failed".equals(first.await(denied,stopped).get("state"))&&peer.job(denied)==null,
                    "receiver-side removal is not retryable");
            outgoing.forget(RIGHT_ID);
            first.control(denied,"resume");
            check("failed".equals(first.await(denied,stopped).get("state"))&&peer.job(denied)==null,
                    "sender-side removal is not retryable");
        }finally{ports.put(RIGHT,previous);}
    }

    private static void streaming(Path root,AccountPeers left,Client first,Client second)throws Exception {
        var a=new Wire(left);
        var b=new Wire(left);
        a.send("pressure",Map.of());
        check(number(second.status(),"localLimit")==0,"peer alone cannot throttle an idle receiver");
        second.watching=true;
        check(number(second.status(),"localLimit")==TransferBudget.NORMAL,"watch mode receives the same priority as control");
        var startA=Map.<String,Object>of("key","4".repeat(64),"name","a.bin","count",1,"total",2);
        var startB=Map.<String,Object>of("key","5".repeat(64),"name","b.bin","count",1,"total",2);
        check(number(a.send("start",startA),"limit")==TransferBudget.NORMAL,"single inbound share");
        check(number(b.send("start",startB),"limit")==TransferBudget.NORMAL/2,"two incoming jobs share one cap");
        var begin=Map.<String,Object>of("path","a.bin","dir",false,"size",2,"modified",123);
        check(number(a.send("begin",begin),"limit")==TransferBudget.NORMAL/2,"existing flow gets updated share on the next ACK");
        second.control(b.id(),"pause");
        var answer=left.file(RIGHT,RIGHT_ID,a.header("data",Map.of("offset",0)),new byte[]{1});
        check(number(answer,"limit")==TransferBudget.NORMAL,"pause immediately releases the other flow's share");
        second.control(b.id(),"cancel");second.control(a.id(),"cancel");
        second.watching=false;
        check(number(second.status(),"localLimit")==0,"viewer closure is immediate");

        // The receiving computer is only hosting. An authenticated pressure
        // pulse from the viewer also slows transfers with any other peer.
        second.manager.hostActive();
        first.congested=true;
        first.status();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(number(second.status(),"localLimit")!=TransferBudget.CONGESTED&&System.nanoTime()<deadline)
            Thread.sleep(10);
        check(number(second.status(),"localLimit")==TransferBudget.CONGESTED,"viewer pressure reaches host over signed channel");
        final int size=128*1024;
        Path toRight=binary(root.resolve("stream-a.bin"),size),toLeft=binary(root.resolve("stream-b.bin"),size);
        long start=System.nanoTime();
        String rightId=first.send(toRight),leftId=second.send(toLeft);
        boolean overlap=false;
        while(System.nanoTime()-start<TimeUnit.SECONDS.toNanos(3)){
            long sent=number(first.job(rightId),"bytes"),received=number(second.job(leftId),"bytes");
            if(sent>0&&received>0&&sent<size&&received<size){overlap=true;break;}
            Thread.sleep(10);
        }
        check(overlap,"both directions make progress concurrently");
        first.await(rightId,"completed");second.await(leftId,"completed");
        long elapsed=System.nanoTime()-start;
        check(elapsed*TransferBudget.CONGESTED>=(2L*size-2L*TransferBudget.chunk(TransferBudget.CONGESTED))*1_000_000_000L,
                "combined simultaneous transfers respect congestion budget");
        System.out.printf(java.util.Locale.ROOT,"Paced loopback payload, both directions combined: %.1f KiB/s%n",
                2.0*size*1_000_000_000/elapsed/1024);
        check(Files.mismatch(toRight,Path.of((String)second.job(rightId).get("path")))==-1
                &&Files.mismatch(toLeft,Path.of((String)first.job(leftId).get("path")))==-1,"paced deliveries intact");
        first.congested=false;
        check(Boolean.FALSE.equals(first.status().get("limited")),"completed remote shares cannot pin stream mode");
    }

    /** The best-effort pressure request cannot starve control traffic if its network path stalls. */
    private static void delayedHint(Path root,AccountPeers left,Client receiver,String scope)throws Exception {
        var entered=new CountDownLatch(1);
        var unblock=new CountDownLatch(1);
        var timedOut=new AtomicBoolean();
        var initial=new AtomicBoolean(true);
        try(var slow=new FileTransfers(root.resolve("slow"),scope,()->{
            if(initial.compareAndSet(true,false)){
                entered.countDown();
                try{timedOut.set(!unblock.await(5,TimeUnit.SECONDS));}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                return null;
            }
            return left;
        },null)){
            try{
                var sender=new Client(slow,RIGHT);
                sender.congested=true;
                sender.status();
                check(entered.await(2,TimeUnit.SECONDS),"pressure request was scheduled");
                String id=sender.send(binary(root.resolve("unblocked.bin"),512*1024));
                receiver.await(id,row->number(row,"bytes")>0);
                sender.control(id,"cancel");
                receiver.await(id,"cancelled");
                check(!timedOut.get(),"sender, status and cancellation bypass stalled pressure hint");
            }finally{unblock.countDown();}
        }
    }

    private static void customInboxes(Path root,Client first,Client second,AccountPeers left,AccountPeers right,
                                      AccountDevices one,String scope,SunshineSecretStore secrets)throws Exception {
        Path standard=root.resolve("in-right"),settings=root.resolve("b");
        Path custom=Files.createDirectory(root.resolve("接收目录 A")),other=Files.createDirectory(root.resolve("接收目录 B"));
        var choice=second.call("chooseInbox",Map.of("path",custom.toString()));
        check(Boolean.TRUE.equals(choice.get("customInbox"))&&custom.toString().equals(choice.get("inbox")),"selected receiver path");
        left.add(RIGHT);
        String token=(String)left.view().get(0).get("fileInbox");
        check(TransferInboxes.customToken(token)&&!left.view().toString().contains(custom.getFileName().toString()),
                "only opaque choice is shared");
        check(one.gossip().stream().noneMatch(row->row.containsKey("fileInbox")),"no folder selection in gossip");
        right.preparePair(LEFT,"c".repeat(64),"1234");
        check(token.equals(left.view().get(0).get("fileInbox")),"direct pairing refresh keeps the approved option");
        var reloaded=new TransferInboxes(standard,settings,scope,secrets);
        check(token.equals(reloaded.advertised())&&reloaded.resolve(token).path().equals(custom),"folder selection survives login");
        check("default".equals(new TransferInboxes(standard,settings,"other",secrets).advertised()),"settings isolated per account");
        var record=settings.resolve("inbox-"+scope+".dpapi");
        if(NativeDisplays.supportsPlatform())
            check(!new String(Files.readAllBytes(record),java.nio.charset.StandardCharsets.UTF_8).contains(token),"Windows encrypts the persisted token");
        second.call("chooseInbox",Map.of("path",custom.toString()));
        check(token.equals(second.manager.advertisedInbox()),"choosing the same folder keeps the selection");
        for(var bad:List.of("relative",custom.getRoot().toString(),custom.resolve("../in-right").toString(),
                custom.resolve(".JavaRemote-partials").toString(),root.resolve("说明.txt").toString(),
                "\\\\invalid.example\\share",root.resolve("missing").toString())){
            var refusal=second.manager.command(Map.of("action","chooseInbox","path",bad));
            check(!"".equals(refusal.get("error"))&&custom.toString().equals(refusal.get("inbox")),
                    "invalid selection rejected without clearing current preference");
        }

        var small=Files.writeString(root.resolve("送达.txt"),"hello");
        String a=first.send(small,token),b=first.send(small,"default");
        first.await(a,"completed");first.await(b,"completed");
        var received=custom.resolve(small.getFileName());
        check(received.toString().equals(second.job(a).get("path"))&&Files.mismatch(small,received)==-1,
                "explicit custom route reached chosen folder");
        check(standard.resolve(small.getFileName()).toString().equals(second.job(b).get("path")),"explicit default reaches standard folder");
        String legacy=first.send(small);
        first.await(legacy,"completed");
        check(custom.resolve("送达 (1).txt").toString().equals(second.job(legacy).get("path")),
                "legacy sender follows receiver preference with collision suffix");
        byte[] data={1,2,3,4,5,6};
        String name="pin.bin";
        var start=Map.<String,Object>of("name",name,"key","d".repeat(64),"count",1,"total",data.length,"inbox",token);
        var begin=Map.<String,Object>of("path",name,"dir",false,"size",data.length,"modified",4567);
        var pinned=new Wire(left);
        check(token.equals(pinned.send("start",start).get("inbox")),"receiver echoes the selected route before data");
        pinned.send("begin",begin);
        pinned.data(0,Arrays.copyOf(data,3));
        pinned.send("hold",Map.of());
        second.call("chooseInbox",Map.of("path",other.toString()));
        left.add(RIGHT);
        String next=(String)left.view().get(0).get("fileInbox");
        check(TransferInboxes.customToken(next)&&!token.equals(next),"changing the receiver folder rotates the selection");
        check(other.toString().equals(second.call("openInbox",Map.of("id","")).get("openInbox"))&&
                custom.toString().equals(second.call("openInbox",Map.of("id",a)).get("openInbox")),
                "open a previous delivery's actual location after changing the preference");

        var alternate=new LinkedHashMap<>(start);
        alternate.put("inbox",next);
        var redirected=left.file(RIGHT,RIGHT_ID,pinned.header("start",alternate),new byte[0]);
        check("destination".equals(redirected.get("status")),"existing transfer cannot be redirected");
        int count=second.jobs().size();
        for(String stale:List.of(token,root.toString(),"../escape","\\\\invalid.example\\share",UUID.randomUUID().toString())){
            var rejected=new LinkedHashMap<>(start);
            rejected.put("inbox",stale);
            var reply=left.file(RIGHT,RIGHT_ID,new Wire(left).header("start",rejected),new byte[0]);
            check("destination".equals(reply.get("status"))&&second.jobs().size()==count,"stale or arbitrary destination rejected");
        }
        var parallel=new Wire(left);
        parallel.send("start",alternate);
        check(number(parallel.send("begin",begin),"offset")==0,"different folders never reuse the same prefix");
        pinned.send("start",start);
        check(number(pinned.send("begin",begin),"offset")==3,"paused task still uses its original folder");
        parallel.data(0,data);
        pinned.data(3,Arrays.copyOfRange(data,3,data.length));
        for(var wire:List.of(pinned,parallel)){
            wire.send("finish",Map.of("sha",UserAccount.hexHash(data)));
            wire.send("publish",Map.of());
        }
        check(Arrays.equals(Files.readAllBytes(custom.resolve(name)),data)&&Arrays.equals(Files.readAllBytes(other.resolve(name)),data),
                "two independent resumable deliveries completed");
        Files.move(other,root.resolve("moved"));
        Files.createDirectory(other);
        check(!"".equals(second.manager.command(Map.of("action","openInbox")).get("error")),
                "replaced directory is not trusted on open");
        var swapped=left.file(RIGHT,RIGHT_ID,new Wire(left).header("start",alternate),new byte[0]);
        check("error".equals(swapped.get("status"))&&Files.notExists(other.resolve(".JavaRemote-partials")),
                "replaced directory rejected before writing partials");
        Files.writeString(record,"invalid");
        var damaged=new TransferInboxes(standard,settings,scope,secrets);
        check("unavailable".equals(damaged.advertised())&&damaged.current()==null,
                "corrupt settings need a new choice and never silently reroute");
        var reset=second.call("resetInbox",Map.of());
        left.add(RIGHT);
        check(Boolean.FALSE.equals(reset.get("customInbox"))&&standard.toString().equals(reset.get("inbox"))&&
                "default".equals(left.view().get(0).get("fileInbox"))&&Files.notExists(record),"reset clears the preference");
        check("destination".equals(left.file(RIGHT,RIGHT_ID,new Wire(left).header("start",alternate),new byte[0]).get("status")),
                "reset invalidates old explicit targets");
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
        boolean congested,watching;
        Client(FileTransfers manager,String address){this.manager=manager;this.address=address;}

        Map<String,Object> call(String action,Map<String,Object> fields) {
            var request=new LinkedHashMap<>(fields);
            request.put("action",action);request.put("address",address);
            request.put("viewer",congested||watching?address:"");request.put("congested",congested);
            var response=manager.command(request);
            if(!Boolean.TRUE.equals(response.get("transfer"))||!"".equals(response.get("error")))
                throw new AssertionError(action+" error: "+response.get("error"));
            return response;
        }
        Map<String,Object> status(){return call("status",Map.of());}
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> jobs(){return (List<Map<String,Object>>)status().get("jobs");}
        String send(Path path){return send(path,"");}
        String send(Path path,String token){
            var fields=new LinkedHashMap<String,Object>();
            fields.put("paths",List.of(path.toString()));
            if(!token.isEmpty())fields.put("inbox",token);
            call("send",fields);
            return (String)jobs().stream().filter(row->Boolean.FALSE.equals(row.get("incoming"))&&
                    path.getFileName().toString().equals(row.get("name"))).reduce((old,last)->last).orElseThrow().get("id");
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
