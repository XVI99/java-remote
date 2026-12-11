package localremote;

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
            first.restore(target);first.direct(device,now+1000);
            second.merge(Json.parse(Json.stringify(first.gossip())),now+1000);check(second.view(now+1000).size()==1,"explicit re-add survives stale removal gossip");
            first.save();var restored=new AccountDevices(root,a.scope(),"11111111-1111-4111-8111-111111111111",SunshineTestFixture.IDENTITY_STORE);
            check(restored.view(now+1000).size()==1&&!Boolean.TRUE.equals(restored.view(now+1000).get(0).get("online")),"restart preserves list and resets online assertions");
            var wrong=new AccountDevices(root,foreign.scope(),"11111111-1111-4111-8111-111111111111",SunshineTestFixture.IDENTITY_STORE);
            check(wrong.view(now).isEmpty(),"different password isolates cached list");
            boolean invalid=false;try{first.merge(List.of(Map.of("address","127.0.0.1")),now);}catch(java.io.IOException expected){invalid=true;}
            check(invalid&&first.view(now).size()==1,"invalid gossip cannot partially mutate registry");
            check(TailscaleStatus.parsePeers("{\"BackendState\":\"Running\",\"Peer\":{\"a\":{\"Online\":true,\"TailscaleIPs\":[\"100.64.2.2\",\"fd7a::2\"]},\"b\":{\"Online\":false,\"TailscaleIPs\":[\"100.64.2.3\"]}}}").equals(List.of(target)),"peer discovery selects online tailnet IPv4 only");
        }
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
                first.add(right);
                check(first.view().size()==1&&Boolean.TRUE.equals(first.view().get(0).get("online")),"HTTP peer online with four-day clock difference");
                second.add(left);
                check(second.view().size()==1&&Boolean.TRUE.equals(second.view().get(0).get("online")),"HTTP reverse sync works with clock difference");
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
            }
        }
    }
    static void check(boolean condition,String reason){checks++;if(!condition)throw new AssertionError(reason);}
}
