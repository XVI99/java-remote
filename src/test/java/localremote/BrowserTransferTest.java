package localremote;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Signed loopback only. All selected files and directory entries are synthetic fixtures. */
public final class BrowserTransferTest {
    private static final String A="100.64.5.21",B="100.64.5.22";
    private static final String OTHER="b".repeat(64);
    private static int checks;
    private static void check(boolean value,String reason){if(!value)throw new AssertionError(reason);checks++;}
    private static String uuid(){return UUID.randomUUID().toString();}
    private static final class TestClock extends Clock {
        volatile long now=System.currentTimeMillis();
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return Clock.fixed(instant(),zone);}
        @Override public Instant instant(){return Instant.ofEpochMilli(now);}
    }
    private static SunshineAdminClient.Client paired(String hash,boolean enabled){
        return new SunshineAdminClient.Client(uuid(),"Fixture",enabled,hash);
    }

    public static void main(String[] args)throws Exception{
        // Keep fixtures out of Temp under AppData. That whole tree is deliberately inaccessible.
        var build=Path.of(BrowserTransferTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
        Path root=Files.createTempDirectory(build,"jrc-browser-").toRealPath();
        try{locations(root);run(root);parallelPanes();inboxOnly(root);}
        finally{
            try(var paths=Files.walk(root)){
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS "+checks+" paired disk browsing and transfer checks (synthetic loopback)");
    }

    private static void locations(Path root)throws Exception{
        Path prefs=Files.createDirectory(root.resolve("preferences"));
        Path desktop=Files.createDirectory(root.resolve("Desktop"));
        Path local=Files.createDirectory(root.resolve("本机选择"));
        Path remote=Files.createDirectory(root.resolve("远端选择"));
        var settings=new TransferInboxes(root,prefs,"fixture",SunshineTestFixture.IDENTITY_STORE);
        check(TransferPaths.DESKTOP.equals(settings.location("local")) &&
                desktop.toString().equals(TransferPaths.initial(settings.location("local"),desktop).get("path")),
                "the first visit starts on the desktop");
        settings.remember("local",local.toString());
        settings.remember("peer",remote.toString());
        settings.remember("peer",remote.getRoot().toString());
        settings.remember("local","");
        var restored=new TransferInboxes(root,prefs,"fixture",SunshineTestFixture.IDENTITY_STORE);
        check(restored.location("local").equals(local.toString())&&restored.location("peer").equals(remote.toString())&&
                restored.location("another").equals(TransferPaths.DESKTOP)&&restored.current().path().equals(root),
                "local and peer last folders persist independently without changing the default inbox");
        var other=new TransferInboxes(root,prefs,"other",SunshineTestFixture.IDENTITY_STORE);
        check(other.location("peer").equals(TransferPaths.DESKTOP),"different profiles do not share history");
        Files.delete(remote);
        var fallback=TransferPaths.initial(restored.location("peer"),desktop);
        check(TransferPaths.received(TransferPaths.DESKTOP,0,fallback).get("path").equals(desktop.toString()),
                "a deleted folder falls back to that machine's desktop");
        try{
            TransferPaths.received(local.toString(),0,fallback);
            throw new AssertionError("unrequested directory was accepted");
        }catch(IOException expected){checks++;}
    }

    private record Workbench(FileTransfers files,String target,String address) {
        Map<String,Object> status(){return files.command(Map.of("action","status"));}
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> jobs(){return (List<Map<String,Object>>)status().get("jobs");}
        Map<String,Object> await(String name,String phase)throws Exception{
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
            while(System.nanoTime()<until){
                for(var row:jobs())if(name.equals(row.get("name"))&&phase.equals(row.get("state")))return row;
                Thread.sleep(15);
            }
            throw new AssertionError("missing "+phase+" file job");
        }
        @SuppressWarnings("unchecked")
        Map<String,Object> page(String side,String path,long offset)throws Exception{
            String id=side+"-"+uuid();
            var request=Map.<String,Object>of("action","browse","side",side,"serial",id,"path",path,"offset",offset,
                    "address",address,"target",target);
            var result=files.command(request);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(result.get("browser")==null&&Boolean.TRUE.equals(result.get("browserPending"))&&System.nanoTime()<until){
                Thread.sleep(10);result=status();
            }
            check(result.containsKey("jobs")&&result.containsKey("browser"),"a page travels with an ordinary status reply");
            var page=(Map<String,Object>)result.get("browser");
            if(Boolean.TRUE.equals(page.get("retryRead")))
                check(result.get("fileChallenges") instanceof Map<?,?> proofs && proofs.containsKey(target),
                        "the native client receives the replacement challenge with the pending page");
            check(side.equals(page.get("side"))&&id.equals(page.get("serial"))&&Long.valueOf(offset).equals(page.get("offset")),
                    "pane, serial and offset identify a single response");
            return page;
        }
        void blocked(String path)throws Exception{
            var reply=page("remote",path,0);
            check(!"".equals(reply.get("error"))&&List.of().equals(reply.get("entries")),"blocked path returned data");
        }
        Map<String,Object> action(String action,String destination,Path... sources)throws Exception{
            var result=files.command(Map.of("action",action,"address",address,"target",target,
                    "paths",java.util.Arrays.stream(sources).map(Path::toString).toList(),"destination",destination));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(Boolean.TRUE.equals(result.get("browserPending"))&&System.nanoTime()<deadline){
                Thread.sleep(10);result=status();
            }
            check(!Boolean.TRUE.equals(result.get("browserPending")),"browser worker completed");
            return result;
        }
    }

    // Older receivers advertise ordinary deliveries but no directory challenge.
    private static void inboxOnly(Path root)throws Exception{
        var clock=new TestClock();
        var local=new AccountDevices.Device(uuid(),"A",A,47989,"1".repeat(64),clock.now);
        var remote=new AccountDevices.Device(uuid(),"B",B,47989,"2".repeat(64),clock.now);
        var loopback=new InetSocketAddress("127.0.0.1",0);
        var server=com.sun.net.httpserver.HttpServer.create(loopback,0);
        try(var account=UserAccount.fromPassword("legacy-fixture","fixture-secret".toCharArray())){
            var protocol=new AccountPeerProtocol(account,clock);
            var denied=new java.util.concurrent.atomic.AtomicBoolean();
            server.createContext("/v1/sync",exchange->{
                try(exchange){
                    var headers=exchange.getRequestHeaders();
                    var request=new AccountPeerProtocol.Request(headers.getFirst("X-JRC-Nonce"),
                            headers.getFirst("X-JRC-Time"),headers.getFirst("X-JRC-Proof"),
                            exchange.getRequestBody().readAllBytes());
                    if(denied.get() || !protocol.accept(B,"sync",headers.getFirst("X-JRC-Account"),request)){
                        exchange.sendResponseHeaders(403,-1);return;
                    }
                    byte[] body=Json.stringify(Map.of("self",remote.json(),"fileInbox","default"))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("X-JRC-Proof",protocol.responseProof(B,"sync",request,body));
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var devices=new AccountDevices(Files.createDirectory(root.resolve("legacy")),account.scope(),
                    local.id(),SunshineTestFixture.IDENTITY_STORE);
            devices.direct(remote,clock.now,false,"default");
            try(var client=new AccountPeers(account,devices,local,clock,loopback,address->server.getAddress(),ip->B);
                var files=new FileTransfers(root.resolve("legacy-inbox"),account.scope(),()->client,null)){
                client.attach(files);
                client.controlClient("3".repeat(64));
                var ui=new Workbench(files,remote.id(),B);
                var page=ui.page("remote",TransferPaths.RESUME,0);
                check(Boolean.TRUE.equals(page.get("inboxOnly"))&&!page.containsKey("pairRequired")&&
                        List.of().equals(page.get("entries")),"signed legacy inbox still accepts direct sends");
                denied.set(true);
                var rejected=ui.page("remote",TransferPaths.RESUME,0);
                check(!rejected.containsKey("inboxOnly") && !rejected.containsKey("pairRequired") &&
                        !"".equals(rejected.get("error")),"denied sync must not select the legacy route");
            }
        }finally{server.stop(0);}
    }

    private static void run(Path root)throws Exception{
        var clock=new TestClock();
        var first=new AccountDevices.Device(uuid(),"Desk A",A,47989,"1".repeat(64),clock.now);
        var last=new AccountDevices.Device(uuid(),"Desk B",B,47989,"2".repeat(64),clock.now);
        var port=new java.util.concurrent.atomic.AtomicInteger();
        var loopback=new InetSocketAddress("127.0.0.1",0);
        try(var a=UserAccount.fromPassword("browser-fixture","fixture-secret".toCharArray());
            var b=UserAccount.fromPassword("browser-fixture","fixture-secret".toCharArray())){
            var one=new AccountDevices(Files.createDirectory(root.resolve("left")),a.scope(),first.id(),SunshineTestFixture.IDENTITY_STORE);
            var two=new AccountDevices(Files.createDirectory(root.resolve("right")),b.scope(),last.id(),SunshineTestFixture.IDENTITY_STORE);
            try(var left=new AccountPeers(a,one,first,clock,loopback,
                        address->new InetSocketAddress("127.0.0.1",port.get()),ip->B);
                var right=new AccountPeers(b,two,last,clock,loopback,
                        address->new InetSocketAddress("127.0.0.1",left.listeningPort()),ip->A);
                var send=new FileTransfers(root.resolve("a-inbox"),a.scope(),()->left,null);
                var receive=new FileTransfers(root.resolve("b-inbox"),b.scope(),()->right,null)){
                left.attach(send);right.attach(receive);
                port.set(right.listeningPort());
                // Cold start with no device records and no manual add. Only one side needs a
                // snapshot. The signed response must lead to a return sync for the other side.
                var snapshot=TailscaleStatus.parseSnapshot(Json.stringify(Map.of("BackendState","Running",
                        "TailscaleIPs",List.of(A),"Peer",Map.of("peer",Map.of("Online",true,
                        "TailscaleIPs",List.of(B,"fd7a::2"))))),A);
                left.discover(snapshot.peers());
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                while(System.nanoTime()<deadline && (left.syncing()||right.syncing()||
                        !left.fileChallenges().containsKey(last.id())||!right.fileChallenges().containsKey(first.id())))
                    Thread.sleep(15);
                check(one.authenticated(last.id(),B,clock.now)&&two.authenticated(first.id(),A,clock.now),
                        "one startup snapshot authenticates both peers without a manual address");
                check(left.fileChallenges().containsKey(last.id())&&right.fileChallenges().containsKey(first.id()),
                        "both devices learn a service challenge on the first sync");
                var ui=new Workbench(send,last.id(),B);
                var other=new Workbench(receive,first.id(),A);
                Path dir=Files.createDirectory(root.resolve("browse"));
                Path document=Files.writeString(dir.resolve("普通文件.txt"),"synthetic hello");
                ui.blocked(dir.toString());
                var signing=FileIdentityFixture.create(root);
                String CLIENT=signing.fingerprint();
                left.controlClient(CLIENT);
                right.pairedSenders(List.of());
                var challenge=left.fileChallenges().get(last.id());
                check(challenge!=null && challenge.matches("[a-f0-9]{64}"),"challenge is bound to the signed service");
                var pending=ui.page("remote",TransferPaths.RESUME,0);
                check(Boolean.TRUE.equals(pending.get("retryRead")) && !pending.containsKey("pairRequired") &&
                        List.of().equals(pending.get("entries")),"a missing local signature triggers one read refresh only");
                try{
                    left.fileProof(last.id(),signing.sign("0".repeat(64)));
                    throw new AssertionError("signature for other destination was accepted");
                }catch(IOException refused){checks++;}
                var proof=signing.sign(challenge);
                left.fileProof(last.id(),proof);
                var nextInstance=new FileControlProof();
                try{
                    nextInstance.check(first,CLIENT,proof);
                    throw new AssertionError("an old service proof was reused");
                }catch(IOException refused){checks++;}
                nextInstance.check(first,CLIENT,signing.sign(nextInstance.challenge(first)));
                try{
                    nextInstance.check(last,CLIENT,signing.sign(nextInstance.challenge(first)));
                    throw new AssertionError("a proof from another source was reused");
                }catch(IOException refused){checks++;}
                check(Boolean.TRUE.equals(ui.page("remote",dir.toString(),0).get("pairRequired")),
                        "first verified Windows browse may open a control pairing without streaming");
                // A file request can beat the background host announcement. The
                // signed directory read must update that peer and try once more.
                var startup=new AccountDevices.Device(first.id(),first.name(),A,first.port(),
                        first.certificate(),clock.now,false,0,false,true);
                check(two.direct(startup,clock.now),"receiver previously saw only the file service");
                check(Boolean.TRUE.equals(ui.page("remote","",0).get("pairRequired"))&&two.byAddress(A).host(),
                        "first browse overtaking host startup synchronizes before pairing");
                right.pairedSenders(List.of(paired(first.certificate(),true),paired(CLIENT,false)));
                check(two.direct(startup,clock.now),"disabled sender retains the older advertisement");
                var denied=ui.page("remote",dir.toString(),0);
                check(AccountPeers.PAIR_MESSAGE.equals(denied.get("error"))&&List.of().equals(denied.get("entries"))&&
                        !denied.containsKey("pairRequired"),
                        "a known device and enabled host cert are not a client pairing");
                check(!two.byAddress(A).host(),"a denied sender never triggers automatic identity renewal");
                check(two.direct(first,clock.now),"normal application heartbeat updates the sender");
                var simple=Files.writeString(root.resolve("ordinary.txt"),"compatible");
                check("".equals(ui.action("send","",simple).get("error")),"legacy default inbox delivery");
                other.await("ordinary.txt","completed");
                check(Files.mismatch(simple,root.resolve("b-inbox/ordinary.txt"))==-1,"default path unaffected");
                right.pairedSenders(List.of(paired(CLIENT,true)));
                check("ok".equals(left.file(B,last.id(),Map.of("op","copy","id",UUID.randomUUID().toString()),new byte[0]).get("status")),
                        "paired file copy accepts the same proof as desktop browsing without an extra dialog");
                var own=ui.page("local",dir.toString(),0);
                check("".equals(own.get("error"))&&dir.getParent().toString().equals(own.get("parent")),"local pane");
                var roots=ui.page("remote","",0);
                check("".equals(roots.get("path"))&&"".equals(roots.get("parent"))&&"".equals(roots.get("error")),
                        "root means fixed-volume list");
                check(roots.get("entries") instanceof List<?> drives&&!drives.isEmpty()&&drives.stream().allMatch(item->
                        item instanceof Map<?,?> d&&Boolean.TRUE.equals(d.get("directory"))&&Long.valueOf(0).equals(d.get("size"))),
                        "root contains drives and no individual files");
                check("".equals(ui.page("remote",dir.toString(),0).get("error")),"remote explicit folder");
                ui.blocked(dir.resolve("missing").toString());
                check(dir.toString().equals(ui.page("remote",TransferPaths.RESUME,0).get("path")),
                        "failed navigation cannot replace the remembered remote directory");
                check(dir.toString().equals(ui.page("local",TransferPaths.RESUME,0).get("path")),
                        "reopening restores the local directory");
                safety(ui,dir,document);
                paging(ui,root);
                transfer(ui,other,root,dir,document);
                var secondSigning=FileIdentityFixture.create(root);
                right.controlClient(secondSigning.fingerprint());
                right.fileProof(first.id(),secondSigning.sign(right.fileChallenges().get(first.id())));
                other.blocked(dir.toString()); // Receiving the first transfer did not grant reverse access.
                left.pairedSenders(List.of(paired(secondSigning.fingerprint(),true)));
                bothDirections(ui,other,root);
                left.controlClient(OTHER);
                ui.blocked(dir.toString());
                left.controlClient(CLIENT);
                clock.now+=16_000;
                ui.blocked(dir.toString());
                right.pairedSenders(List.of(paired(CLIENT,true)));
                check("".equals(ui.page("remote",dir.toString(),0).get("error")),"fresh pairing restores browsing");
                right.pairedSenders(List.of());
                var revoked=ui.page("remote",dir.toString(),0);
                check(!revoked.containsKey("retryRead")&&!revoked.containsKey("pairRequired")&&!revoked.get("error").equals(""),
                        "revocation must never trigger automatic re-pairing");
                right.pairedSenders(List.of(paired(CLIENT,true)));
                // Simulate a desktop that restarted between two clicks while the
                // controller still holds a previously valid signed session.
                var newRecords=new AccountDevices(Files.createDirectory(root.resolve("rotated")),b.scope(),
                        last.id(),SunshineTestFixture.IDENTITY_STORE);
                check(newRecords.direct(first,clock.now),"replacement receiver remembers this endpoint");
                try(var replacement=new AccountPeers(b,newRecords,last,clock,loopback,
                            address->new InetSocketAddress("127.0.0.1",left.listeningPort()),ip->A);
                    var receiver=new FileTransfers(root.resolve("rotated-inbox"),b.scope(),()->replacement,null)){
                    replacement.attach(receiver);
                    replacement.pairedSenders(List.of(paired(CLIENT,true)));
                    port.set(replacement.listeningPort());
                    var refresh=ui.page("remote",dir.toString(),0);
                    check(Boolean.TRUE.equals(refresh.get("retryRead")) && !refresh.containsKey("pairRequired") &&
                            List.of().equals(refresh.get("entries")),"a restarted service refreshes the read without pairing");
                    var renewed=left.fileChallenges().get(last.id());
                    check(!challenge.equals(renewed),"fresh signed service challenge returned");
                    left.fileProof(last.id(),signing.sign(renewed));
                    check("".equals(ui.page("remote",dir.toString(),0).get("error")),"renewed session opens the requested folder");
                }finally{port.set(right.listeningPort());}
                two.forget(first.id());
                ui.blocked(dir.toString());
                check(!"".equals(ui.action("pull","",document).get("error")),"removed device cannot request files");
                restoreAndBrowse(root,clock,b,last,first,left,secondSigning);
            }
            tabletClaims(root,clock,a,first);
        }
    }

    private static void restoreAndBrowse(Path root,TestClock clock,UserAccount account,
                                         AccountDevices.Device self,AccountDevices.Device target,
                                         AccountPeers desktop,FileIdentityFixture signing)throws Exception{
        // Reopen the persisted deletion with an empty, per-service challenge cache.
        var records=new AccountDevices(root.resolve("right"),account.scope(),self.id(),SunshineTestFixture.IDENTITY_STORE);
        try(var restarted=new AccountPeers(account,records,self,clock,new InetSocketAddress("127.0.0.1",0),
                    address->new InetSocketAddress("127.0.0.1",desktop.listeningPort()),ip->A);
            var files=new FileTransfers(root.resolve("restored-inbox"),account.scope(),()->restarted,null)){
            restarted.attach(files);
            restarted.controlClient(signing.fingerprint());
            check(records.byAddress(A)==null&&restarted.fileChallenges().isEmpty(),"restart retains the deletion only");
            try{
                restarted.preparePair(A,signing.fingerprint(),"1234");
                throw new AssertionError("a pairing reply restored a removed device");
            }catch(IOException expected){checks++;}
            check(records.byAddress(A)==null&&restarted.fileChallenges().isEmpty(),"pairing cannot restore a removed device");
            restarted.add(A);
            var challenge=restarted.fileChallenges().get(target.id());
            check(records.authenticated(target.id(),A,clock.now)&&challenge!=null,
                    "explicit re-add learns the challenge in the same signed exchange");
            restarted.fileProof(target.id(),signing.sign(challenge));
            desktop.pairedSenders(List.of(paired(signing.fingerprint(),true)));
            check("".equals(new Workbench(files,target.id(),A).page("remote","",0).get("error")),
                    "first signed browse works immediately after restoring a device");
        }
    }

    private static void tabletClaims(Path root,TestClock clock,UserAccount account,AccountDevices.Device self)throws Exception{
        String cert="7".repeat(64);
        var hash=java.nio.ByteBuffer.wrap(account.sign("ipad-device-v1",cert.getBytes(StandardCharsets.US_ASCII)));
        String id=new UUID(hash.getLong(),hash.getLong()).toString();
        // A signed reply with an iPad-derived identity cannot advertise a desktop listener.
        var claimed=new AccountDevices.Device(id,"Tablet fixture",B,47989,cert,clock.now);
        var registry=new AccountDevices(Files.createDirectory(root.resolve("claimant")),account.scope(),id,SunshineTestFixture.IDENTITY_STORE);
        var local=new AccountDevices(Files.createDirectory(root.resolve("observer")),account.scope(),self.id(),SunshineTestFixture.IDENTITY_STORE);
        var loopback=new InetSocketAddress("127.0.0.1",0);
        try(var claimant=new AccountPeers(account,registry,claimed,clock,loopback,
                    address->{throw new IllegalStateException("no reverse route in this fixture");},ip->A);
            var sender=new FileTransfers(root.resolve("claimant-inbox"),account.scope(),()->claimant,null);
            var observer=new AccountPeers(account,local,self,clock,loopback,
                    address->new InetSocketAddress("127.0.0.1",claimant.listeningPort()),ip->B)){
            claimant.attach(sender);
            claimant.pairedSenders(List.of(paired(OTHER,true)));
            observer.pairedSenders(List.of(paired(cert,true)));
            for(int attempt=0;attempt<2;attempt++){
                if(attempt!=0)local.forget(id);
                observer.add(B);
                var device=local.byAddress(B);
                check(device!=null&&id.equals(device.id())&&!device.files()&&!device.host(),
                        "manual add and re-add preserve normalized tablet capabilities");
                var row=observer.view().get(0);
                check(observer.fileChallenges().isEmpty()&&!row.containsKey("fileInbox")&&!row.containsKey("tabletFiles"),
                        "conflicting tablet claims never unlock a challenge or a receiving route");
                try{
                    observer.preparePair(B,OTHER,"5678");
                    throw new AssertionError("a tablet reply authorized a desktop connection");
                }catch(IOException expected){checks++;}
                check(!local.byAddress(B).host()&&!local.byAddress(B).files()&&observer.fileChallenges().isEmpty(),
                        "pair results cannot elevate a tablet either");
            }
        }
    }

    private static void safety(Workbench ui,Path dir,Path document)throws Exception{
        for(String name:List.of("Windows","AppData",".ssh","ProgramData",".JavaRemote-partials")){
            ui.blocked(Files.createDirectory(dir.resolve(name)).toString());
        }
        for(String name:List.of("private.pem","id_ed25519","fixture.dpapi","wallet.dat")){
            Path sensitive=Files.writeString(dir.resolve(name),"synthetic");
            check(!"".equals(ui.action("pull","",sensitive).get("error")),"direct pulls cannot bypass the browser policy");
        }
        for(String path:List.of("..","\\\\server\\share","\\\\?\\C:\\Windows","\\\\.\\PhysicalDrive0",
                dir.resolve("..").toString(),document+":stream",dir.resolve("PROGRA~1").toString()))ui.blocked(path);
        var links=Files.createDirectory(dir.resolve("links"));
        Files.createLink(links.resolve("second-link.txt"),Files.writeString(links.resolve("first-link.txt"),"synthetic"));
        check(List.of().equals(ui.page("remote",links.toString(),0).get("entries")),"hard links not exposed");
        try{
            var symbolic=Files.createSymbolicLink(dir.resolve("symbolic"),links);
            ui.blocked(symbolic.toString());
            ui.blocked(symbolic.resolve("subdir").toString());
        }catch(java.nio.file.FileSystemException|UnsupportedOperationException denied){
            System.out.println("SKIP symbolic link creation unavailable");
        }
        var shown=ui.page("remote",dir.toString(),0);
        check(shown.get("entries") instanceof List<?> rows&&rows.size()==2,"only ordinary entries are visible");
        var fake=new java.util.LinkedHashMap<>(shown);
        fake.put("entries",List.of(Map.of("name","ordinary.txt","path",dir.getParent().resolve("ordinary.txt").toString(),
                "directory",false,"size",1L)));
        try{
            TransferPaths.received(dir.toString(),0,fake);
            throw new AssertionError("a page returned an entry outside its parent");
        }catch(IOException expected){checks++;}
    }

    private static void paging(Workbench ui,Path root)throws Exception{
        var folder=Files.createDirectory(root.resolve("pages"));
        int expected=159;
        for(int i=0;i<expected;i++)Files.createFile(folder.resolve(i+"-页".repeat(60)));
        var names=new HashSet<String>();
        boolean more;
        int pages=0;
        do{
            var reply=ui.page("remote",folder.toString(),names.size());
            check("".equals(reply.get("error"))&&Json.stringify(reply).getBytes(StandardCharsets.UTF_8).length<=60*1024,
                    "paged UTF-8 reply fits the signed envelope");
            var entries=(List<?>)reply.get("entries");
            if(entries.isEmpty()||entries.size()>100)throw new AssertionError("invalid page length");
            for(var entry:entries){
                var item=(Map<?,?>)entry;
                if(!names.add((String)item.get("name")))throw new AssertionError("duplicate page entry");
            }
            more=Boolean.TRUE.equals(reply.get("more"));
            pages++;
        }while(more&&pages<10);
        check(!more&&pages>=2&&names.size()==expected,"all pages, no duplicates or omissions");
    }

    private static void transfer(Workbench ui,Workbench other,Path root,Path dir,Path document)throws Exception{
        Path local=Files.createDirectory(root.resolve("local-target"));
        Path remote=Files.createDirectory(root.resolve("remote-target"));
        var data=Files.writeString(root.resolve("Desktop example.txt"),"test content");
        var existing=Files.writeString(remote.resolve(data.getFileName()),"keep existing");
        check("".equals(ui.action("send",remote.toString(),data).get("error")),"explicit destination enqueued");
        var delivered=other.await(data.getFileName().toString(),"completed");
        check(Files.mismatch(data,Path.of(delivered.get("path").toString()))==-1&&"keep existing".equals(Files.readString(existing)),
                "the destination and collision suffix preserve both files");
        check(Path.of(delivered.get("path").toString()).getParent().equals(remote),"explicit destination used exactly");
        var subtree=Files.createDirectory(root.resolve("tree"));
        var nested=Files.writeString(Files.createDirectory(subtree.resolve("child")).resolve("nested.txt"),"nonempty");
        check("".equals(ui.action("pull",local.toString(),document,subtree).get("error")),"pull file and folder");
        ui.await(document.getFileName().toString(),"completed");
        ui.await("tree","completed");
        check(Files.mismatch(document,local.resolve(document.getFileName()))==-1&&
                Files.mismatch(nested,local.resolve("tree/child/nested.txt"))==-1,"pull routes pinned to the local selection");
        check(!Json.stringify(other.jobs()).contains(local.toString()),"pull did not expose the requester's folder");
        Path preferred=Files.createDirectory(root.resolve("preferred"));
        ui.files.command(Map.of("action","chooseInbox","path",preferred.toString()));
        var fallback=Files.writeString(dir.resolve("default.txt"),"preferred");
        check("".equals(ui.action("pull","",fallback).get("error")),"pull to current inbox");
        ui.await("default.txt","completed");
        check(Files.mismatch(fallback,preferred.resolve("default.txt"))==-1,"current inbox honored");
        Path denied=Files.writeString(root.resolve("deny.txt"),"test");
        ui.action("send",dir.resolve("AppData").toString(),denied);
        ui.await("deny.txt","failed");
        check(Files.notExists(dir.resolve("AppData/deny.txt"))&&Files.notExists(root.resolve("b-inbox/deny.txt")),
                "forbidden destinations never fall back");
        var sensitive=Files.createDirectory(root.resolve("restricted-tree"));
        Files.writeString(sensitive.resolve("key.pem"),"synthetic");
        ui.action("pull",local.toString(),sensitive);
        other.await("restricted-tree","failed");
        check(Files.notExists(local.resolve("restricted-tree")),"a folder cannot carry hidden key files");
        var masked=Files.writeString(root.resolve("masked.txt"),"-----BEGIN "+"PRIVATE KEY-----\nfixture");
        ui.action("pull",local.toString(),masked);
        other.await("masked.txt","failed");
        check(Files.notExists(local.resolve("masked.txt")),"a private key marker prevents delivery");
    }

    private static void bothDirections(Workbench first,Workbench second,Path root)throws Exception{
        Path a=Files.createDirectory(root.resolve("first-device"));
        Path b=Files.createDirectory(root.resolve("second-device"));
        Path firstFile=Files.writeString(a.resolve("from-first.txt"),"first side".repeat(40000));
        Path secondFile=Files.writeString(b.resolve("from-second.txt"),"second side".repeat(40000));
        var aView=first.page("local",a.toString(),0);
        var bView=second.page("local",b.toString(),0);
        var aRemote=second.page("remote",a.toString(),0);
        var bRemote=first.page("remote",b.toString(),0);
        check("".equals(aRemote.get("error"))&&aView.get("entries").equals(aRemote.get("entries"))&&
                a.toString().equals(aRemote.get("path")),"second device can see the first device's local pane");
        check("".equals(bRemote.get("error"))&&bView.get("entries").equals(bRemote.get("entries"))&&
                b.toString().equals(bRemote.get("path")),"first device can see the second device's local pane");
        check("".equals(second.action("send",a.toString(),secondFile).get("error")),
                "second device sends to the selected directory on the first device");
        check("".equals(first.action("send",b.toString(),firstFile).get("error")),
                "first device sends to the selected directory on the second device");
        first.await("from-second.txt","completed");
        second.await("from-first.txt","completed");
        check(Files.mismatch(a.resolve(secondFile.getFileName()),secondFile)==-1&&
                Files.mismatch(b.resolve(firstFile.getFileName()),firstFile)==-1,
                "bidirectional direct sends preserve both destinations and file contents");
        var pulled=Files.writeString(a.resolve("second-pulls.txt"),"reverse pull");
        check("".equals(second.action("pull",b.toString(),pulled).get("error")),"second device initiates a pull");
        second.await("second-pulls.txt","completed");
        check(Files.mismatch(pulled,b.resolve(pulled.getFileName()))==-1,"second device received the requested file");
    }

    private static void parallelPanes()throws Exception{
        try(var browser=new TransferBrowser()){
            var delayed=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var original=Map.<String,Object>of("side","local","serial","older","path","","offset",0);
            var fresh=Map.<String,Object>of("side","local","serial","latest","path","","offset",0);
            var page=Map.<String,Object>of("path","","parent","","entries",List.of(),"more",false,"offset",0);
            browser.browse(original,ignored->{
                delayed.countDown();
                try{release.await(5,TimeUnit.SECONDS);}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();}
                return page;
            });
            check(delayed.await(2,TimeUnit.SECONDS),"first directory is scanning in the background");
            browser.browse(fresh,ignored->page);
            var reply=new java.util.LinkedHashMap<String,Object>();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            do{Thread.sleep(10);browser.drain(reply,"");}while(!reply.containsKey("browser")&&System.nanoTime()<deadline);
            release.countDown();
            check(reply.get("browser") instanceof Map<?,?> result&&"latest".equals(result.get("serial")),
                    "a slow scan cannot replace a newer visible page");
        }
    }
}
