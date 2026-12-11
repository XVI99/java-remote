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
        System.out.println("PASS "+checks+" account peer authentication, replay/target binding, list sharing, offline persistence and deletion checks (synthetic only)");
    }
    static void check(boolean condition,String reason){checks++;if(!condition)throw new AssertionError(reason);}
}
