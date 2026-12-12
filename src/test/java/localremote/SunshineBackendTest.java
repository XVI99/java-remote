package localremote;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Owned lifecycle and management contract with in-memory children/transport; no process, socket or desktop. */
public final class SunshineBackendTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        lifecycle();invalidCapabilities();stopWithBlockedStatusProbe(false);stopWithBlockedStatusProbe(true);launchPermission();
        System.out.println("PASS "+checks+" Sunshine backend checks (in-memory children only)");
    }
    private static final class Transport implements SunshineAdminClient.Transport{
        volatile boolean ready=true,acceptShutdown=true;
        volatile String lastMethod,lastPath,lastAuthorization,lastCsrf;
        volatile SunshineTestFixture.FakeProcess running;
        @Override public SunshineAdminClient.Reply send(SunshineManagedProfile.Instance instance,String method,String path,String authorization,String csrf,byte[] body,int readTimeout){
            lastMethod=method;lastPath=path;lastAuthorization=authorization;lastCsrf=csrf;
            if(method.equals("GET")&&path.equals("/api/clients/list"))
                return new SunshineAdminClient.Reply(ready?200:503,("{\"status\":"+ready+",\"named_certs\":[{\"name\":\"iPad\",\"uuid\":\"abc\",\"enabled\":true}]}").getBytes(StandardCharsets.UTF_8));
            if(method.equals("GET")&&path.equals("/api/csrf-token"))return new SunshineAdminClient.Reply(200,"{\"csrf_token\":\"0123456789abcdef0123456789abcdef\"}".getBytes(StandardCharsets.UTF_8));
            if(method.equals("POST")&&path.equals("/api/jrc/shutdown")){
                if(acceptShutdown&&running!=null)running.exit();
                return new SunshineAdminClient.Reply(acceptShutdown?200:500,("{\"status\":"+acceptShutdown+"}").getBytes(StandardCharsets.UTF_8));
            }
            return new SunshineAdminClient.Reply(404,"{}".getBytes(StandardCharsets.UTF_8));
        }
    }
    private static final class Launcher implements SunshineBackend.Launcher{
        volatile String capabilities=SunshineTestFixture.CAPABILITIES;volatile int launches;volatile String lastCommand;
        final Transport transport;
        Launcher(Transport transport){this.transport=transport;}
        @Override public SunshineOwnedProcess launch(SunshineManagedProfile.Instance instance,java.util.List<String> command)throws IOException{
            launches++;lastCommand=String.join(" ",command);
            if(command.get(1).equals("--jrc-capabilities"))return SunshineOwnedProcess.fake(new SunshineTestFixture.FakeProcess(capabilities,false));
            var child=new SunshineTestFixture.FakeProcess(null,true);transport.running=child;return SunshineOwnedProcess.fake(child);
        }
    }
    private static void lifecycle()throws Exception{
        Path tmp=SunshineTestFixture.temporary();
        var instance=SunshineTestFixture.instance(tmp,"127.0.0.1",47989);
        var transport=new Transport();var launcher=new Launcher(transport);
        var admin=new SunshineAdminClient(SunshineTestFixture.IDENTITY_STORE,transport);
        try(var backend=new SunshineBackend(launcher,admin)){
            check(backend.status().phase()==SunshineBackend.Phase.EMPTY,"backend starts unconfigured, nothing launched");
            check(launcher.launches==0,"construction launches nothing");
            backend.configure(instance);
            check(backend.status().phase()==SunshineBackend.Phase.PREPARED&&!backend.status().integrationVerified(),"configuration alone never claims integration");
            reject(()->backend.verifyIntegration(new SunshineBackend.Approval(instance.id(),"0".repeat(64),false)),"binary hash must match the configured instance");
            reject(()->backend.start(SunshineTestFixture.approval(instance,true)),"start refused before interface verification");
            var verified=backend.verifyIntegration(SunshineTestFixture.approval(instance,false)).get(4,TimeUnit.SECONDS);
            check(verified.phase()==SunshineBackend.Phase.VERIFIED&&verified.integrationVerified()&&launcher.launches==1,"reviewed capabilities verified through the owned launcher");
            check(launcher.lastCommand.endsWith("--jrc-capabilities")&&launcher.lastCommand.startsWith(instance.executable().path().toString()),"probe uses exactly the two fixed arguments");
            reject(()->backend.start(SunshineTestFixture.approval(instance,false)),"capture-probing startup needs explicit consent");
            var other = SunshineTestFixture.instance(tmp, "127.0.0.1", 47993);
            reject(()->backend.start(SunshineTestFixture.approval(instance,true),other),"a source switch can only start its selected revision");
            check(launcher.launches==1,"a stale revision does not reach the launcher");
            var running=backend.start(SunshineTestFixture.approval(instance,true)).get(4,TimeUnit.SECONDS);
            check(running.phase()==SunshineBackend.Phase.PROCESS_RUNNING&&running.managedProcessAlive()&&!running.managementReady()&&!running.streamingStateKnown(),"process running is not management-ready and never claims stream readiness");
            check(launcher.lastCommand.equals(instance.executable().path()+" "+instance.config()),"normal start uses only the owned executable and owned config");
            reject(()->backend.start(SunshineTestFixture.approval(instance,true)),"second concurrent start refused");
            reject(()->backend.verifyIntegration(SunshineTestFixture.approval(instance,false)),"no probe while the owned process runs");
            var managed=backend.probeManagement().get(4,TimeUnit.SECONDS);
            check(managed.managementReady()&&managed.pairedDevices()==1&&!managed.streamingStateKnown(),"authenticated management probe reports devices, still not stream state");
            check("GET".equals(transport.lastMethod)&&"/api/clients/list".equals(transport.lastPath)&&transport.lastAuthorization.startsWith("Basic "),"management uses the fixed authenticated route");
            try{backend.close();throw new AssertionError("close hid a live process");}catch(IllegalStateException expected){checks++;}
            var stopped=backend.stop().get(5,TimeUnit.SECONDS);
            check(stopped.phase()==SunshineBackend.Phase.STOPPED&&!stopped.managedProcessAlive(),"graceful stop observed only after the owned process exited");
            check("POST".equals(transport.lastMethod)&&"/api/jrc/shutdown".equals(transport.lastPath)&&"0123456789abcdef0123456789abcdef".equals(transport.lastCsrf),"shutdown uses CSRF-protected fixed route");
            check(backend.stop().get(2,TimeUnit.SECONDS).phase()==SunshineBackend.Phase.STOPPED,"stop is idempotent once no owned process is alive");
            backend.start(SunshineTestFixture.approval(instance,true)).get(4,TimeUnit.SECONDS);
            transport.acceptShutdown=false;
            var unconfirmed=backend.stop().get(5,TimeUnit.SECONDS);
            check(unconfirmed.phase()==SunshineBackend.Phase.PROCESS_RUNNING&&unconfirmed.managedProcessAlive()&&"graceful_stop_not_confirmed".equals(unconfirmed.issue()),"rejected shutdown is never reported as stopped");
            reject(()->backend.forceStop(new SunshineBackend.Approval(instance.id(),"0".repeat(64),false)),"force stop needs the same instance approval");
            var forced=backend.forceStop(SunshineTestFixture.approval(instance,false)).get(5,TimeUnit.SECONDS);
            check(forced.phase()==SunshineBackend.Phase.STOPPED&&!forced.managedProcessAlive(),"explicit force stop terminates only the owned child");
            transport.acceptShutdown=true;transport.ready=false;
            backend.start(SunshineTestFixture.approval(instance,true)).get(4,TimeUnit.SECONDS);
            var unready=backend.probeManagement().get(4,TimeUnit.SECONDS);
            check(!unready.managementReady()&&"management_not_verified".equals(unready.issue()),"management failure is not readiness");
            backend.stop().get(5,TimeUnit.SECONDS);
            check(backend.status().phase()==SunshineBackend.Phase.STOPPED,"clean stop after management outage");
            check(backend.status().integrationVerified(),"stopping retains the previously verified capabilities");
            int previousLaunches = launcher.launches;
            Files.write(instance.root().resolve("assets/dummy.dat"),new byte[]{42});
            var rejected = backend.start(SunshineTestFixture.approval(instance,true),instance).get(4,TimeUnit.SECONDS);
            check(rejected.phase()==SunshineBackend.Phase.FAILED && !rejected.managedProcessAlive(),
                    "retained capabilities do not authorize changed runtime files");
            check(launcher.launches==previousLaunches,"changed runtime files are rejected before launch");
        }
    }
    private static void invalidCapabilities()throws Exception{
        Path tmp=SunshineTestFixture.temporary();var instance=SunshineTestFixture.instance(tmp,"127.0.0.1",47990);
        for(String bad:new String[]{"{\"integrationProtocol\":1}","not json","{\"integrationProtocol\":1,\"sourceCommit\":\""+"0".repeat(40)+"\"}",
                SunshineTestFixture.CAPABILITIES.replace("\"refusesUnmanagedLaunch\":true","\"refusesUnmanagedLaunch\":false")}){
            var transport=new Transport();var launcher=new Launcher(transport);launcher.capabilities=bad;
            try(var backend=new SunshineBackend(launcher,new SunshineAdminClient(SunshineTestFixture.IDENTITY_STORE,transport))){
                backend.configure(instance);
                var result=backend.verifyIntegration(SunshineTestFixture.approval(instance,false)).get(4,TimeUnit.SECONDS);
                check(result.phase()==SunshineBackend.Phase.BLOCKED&&!result.integrationVerified(),"invalid capability output blocks integration");
                reject(()->backend.start(SunshineTestFixture.approval(instance,true)),"blocked interface can never start");
                check(transport.running==null,"no normal process launched for an unverified build");
            }
        }
    }
    private static void stopWithBlockedStatusProbe(boolean force) throws Exception {
        Path tmp = SunshineTestFixture.temporary();
        var instance = SunshineTestFixture.instance(tmp, "127.0.0.1", 47991);
        var transport = new Transport();
        var probeEntered = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        var clientsRequests = new AtomicInteger();
        var admin = new SunshineAdminClient(SunshineTestFixture.IDENTITY_STORE, (selected, method, path, authorization, csrf, body, readTimeout) -> {
            if (method.equals("GET") && path.equals("/api/clients/list")) {
                clientsRequests.incrementAndGet();
                probeEntered.countDown();
                try {
                    if (!releaseProbe.await(15, TimeUnit.SECONDS)) throw new IOException("blocked test probe timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("blocked test probe interrupted", interrupted);
                }
            }
            return transport.send(selected, method, path, authorization, csrf, body, readTimeout);
        });
        try (var backend = new SunshineBackend(new Launcher(transport), admin)) {
            backend.configure(instance);
            backend.verifyIntegration(SunshineTestFixture.approval(instance,false)).get(4,TimeUnit.SECONDS);
            backend.start(SunshineTestFixture.approval(instance,true)).get(4,TimeUnit.SECONDS);
            var stale = backend.probeManagement();
            try {
                check(probeEntered.await(5, TimeUnit.SECONDS), "status probe is in flight");
                check(backend.probeManagement() == stale, "periodic refresh shares one in-flight status query");
                var stopping = force ? backend.forceStop(SunshineTestFixture.approval(instance, false)) : backend.stop();
                var stopped = stopping.get(5, TimeUnit.SECONDS);
                check(!stopped.managedProcessAlive() && stopped.phase() == SunshineBackend.Phase.STOPPED,
                        "stopping an owned process does not wait for status HTTP");
                check(!stale.isDone(), "stop completes while the status query is still waiting");
                backend.configure(SunshineTestFixture.instance(tmp, "127.0.0.1", 47992));
            } finally {
                releaseProbe.countDown();
                if (backend.status().managedProcessAlive()) backend.stop().get(6, TimeUnit.SECONDS);
            }
            check(!stale.get(5, TimeUnit.SECONDS).managementReady(), "a late result cannot report the new instance as ready");
            check(backend.status().phase() == SunshineBackend.Phase.PREPARED && !backend.status().integrationVerified(),
                    "reconfiguration after stop drops stale verification");
            check(clientsRequests.get() == 1, "stop left no additional status query queued");
        }
    }

    private static void launchPermission() throws Exception {
        var output = new ByteArrayOutputStream();
        var requests = new AtomicInteger();
        SunshineLaunchGate.Launch launch = () -> {
            requests.incrementAndGet();
            return new SunshineTestFixture.FakeProcess("capabilities", false);
        };
        for (byte[] unapproved : new byte[][]{new byte[0], new byte[]{0}}) {
            check(SunshineLaunchGate.run(new ByteArrayInputStream(unapproved), output, true, launch) == 2,
                    "closed or invalid parent permission pipe refuses child startup");
        }
        check(requests.get() == 0 && output.size() == 0, "no executable starts before permission");
        var permission = new ByteArrayInputStream(new byte[]{SunshineLaunchGate.START});
        check(SunshineLaunchGate.run(permission, output, true, launch) == 0 && requests.get() == 1,
                "permission starts exactly one child and relays its exit");
        try (var result = new DataInputStream(new ByteArrayInputStream(output.toByteArray()))) {
            check(result.readLong() == 42, "package reports the actual Sunshine PID");
            check(new String(result.readAllBytes(), StandardCharsets.US_ASCII).equals("capabilities"),
                    "probe stdout is preserved after the PID announcement");
        }
    }
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
    private interface ThrowingRunnable{void run()throws Exception;}
    private static void reject(ThrowingRunnable run,String name){
        try{run.run();throw new AssertionError(name);}
        catch(IOException|IllegalArgumentException expected){checks++;}
        catch(Exception other){throw new AssertionError(name,other);}
    }
}
