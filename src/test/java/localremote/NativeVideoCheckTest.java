package localremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Pipe and signaling fixtures. No server process, UDP send, real screen, or microphone. */
public final class NativeVideoCheckTest {
    private static final InetAddress IPAD = address(100,120,191,6), OTHER = address(100,80,2,7),
            HOST = address(100,87,171,6), EXTERNAL = address(192,0,2,7);
    private static final String HOST_IP = HOST.getHostAddress();
    private static final String FINGERPRINT = "a=fingerprint:sha-256 " + "0A:".repeat(31) + "0B\r\n";
    private static final String OFFER = sdp("recvonly", "actpass");
    private static final String ANSWER = sdp("sendonly", "active") + candidate(HOST_IP, "host");
    private static int checks;

    public static void main(String[] args) throws Exception {
        sdpFilters();
        invitationAndProtocol();
        timeoutAndFailures();
        cancelledWhileStarting();
        System.out.println("PASS " + checks + " native video coordination checks (in-memory children only)");
    }

    private static String sdp(String direction, String setup) {
        return "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\n"
                + "m=video 9 UDP/TLS/RTP/SAVPF 102\r\nc=IN IP4 0.0.0.0\r\na=rtcp-mux\r\na=mid:0\r\na="+direction+"\r\n"
                + "a=ice-ufrag:abcd\r\na=ice-pwd:"+"e".repeat(25)+"\r\n"+FINGERPRINT+"a=setup:"+setup+"\r\n"
                + "a=rtpmap:102 H264/90000\r\na=fmtp:102 packetization-mode=1;profile-level-id=42e01f\r\n";
    }
    private static String candidate(String ip, String type) {
        return "a=candidate:1 1 udp 2122260223 "+ip+" 55000 typ "+type+"\r\n";
    }
    private static void sdpFilters() {
        check(NativeVideoSdp.offer(OFFER,IPAD.getHostAddress()).equals(OFFER),"candidate-free receive-only offer");
        String source = OFFER + candidate("different.local","host") + candidate(EXTERNAL.getHostAddress(),"host")
                + candidate(OTHER.getHostAddress(),"host") + candidate(IPAD.getHostAddress(),"relay")
                + candidate(IPAD.getHostAddress(),"host").stripTrailing()+" generation 0 raddr 192.0.2.7 rport 10000\r\n"
                + "a=end-of-candidates\r\n";
        check(NativeVideoSdp.offer(source,IPAD.getHostAddress()).equals(OFFER+candidate(IPAD.getHostAddress(),"host").replace("udp","UDP")),
                "only exact numeric UDP peer survives, with no related address or premature end marker");
        check(NativeVideoSdp.answer(ANSWER,HOST_IP).contains(HOST_IP),"numeric owned native answer");
        reject(() -> NativeVideoSdp.offer(OFFER.replace("recvonly","sendrecv"),IPAD.getHostAddress()),"no sendrecv from iPad");
        reject(() -> NativeVideoSdp.offer(OFFER + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",IPAD.getHostAddress()),"no audio addendum");
        reject(() -> NativeVideoSdp.offer(OFFER.replace("packetization-mode=1","packetization-mode=0"),IPAD.getHostAddress()),"mode 1 required");
        reject(() -> NativeVideoSdp.answer(ANSWER + candidate(OTHER.getHostAddress(),"host"),HOST_IP),"must never publish other network addresses");
        reject(() -> NativeVideoSdp.answer(ANSWER.replace(" 102\r\n", " 102 127\r\n"),HOST_IP),"no extra codec payload in native answer");
        reject(() -> NativeVideoSdp.answer(ANSWER.replace("typ host","typ relay"),HOST_IP),"native answer is host only");
        reject(() -> NativeVideoSdp.answer(ANSWER.replace("55000","99999"),HOST_IP),"unusable candidate port rejected");
    }

    private static void invitationAndProtocol() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger launches = new AtomicInteger();
        FakeSender child = new FakeSender();
        try (var check = new NativeVideoCheck(HOST_IP,clock::get,(bind,peer) -> {
            if (!HOST_IP.equals(bind) || !IPAD.getHostAddress().equals(peer)) throw new IOException("unexpected child route");
            launches.incrementAndGet();
            return child;
        })) {
            check(check.route(IPAD,start("123456",OFFER)).status()==404,"no remote activation without local arm");
            var invite = check.arm();
            check(invite.code().matches("[0-9]{6}") && invite.seconds()==180,"six digits and three minute expiry");
            check(check.route(HOST,start(invite.code(),OFFER)).status()==404 && check.route(EXTERNAL,start(invite.code(),OFFER)).status()==404,
                    "no non-tailnet or host loopback use of this endpoint");
            reject(() -> check.route(IPAD,start(invite.code(),OFFER.replace("recvonly","sendonly"))),"wrong SDP does not consume valid code");
            var started = check.route(IPAD,start(invite.code(),OFFER + candidate("iphone.local","host")));
            check(started.status()==202 && "starting".equals(started.body().get("state")),"isolated asynchronous startup");
            String key = (String)started.body().get("key");
            check(key.matches("[A-Za-z0-9_-]{32}") && check.localView().code()==null,"single use code and independent receiver key");
            check(check.route(IPAD,start(invite.code(),OFFER)).status()==404 && check.arm()==null,"only one active child");
            check(check.route(OTHER,poll(key)).status()==410 && check.route(IPAD,poll(invite.code())).status()==410,
                    "even the real receiver key stays tied to the request's private address");
            String wire = "OFFER "+ OFFER.length()+"\n"+OFFER;
            await(() -> child.commands().equals(wire),"ASCII length framing and mDNS stripped from child input");
            child.send("ANSWER "+ANSWER.length()+"\n"+ANSWER);
            child.send("STAT connected 17 16\n");
            await(() -> check.route(IPAD,poll(key)).body().get("state").equals("connected"),"native answer and progress relayed");
            var current = check.route(IPAD,poll(key)).body();
            check(current.get("sdp") instanceof String && current.get("encoded").equals(17L) && current.get("submitted").equals(16L),
                    "SDP and counters reflect actual child reports");
            check(check.route(IPAD,Map.of("op","close","key",key)).status()==200,"close retires exactly this child");
            var terminal = check.route(IPAD,poll(key)).body();
            check(launches.get()==1 && !child.isAlive() && terminal.get("state").equals("finished") && terminal.get("submitted").equals(16L)
                    && !terminal.containsKey("sdp"),"stop keeps measurements but clears ICE credentials");
            await(() -> check.arm()!=null,"new invite after previous child reaped");
            check(!check.localView().code().equals(invite.code()),"do not reuse immediate previous code");
        }
    }

    private static void timeoutAndFailures() throws Exception {
        AtomicLong clock = new AtomicLong();
        FakeSender child = new FakeSender();
        try (var check = new NativeVideoCheck(HOST_IP,clock::get,(bind,peer) -> child)) {
            String code = check.arm().code(), wrong = code.equals("123456") ? "654321" : "123456";
            for (int i=0;i<8;i++) check(check.route(IPAD,start(wrong,OFFER)).status()==404,"invalid code increments throttle");
            check(check.route(IPAD,start(code,OFFER)).status()==429,"throttle window applies even to a correct code");
            clock.set(TimeUnit.SECONDS.toNanos(181));
            check(check.route(IPAD,start(code,OFFER)).status()==404,"unclaimed code expires");
            var started = check.route(IPAD,start(check.arm().code(),OFFER));
            String key=(String)started.body().get("key");
            await(() -> !child.commands().isEmpty(),"child launched after an active invitation");
            clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
            check.tick();
            check(!child.isAlive() && check.route(IPAD,poll(key)).body().get("reason").equals("expired"),"inactive receiver expires and kills child");
            clock.addAndGet(TimeUnit.SECONDS.toNanos(61));
            await(() -> check.route(IPAD,poll(key)).status()==410,"expired result eventually discarded");
        }
        try (var check = new NativeVideoCheck(HOST_IP,System::nanoTime,(bind,peer) -> { throw new IOException("fixture"); })) {
            String key=(String)check.route(IPAD,start(check.arm().code(),OFFER)).body().get("key");
            await(() -> "child_start_failed".equals(check.route(IPAD,poll(key)).body().get("reason")),"spawn failure reported without traces");
        }
        FakeSender malformed = new FakeSender();
        try (var check = new NativeVideoCheck(HOST_IP,System::nanoTime,(bind,peer) -> malformed)) {
            String key=(String)check.route(IPAD,start(check.arm().code(),OFFER)).body().get("key");
            malformed.send("ANSWER 99999\n");
            await(() -> "protocol_error".equals(check.route(IPAD,poll(key)).body().get("reason")),"invalid answer length immediately rejected");
            check(!malformed.isAlive(),"failed protocol kills only the spawned child");
        }
    }

    private static void cancelledWhileStarting() throws Exception {
        var called = new CountDownLatch(1);
        var continueSpawn = new CountDownLatch(1);
        FakeSender child = new FakeSender();
        try (var check = new NativeVideoCheck(HOST_IP,System::nanoTime,(bind,peer) -> {
            called.countDown();
            try { if(!continueSpawn.await(2,TimeUnit.SECONDS))throw new IOException("fixture timeout"); }
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
            return child;
        })) {
            check(check.route(IPAD,start(check.arm().code(),OFFER)).status()==202, "race fixture begins asynchronously");
            check(called.await(1,TimeUnit.SECONDS),"spawn blocked in fixture");
            check.stopLocal();
            continueSpawn.countDown();
            await(() -> !child.isAlive(),"stop before spawn completes reaps child");
            check(child.commands().isEmpty(),"cancelled spawn does not receive an offer");
        }
    }

    private static Map<String,Object> start(String code,String sdp){return Map.of("op","start","code",code,"sdp",sdp);}
    private static Map<String,Object> poll(String key){return Map.of("op","poll","key",key);}
    private static InetAddress address(int... octets){
        try{return InetAddress.getByAddress(new byte[]{(byte)octets[0],(byte)octets[1],(byte)octets[2],(byte)octets[3]});}
        catch(IOException e){throw new AssertionError(e);}
    }
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
    private static void reject(Runnable run,String name){
        try{run.run();throw new AssertionError(name);}catch(IllegalArgumentException expected){checks++;}
    }
    private static void await(BooleanSupplier condition,String name)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!condition.getAsBoolean()){
            if(System.nanoTime()>=until)throw new AssertionError(name);
            Thread.sleep(10);
        }
        checks++;
    }

    private static final class FakeSender extends Process{
        private final PipedInputStream stdout=new PipedInputStream(32768);
        private final PipedOutputStream child=new PipedOutputStream(stdout);
        private final ByteArrayOutputStream commands=new ByteArrayOutputStream();
        private final CountDownLatch exited=new CountDownLatch(1);
        FakeSender()throws IOException{}
        String commands(){return commands.toString(StandardCharsets.US_ASCII);}
        void send(String text)throws IOException{child.write(text.getBytes(StandardCharsets.US_ASCII));child.flush();}
        @Override public OutputStream getOutputStream(){return commands;}
        @Override public InputStream getInputStream(){return stdout;}
        @Override public InputStream getErrorStream(){return InputStream.nullInputStream();}
        @Override public int waitFor()throws InterruptedException{exited.await();return 0;}
        @Override public int exitValue(){if(isAlive())throw new IllegalThreadStateException();return 0;}
        @Override public boolean isAlive(){return exited.getCount()!=0;}
        @Override public void destroy(){try{child.close();}catch(IOException ignored){}exited.countDown();}
        @Override public Process destroyForcibly(){destroy();return this;}
    }
}
