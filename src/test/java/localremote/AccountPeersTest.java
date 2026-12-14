package localremote;
import java.nio.file.Path;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

public final class AccountPeersTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        long now=System.currentTimeMillis();var clock=Clock.fixed(Instant.ofEpochMilli(now),ZoneOffset.UTC);
        try(var a=UserAccount.fromPassword("fixture-account","fixture-passphrase".toCharArray());
            var b=UserAccount.fromPassword("fixture-account","fixture-passphrase".toCharArray());
            var foreign=UserAccount.fromPassword("fixture-account","wrong-passphrase".toCharArray())){
            var client=new AccountPeerProtocol(a,clock);var server=new AccountPeerProtocol(b,clock);
            String target="100.64.2.2";byte[] payload="synthetic device sync".getBytes(StandardCharsets.UTF_8);
            var request=client.request(target,"sync",payload);
            check(server.accept(target,"sync",a.id(),request),"same credentials authenticate");
            check(!server.accept(target,"sync",a.id(),request),"replay is rejected");
            check(!new AccountPeerProtocol(foreign,clock).accept(target,"sync",a.id(),request),"wrong password rejected");
            var fresh=client.request(target,"sync",payload);
            check(!server.accept("100.64.2.3","sync",a.id(),fresh),"proof bound to intended target IP");
            check(!server.accept(target,"pair",a.id(),fresh),"sync proof cannot authorize pairing");
            check(!server.accept(target,"sync",foreign.scope(),fresh),"foreign account identifier rejected");
            var tampered=new AccountPeerProtocol.Request(fresh.nonce(),fresh.timestamp(),fresh.proof(),new byte[]{1});
            check(!server.accept(target,"sync",a.id(),tampered),"payload tampering rejected");
            String proof=server.responseProof(target,"sync",fresh,payload);
            check(client.verifiesResponse(target,"sync",fresh,payload,proof),"server must prove same credentials");
            check(!client.verifiesResponse(target,"sync",request,payload,proof),"response bound to originating nonce");
            check(!client.verifiesResponse(target,"sync",fresh,new byte[]{2},proof),"response tampering rejected");
            var later=new AccountPeerProtocol(b,Clock.fixed(Instant.ofEpochMilli(now+31_000),ZoneOffset.UTC));
            check(!later.accept(target,"sync",a.id(),fresh),"expired signed request rejected");
            check(later.needsClockCorrection(target,"sync",a.id(),fresh),"authenticated skew receives correction");
            String corrected=Long.toString(now+31_000);
            String correction=later.clockProof(target,"sync",fresh,corrected);
            check(client.verifiesClock(target,"sync",fresh,corrected,correction),"clock correction authenticated");
            check(!client.verifiesClock(target,"sync",request,corrected,correction),"clock correction bound to request");
            check(!client.verifiesClock(target,"sync",fresh,Long.toString(now),correction),"tampered clock rejected");
            check(!new AccountPeerProtocol(foreign,Clock.offset(clock,java.time.Duration.ofDays(2))).needsClockCorrection(target,"sync",a.id(),fresh),"wrong password cannot request clock correction");
            check(!server.accept(target,"sync",a.id(),new AccountPeerProtocol.Request(null,null,null,payload)),"malformed auth rejected");
            var root=Files.createTempDirectory("jrc-account-devices-fixture-");
            var first=new AccountDevices(root,a.scope(),"11111111-1111-4111-8111-111111111111",SunshineTestFixture.IDENTITY_STORE);
            var second=new AccountDevices(root.resolve("second"),b.scope(),"22222222-2222-4222-8222-222222222222",SunshineTestFixture.IDENTITY_STORE);
            Files.createDirectories(root.resolve("second"));
            var device=new AccountDevices.Device("33333333-3333-4333-8333-333333333333","Fixture 三号",target,47989,"1".repeat(64),now);
            var wire=Json.parse(Json.stringify(List.of(device.json())));
            first.merge(wire,now);
            check(first.view(now).size()==1&&!Boolean.TRUE.equals(first.view(now).get(0).get("online")),"gossip shares offline list without inventing liveness");
            first.direct(device,now);check(Boolean.TRUE.equals(first.view(now).get(0).get("online")),"direct authentication establishes online status");
            check(!Boolean.TRUE.equals(first.view(now+26_000).get(0).get("online")),"online status expires without refresh");
            second.merge(Json.parse(Json.stringify(first.gossip())),now);check(second.view(now).size()==1,"third device receives shared list");
            first.forget(device.id());first.direct(device,now+1000);check(first.view(now+1000).isEmpty(),"background discovery does not undo removal");
            second.merge(Json.parse(Json.stringify(first.gossip())),now+1000);check(second.view(now+1000).isEmpty(),"removal syncs between account devices");
            first.direct(device,now+1000,true);
            second.merge(Json.parse(Json.stringify(first.gossip())),now+1000);check(second.view(now+1000).size()==1,"explicit re-add survives stale removal gossip");
            first.save();var restored=new AccountDevices(root,a.scope(),"11111111-1111-4111-8111-111111111111",SunshineTestFixture.IDENTITY_STORE);
            check(restored.view(now+1000).size()==1&&!Boolean.TRUE.equals(restored.view(now+1000).get(0).get("online")),"restart preserves list and resets online assertions");
            var wrong=new AccountDevices(root,foreign.scope(),"11111111-1111-4111-8111-111111111111",SunshineTestFixture.IDENTITY_STORE);
            check(wrong.view(now).isEmpty(),"different password isolates cached list");
            boolean invalid=false;try{first.merge(List.of(Map.of("address","127.0.0.1")),now);}catch(java.io.IOException expected){invalid=true;}
            check(invalid&&first.view(now).size()==1,"invalid gossip cannot partially mutate registry");
            check(TailscaleStatus.parsePeers("{\"BackendState\":\"Running\",\"Peer\":{\"a\":{\"Online\":true,\"TailscaleIPs\":[\"100.64.2.2\",\"fd7a::2\"]},\"b\":{\"Online\":false,\"TailscaleIPs\":[\"100.64.2.3\"]}}}").equals(List.of(target)),"peer discovery selects online tailnet IPv4 only");
        }
        checkDeviceStates();
        checkHttpPeers();
        System.out.println("PASS "+checks+" account peer authentication, replay/target binding, list sharing, offline persistence and deletion checks (synthetic only)");
    }
    private static void checkHttpPeers()throws Exception{
        var root=Files.createTempDirectory("jrc-account-http-fixture-");
        var ports=new java.util.concurrent.ConcurrentHashMap<String,Integer>();
        var routes=(java.util.function.Function<String,java.net.InetSocketAddress>)(address->new java.net.InetSocketAddress("127.0.0.1",ports.get(address)));
        long now=System.currentTimeMillis();
        var fast=Clock.fixed(Instant.ofEpochMilli(now+172_800_000),ZoneOffset.UTC);
        var slow=Clock.fixed(Instant.ofEpochMilli(now-172_800_000),ZoneOffset.UTC);
        String left="100.64.2.11",right="100.64.2.12",bad="100.64.2.13";
        try(var a=UserAccount.fromPassword("http-fixture-account","synthetic-secret".toCharArray());
            var b=UserAccount.fromPassword("http-fixture-account","synthetic-secret".toCharArray());
            var foreign=UserAccount.fromPassword("http-fixture-account","wrong-secret".toCharArray())){
            var leftId="11111111-1111-4111-8111-111111111111";
            var rightId="22222222-2222-4222-8222-222222222222";
            var badId="33333333-3333-4333-8333-333333333333";
            var leftDir=Files.createDirectories(root.resolve("left"));
            var rightDir=Files.createDirectories(root.resolve("right"));
            var badDir=Files.createDirectories(root.resolve("wrong"));
            var leftDevices=new AccountDevices(leftDir,a.scope(),leftId,SunshineTestFixture.IDENTITY_STORE);
            var rightDevices=new AccountDevices(rightDir,b.scope(),rightId,SunshineTestFixture.IDENTITY_STORE);
            var badDevices=new AccountDevices(badDir,foreign.scope(),badId,SunshineTestFixture.IDENTITY_STORE);
            try(var first=new AccountPeers(a,leftDevices,new AccountDevices.Device(leftId,"Fixture left",left,47989,"1".repeat(64),fast.millis()),fast,new java.net.InetSocketAddress("127.0.0.1",0),routes,source->right);
                var second=new AccountPeers(b,rightDevices,new AccountDevices.Device(rightId,"Fixture right",right,47989,"2".repeat(64),slow.millis()),slow,new java.net.InetSocketAddress("127.0.0.1",0),routes,source->left);
                var wrong=new AccountPeers(foreign,badDevices,new AccountDevices.Device(badId,"Fixture wrong",bad,47989,"3".repeat(64),now),Clock.systemUTC(),new java.net.InetSocketAddress("127.0.0.1",0),routes,source->left)){
                ports.put(left,first.listeningPort());ports.put(right,second.listeningPort());ports.put(bad,wrong.listeningPort());
                // A saved device should re-authenticate even if enumerating the tailnet stalls.
                var saved=new AccountDevices.Device(rightId,"Fixture right",right,47989,"2".repeat(64),now);
                leftDevices.merge(Json.parse(Json.stringify(List.of(saved.json()))),fast.millis());
                check(Boolean.FALSE.equals(first.view().get(0).get("online")),"cached device is not trusted");
                var release=new java.util.concurrent.CountDownLatch(1);
                try {
                    first.discover(()->{
                        try{release.await(6,java.util.concurrent.TimeUnit.SECONDS);}
                        catch(InterruptedException done){Thread.currentThread().interrupt();}
                        return List.of(right);
                    });
                    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                    while(!Boolean.TRUE.equals(first.view().get(0).get("online"))&&System.nanoTime()<deadline)Thread.sleep(20);
                    check(Boolean.TRUE.equals(first.view().get(0).get("online")),"known peers do not wait for Tailscale enumeration");
                } finally { release.countDown(); }
                first.refreshDiscovery();
                var captured=new java.util.concurrent.LinkedBlockingQueue<String>();
                var otherApp=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),1);
                String unrelated="100.64.2.14";
                otherApp.createContext("/",exchange->{
                    try(exchange){
                        captured.add(exchange.getRequestURI().getPath()+" "+new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
                        exchange.sendResponseHeaders(403,-1);
                    }
                });
                otherApp.start();
                try{
                    ports.put(unrelated,otherApp.getAddress().getPort());
                    first.discover(List.of(left,unrelated,bad,right,unrelated));
                    check("/v1/hello {}".equals(captured.poll(4,java.util.concurrent.TimeUnit.SECONDS)),
                            "automatic contact reveals no machine name, list or paths to unrelated apps");
                    long until=System.nanoTime()+4_000_000_000L;
                    while(first.syncing() && System.nanoTime()<until)Thread.sleep(10);
                    check(!first.syncing()&&captured.isEmpty()&&first.view().size()==1,
                            "snapshot ignores self, duplicate and foreign candidates");
                    check(first.fileChallenges().get(rightId)!=null,"boot sync provides the verified file challenge");
                }finally{otherApp.stop(0);}
                first.add(right);
                check(first.view().size()==1&&Boolean.TRUE.equals(first.view().get(0).get("online")),"HTTP peer online with four-day clock difference");
                second.add(left);
                check(second.view().size()==1&&Boolean.TRUE.equals(second.view().get(0).get("online")),"HTTP reverse sync works with clock difference");
                checkSignedUpdate(leftDir.toRealPath(),rightDir.toRealPath(),first,second,right);
                var device=first.preparePair(right,"4".repeat(64),"1234");
                check(device.address().equals(right)&&device.certificate().equals("2".repeat(64)),"HTTP pair returns authenticated target certificate");
                var pending=second.pending();
                check(pending.size()==1&&pending.get(0).address().equals(left)&&pending.get(0).certificate().equals("4".repeat(64)),"HTTP pair intent bound to source and client certificate");
                check(second.consumed(pending.get(0))&&!second.consumed(pending.get(0)),"HTTP pair intent consumed once");
                boolean rejected=false;
                try{first.add(bad);}catch(java.io.IOException expected){rejected=expected.getMessage().contains("账号验证未通过");}
                check(rejected&&first.view().size()==1&&wrong.view().isEmpty(),"HTTP wrong password is rejected with actionable error and no list mutation");
                String third="44444444-4444-4444-8444-444444444444";
                leftDevices.direct(new AccountDevices.Device(third,"Fixture third","100.64.2.14",47989,"5".repeat(64),fast.millis()),fast.millis());
                second.add(left);check(second.view().size()==2,"HTTP shares future-clock gossip without asserting third device online");
                leftDevices.forget(third);second.add(left);
                check(second.view().size()==1,"HTTP deletion gossip shared despite clock differences");
                var viewer=new AccountDevices.Device(leftId,"Fixture controller",left,47989,"1".repeat(64),now,false,0,false,false);
                try(var outgoing=new AccountPeers(a,leftDevices,viewer,fast,null,routes,source->right)){
                    check(!outgoing.receiving() && outgoing.listeningPort()==0,"outgoing path binds no listener");
                    outgoing.add(right);
                    check(rightDevices.authenticated(leftId,left,slow.millis()) && !rightDevices.byAddress(left).host(),
                            "signed peer sync succeeds while local receiving is unavailable");
                    var remote=outgoing.preparePair(right,"6".repeat(64),"2345");
                    check(remote.host() && remote.id().equals(rightId),"pairing can start without local hosting");
                    var waiting=second.pending().get(0);
                    rightDevices.forget(leftId);
                    check(!second.consumed(waiting),"removal invalidates a pending pairing intent");
                    second.advertise(47989,null);
                    boolean unavailable=false;
                    try{outgoing.preparePair(right,"6".repeat(64),"2345");}catch(java.io.IOException expected){unavailable=true;}
                    check(unavailable && second.pending().isEmpty(),"unready host refuses new pairing intents");
                }
            }
        }
    }
    private static void checkDeviceStates() throws Exception {
        var dir=Files.createTempDirectory("jrc-device-state-");
        String self=java.util.UUID.randomUUID().toString(), first=java.util.UUID.randomUUID().toString();
        long now=System.currentTimeMillis();
        var list=new AccountDevices(dir,"fixture",self,SunshineTestFixture.IDENTITY_STORE);
        String addr="100.64.50.1";
        var viewer=new AccountDevices.Device(first,"iPad",addr,47989,"a".repeat(64),now,false,0,false,false);
        var old=new java.util.LinkedHashMap<>(viewer.json());
        old.remove("host"); old.remove("files");
        var legacy=AccountDevices.parse(Json.parse(Json.stringify(old)),now);
        check(!legacy.host() && !legacy.files(),"legacy iPad never advertises a guessed desktop");
        check(list.direct(viewer,now)&&list.authenticated(first,addr,now),"controller-only peer has presence");
        try {list.transferPeer(addr,first,now);throw new AssertionError("controller-only file target");}
        catch(java.io.IOException expected){check(true,"no files for viewer");}
        var pc=new AccountDevices.Device(first,"Windows",addr,47989,"b".repeat(64),now+1);
        list.merge(Json.parse(Json.stringify(List.of(pc.json()))),now+1);
        check(!list.authenticated(first,addr,now+1),"a new certificate or capability needs fresh proof");
        list.direct(pc,now+2);
        var moved=new AccountDevices.Device(first,pc.name(),"100.64.50.2",47989,pc.certificate(),now+3);
        list.merge(Json.parse(Json.stringify(List.of(moved.json()))),now+3);
        check(!list.authenticated(first,moved.address(),now+3),"address changes cannot inherit presence");
        list.direct(pc,now+4);
        check(!list.authenticated(first,addr,now+3),"clock rollback expires a presence assertion");
        list.forget(first);
        check(list.byAddress(addr)==null && list.addresses().isEmpty(),"tombstone is not a target");
        var replacement=new AccountDevices.Device(java.util.UUID.randomUUID().toString(),"New",addr,47989,"c".repeat(64),now);
        check(list.direct(replacement,now+5,true)&&list.view(now+5).size()==1 &&
                list.byAddress(addr).id().equals(replacement.id()),"restore only the verified ID");
        var removals=new java.util.ArrayList<Map<String,Object>>();
        for(int n=0;n<96;n++) removals.add(new AccountDevices.Device(java.util.UUID.randomUUID().toString(),
                "Removed","100.64.51."+(n+1),47989,"d".repeat(64),now,true,now+n).json());
        list.merge(Json.parse(Json.stringify(removals)),now+6);
        check(list.gossip().size()==96 && list.view(now+6).size()==1,"bounded v1 gossip after deletions");
        for(int n=0;n<95;n++) check(list.direct(new AccountDevices.Device(java.util.UUID.randomUUID().toString(),
                "Fixture","100.64.52."+(n+1),47989,"e".repeat(64),now),now+7),"available slot");
        check(!list.direct(viewer,now+8,true),"a full active list reports failure");
        list.save();
        var restored=new AccountDevices(dir,"fixture",self,SunshineTestFixture.IDENTITY_STORE);
        check(restored.view(now+9).size()==96 && restored.addresses().size()==96,"cache includes all active records");
    }

    static void check(boolean condition,String reason){checks++;if(!condition)throw new AssertionError(reason);}

    private static void checkSignedUpdate(Path local,Path remote,AccountPeers first,AccountPeers second,String address)throws Exception {
        var keys=java.security.KeyPairGenerator.getInstance("RSA");
        keys.initialize(3072);
        var pair=keys.generateKeyPair();
        var old=Files.writeString(local.resolve("portable.test"),"initial");
        var data=new byte[DeviceUpdates.BLOCK*2+9];
        new java.util.Random(42).nextBytes(data);
        var source=Files.write(remote.resolve("published.test"),data);
        var catalog=remote.resolve("windows.json");
        String digest=SunshineManagedProfile.digest(source);
        var meta=new DeviceUpdates.Release("20260101010203",data.length,digest,"");
        var signer=java.security.Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());signer.update(meta.body());
        var entry=new DeviceUpdates.Release(meta.version(),meta.length(),digest,java.util.Base64.getEncoder().encodeToString(signer.sign()));
        Files.writeString(catalog,Json.stringify(entry.json()));
        try(var host=new DeviceUpdates(source,catalog,digest,meta.version(),pair.getPublic());
            var client=new DeviceUpdates(old,local.resolve("absent"),SunshineManagedProfile.digest(old),"20250101010203",pair.getPublic())){
            first.updateChannel(client);second.updateChannel(host);
            client.observe(address,new DeviceUpdates.Release("20270101010203",meta.length(),digest,entry.signature()).json());
            host.observe(address,entry.json());
            check(!client.view().containsKey("digest")&&!host.view().containsKey("digest"),"tampered or equal release rejected");
            host.refresh();
            for(int n=0;n<50&&!client.view().containsKey("digest");n++){first.add(address);Thread.sleep(20);}
            check(digest.equals(client.view().get("digest"))&&Files.readString(old).equals("initial"),"no download on discovery");
            try {client.confirm("0".repeat(64),first::updateBlock);throw new AssertionError("wrong selection");}
            catch(java.io.IOException expected){}
            client.confirm(digest,(peer,hash,offset)->java.util.Base64.getEncoder().encodeToString(
                    new byte[(int)Math.min(DeviceUpdates.BLOCK,data.length-offset)]));
            for(int n=0;n<300&&Boolean.TRUE.equals(client.view().get("busy"));n++)Thread.sleep(20);
            check(Files.readString(old).equals("initial"),"corrupt download preserves original");
            client.confirm(digest,first::updateBlock);
            for(int n=0;n<300&&Boolean.TRUE.equals(client.view().get("busy"));n++)Thread.sleep(20);
            check(Boolean.TRUE.equals(client.view().get("installed"))&&java.util.Arrays.equals(Files.readAllBytes(old),data),
                    "signed, confirmed multi-block update over account loopback");
        } finally {first.updateChannel(null);second.updateChannel(null);}
    }
}
