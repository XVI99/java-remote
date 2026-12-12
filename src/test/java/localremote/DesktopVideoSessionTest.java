package localremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** In-memory protocol, recovery and bitrate tests. No desktop, socket, subprocess or user input. */
public final class DesktopVideoSessionTest {
    private static final String BIND="100.64.9.9";
    private static final InetAddress PEER=ip(100,64,9,11),SIBLING=ip(100,64,9,12);
    private static final DisplayCatalog.Source LEFT=new DisplayCatalog.Source("display-2",-2560,0,2560,1600,144,144,false,
            new DisplayCatalog.CaptureIdentity(0x10035,"\\\\.\\DISPLAY2"));
    private static final String OFFER=sdp("recvonly","actpass");
    private static final String ANSWER=sdp("sendonly","active")+"a=candidate:1 1 UDP 2113937151 "+BIND+" 53000 typ host\r\n";
    private static final String ANSWER_RECORD="ANSWER "+ANSWER.length()+"\n"+ANSWER;
    private static final String FORMAT="FORMAT 1728 1080 30 8000000\n";
    private static int checks;
    public static void main(String[] args)throws Exception{
        presentedAndPeerFence();shortStallRecovers();repeatedShortPauses();unrecoverableStallAndSenderReason();
        liveAutomaticRate();configurationTimeoutAndBudgetReason();nativeBootTimeoutAndBadWire();cancelDuringSpawn();
        System.out.println("PASS "+checks+" video protocol/recovery/bitrate checks (in-memory only)");
    }
    static String sdp(String direction,String setup){
        return "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\n"
                +"m=video 9 UDP/TLS/RTP/SAVPF 109\r\nc=IN IP4 0.0.0.0\r\na=mid:0\r\na="+direction+"\r\na=rtcp-mux\r\n"
                +"a=setup:"+setup+"\r\na=ice-ufrag:demo\r\na=ice-pwd:OnlyAnArtificialFixtureKey\r\n"
                +"a=fingerprint:sha-256 "+"01:".repeat(31)+"02\r\n"
                +"a=rtpmap:109 H264/90000\r\na=fmtp:109 packetization-mode=1;profile-level-id=42e028;level-asymmetry-allowed=1\r\n";
    }
    private static void presentedAndPeerFence()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();
        try(var m=new DesktopVideoSession(BIND,time::get,(bind,peer,source,profile)->{
            if(!BIND.equals(bind)||!PEER.getHostAddress().equals(peer)||!LEFT.equals(source)||!profile.equals(DesktopVideoProfile.DEFAULT))
                throw new IOException("lost exact source/profile binding");return child;
        })){
            check(m.start(ip(127,0,0,1),2,LEFT,OFFER).status()==404,"no loopback desktop admission");
            check(m.start(InetAddress.getByName(BIND),2,LEFT,OFFER).status()==404,"no same-host desktop admission");
            check(m.start(PEER,2,null,OFFER).status()==412&&m.start(PEER,0,LEFT,OFFER).status()==412,"verified tagged desktop required");
            String key=key(m.start(PEER,42,LEFT,OFFER+"a=candidate:1 1 udp 2100000000 192.0.2.42 53001 typ host\r\n"));
            await(()->child.commands().equals("OFFER "+OFFER.length()+"\n"+OFFER),"sanitized offer framing");
            check(m.liveGeneration()==42&&!m.suppressPng()&&!m.inputAllowed(PEER,key,0L,42),"no input on sender existence");
            check(m.start(PEER,42,LEFT,OFFER).status()==409,"one active native child");
            check(m.poll(SIBLING,key,1).status()==410&&m.closeRequest(SIBLING,key).status()==410,"private peer identity remains bound");
            child.send(FORMAT+ANSWER_RECORD+"STAT connected 4 3 0\n");
            await(()->"connected".equals(m.poll(PEER,key,9).body().get("state")),"native answer accepted");
            check(!m.suppressPng(),"invented presentation before media cannot authorize view");
            progress(child,m,key,5,4,3);
            var view=m.poll(PEER,key,2).body();long epoch=(Long)view.get("inputEpoch");
            check(epoch>0&&Boolean.TRUE.equals(view.get("viewReady"))&&view.get("width").equals(1728),"exact aspect fit and first input epoch");
            check(m.inputAllowed(PEER,key,epoch,42)&&!m.inputAllowed(PEER,key,epoch,43)
                    &&!m.inputAllowed(PEER,key,null,42)&&!m.inputAllowed(PEER,key,epoch+1,42),"input needs exact key, epoch and screen generation");
            check(m.adapt(PEER,key,1).status()==409,"fixed mode never participates in automatic bitrate");
            m.stop("privacy_requested");var end=m.poll(PEER,key,3).body();
            check(!child.isAlive()&&!m.suppressPng()&&!end.containsKey("sdp")&&end.get("reason").equals("privacy_requested"),"privacy stop clears media credentials");
            check(m.closeRequest(PEER,key).status()==200,"close is idempotent for matched key");
            m.forgetLease();check(m.poll(PEER,key,0).status()==410,"lease retirement revokes terminal reads");
        }
    }
    private static void shortStallRecovers()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();
        try(var m=new DesktopVideoSession(BIND,time::get,(b,p,s,c)->child)){
            String key=key(m.start(PEER,7,LEFT,OFFER));child.send(FORMAT+ANSWER_RECORD);
            progress(child,m,key,9,9,9);
            long first=(Long)m.poll(PEER,key,6).body().get("inputEpoch");
            time.set(TimeUnit.SECONDS.toNanos(2));check(m.poll(PEER,key,6).body().get("viewReady").equals(true),"brief stall within safe freshness budget");
            time.set(TimeUnit.SECONDS.toNanos(3));m.tick();var waiting=m.poll(PEER,key,6).body();
            check(child.isAlive()&&waiting.get("viewReady").equals(false)&&waiting.get("recovering").equals(true),"three-second presentation stall does not kill video");
            check(!m.inputAllowed(PEER,key,first,7)&&m.activeInputEpoch()==0,"stale view immediately fences input");
            await(()->child.commands().contains("KEYFRAME\n"),"bounded recovery requests keyframe");
            progress(child,m,key,10,10,10);
            var recovered=m.poll(PEER,key,7).body();long second=(Long)recovered.get("inputEpoch");
            check(second>first&&recovered.get("viewReady").equals(true)&&child.isAlive(),"same stream recovers with a new input epoch");
            check(!m.inputAllowed(PEER,key,first,7)&&m.inputAllowed(PEER,key,second,7),"late pre-stall input cannot cross recovery");
            check(occurrences(child.commands(),"KEYFRAME\n")<=2,"no keyframe storm during one short stall");
        }
    }
    private static void repeatedShortPauses()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();
        try(var m=new DesktopVideoSession(BIND,time::get,(b,p,s,c)->child)){
            String key=key(m.start(PEER,8,LEFT,OFFER));child.send(FORMAT+ANSWER_RECORD);progress(child,m,key,1,1,1);
            long epoch=(Long)m.poll(PEER,key,1).body().get("inputEpoch");
            int frames=1;
            for(int i=0;i<20;i++){
                int millis=new int[]{500,1000,3000}[i%3];time.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
                var paused=m.poll(PEER,key,frames).body();
                check(child.isAlive(),"recoverable pause preserves original native child");
                if(millis==3000)check(Boolean.FALSE.equals(paused.get("viewReady"))&&!m.inputAllowed(PEER,key,epoch,8),"longer short pause gates old input");
                frames++;progress(child,m,key,frames,frames,frames);
                var resumed=m.poll(PEER,key,frames).body();long next=(Long)resumed.get("inputEpoch");
                check(Boolean.TRUE.equals(resumed.get("viewReady"))&&child.isAlive()&&m.liveGeneration()==8,"same-media repeated pause recovers without PNG or new start");
                if(millis==3000)check(next>epoch&&!m.inputAllowed(PEER,key,epoch,8),"every stale recovery replaces input epoch");
                epoch=next;
            }
        }
    }
    private static void unrecoverableStallAndSenderReason()throws Exception{
        for(boolean senderProgress:new boolean[]{true,false}){
            var child=new FakeSender();var time=new AtomicLong();
            try(var m=new DesktopVideoSession(BIND,time::get,(b,p,s,c)->child)){
                String key=key(m.start(PEER,1,LEFT,OFFER));child.send(FORMAT+ANSWER_RECORD);progress(child,m,key,9,9,9);m.poll(PEER,key,6);
                for(int sec=2;sec<=6;sec+=2){
                    time.set(TimeUnit.SECONDS.toNanos(sec));
                    if(senderProgress)progress(child,m,key,10+sec,10+sec,10+sec);
                    m.poll(PEER,key,6);
                }
                time.set(TimeUnit.SECONDS.toNanos(8));m.tick();
                String expected=senderProgress?"video_stalled":"sender_stalled";
                check(expected.equals(m.poll(PEER,key,6).body().get("reason"))&&!child.isAlive(),"terminal diagnosis distinguishes live sender from stopped sender");
                m.stop("stopped");check(expected.equals(m.poll(PEER,key,0).body().get("reason")),"first terminal cause is immutable");
            }
        }
    }
    private static void liveAutomaticRate()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();var initial=new DesktopVideoProfile("auto",30,4_000_000,2);
        try(var m=new DesktopVideoSession(BIND,time::get,(bind,peer,source,profile)->{
            if(!profile.equals(initial))throw new IOException("wrong rate requested");return child;
        })){
            String key=key(m.start(PEER,11,LEFT,OFFER,initial));child.send("FORMAT 1728 1080 30 4000000\n"+ANSWER_RECORD);
            progress(child,m,key,9,9,9);m.poll(PEER,key,6);
            var request=m.adapt(PEER,key,3);check(request.status()==202&&request.body().get("configRevision").equals(1),"live rate requested asynchronously");
            check(m.adapt(PEER,key,3).status()==202&&m.adapt(PEER,key,4).status()==409,"one pending revision with idempotent same request");
            await(()->child.commands().endsWith("RATE 1 2000000\n"),"bounded ASCII RATE on original native process");
            var pending=m.poll(PEER,key,7).body();
            check(pending.get("bitrate").equals(4_000_000)&&pending.get("tier").equals(2)&&pending.get("pendingTier").equals(3),"requested rate is not fabricated as already applied");
            child.send("CONFIG 1 30 2000000\n");
            await(()->"applied".equals(m.poll(PEER,key,7).body().get("configState")),"native rate configuration acknowledged");
            var applied=m.poll(PEER,key,8).body();
            check(applied.get("bitrate").equals(2_000_000)&&applied.get("tier").equals(3)&&applied.get("appliedConfigRevision").equals(1),"only exact native ack publishes changed bitrate");
            check(m.adapt(SIBLING,key,4).status()==410&&m.adapt(PEER,key,4).status()==409,"rate change obeys identity and cooldown");
            for(int sec:new int[]{2,4}){time.set(TimeUnit.SECONDS.toNanos(sec));progress(child,m,key,10+sec,10+sec,10+sec);m.poll(PEER,key,8+sec);}
            time.set(TimeUnit.MILLISECONDS.toNanos(5100));check(m.adapt(PEER,key,4).status()==202,"next rate allowed after cooldown");
            child.send("REJECT 2 unsupported_preset\n");
            await(()->"rejected".equals(m.poll(PEER,key,13).body().get("configState")),"unsupported live change keeps original stream");
            check(m.poll(PEER,key,14).body().get("bitrate").equals(2_000_000)&&child.isAlive(),"rejected configuration never changes applied value");
            child.send("METRIC 16 3000000000 2900000000 120 1\n");
            await(()->Long.valueOf(3_000_000_000L).equals(m.poll(PEER,key,14).body().get("encodedBytes")),"native byte counters do not truncate at 32 bits");
            check(m.poll(PEER,key,14).body().get("queueAgeMs").equals(120L),"queue age has explicit millisecond units");
        }
    }
    private static void configurationTimeoutAndBudgetReason()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();var initial=new DesktopVideoProfile("auto",30,4_000_000,2);
        try(var m=new DesktopVideoSession(BIND,time::get,(b,p,s,c)->child)){
            String key=key(m.start(PEER,1,LEFT,OFFER,initial));child.send("FORMAT 1728 1080 30 4000000\n"+ANSWER_RECORD);
            progress(child,m,key,1,1,1);m.poll(PEER,key,1);m.adapt(PEER,key,3);
            for(int sec:new int[]{2,4}){time.set(TimeUnit.SECONDS.toNanos(sec));progress(child,m,key,sec+1,sec+1,sec+1);m.poll(PEER,key,sec+1);}
            time.set(TimeUnit.MILLISECONDS.toNanos(5001));m.tick();
            check("configuration_timeout".equals(m.poll(PEER,key,5).body().get("reason"))&&!child.isAlive(),"unknown rate adoption cannot be invented or wait forever");
        }
        var budget=new FakeSender();
        try(var m=new DesktopVideoSession(BIND,System::nanoTime,(b,p,s,c)->budget)){
            String key=key(m.start(PEER,1,LEFT,OFFER));budget.send("END send_budget_exceeded\n");
            await(()->"send_budget_exceeded".equals(m.poll(PEER,key,0).body().get("reason")),"send-budget failure retains exact native first cause");
        }
    }
    private static void nativeBootTimeoutAndBadWire()throws Exception{
        var child=new FakeSender();var time=new AtomicLong();
        try(var m=new DesktopVideoSession(BIND,time::get,(b,p,s,c)->child)){
            String key=key(m.start(PEER,1,LEFT,OFFER));await(()->!child.commands().isEmpty(),"initial offer delivered");
            time.set(TimeUnit.MILLISECONDS.toNanos(5001));m.tick();
            check(m.poll(PEER,key,0).body().get("reason").equals("viewer_gone")&&!child.isAlive(),"lost client ends capture demand");
        }
        for(String wire:new String[]{ANSWER_RECORD,"FORMAT 1920 1080 30 8000000\n",FORMAT+ANSWER_RECORD+"STAT connected 2 3 0\n",
                FORMAT+ANSWER_RECORD+"CONFIG 8 30 2000000\n",FORMAT+ANSWER_RECORD+"METRIC 1 9007199254740992 0 0 0\n"}){
            var malformed=new FakeSender();
            try(var m=new DesktopVideoSession(BIND,System::nanoTime,(b,p,s,c)->malformed)){
                String key=key(m.start(PEER,3,LEFT,OFFER));malformed.send(wire);
                await(()->"protocol_error".equals(m.poll(PEER,key,0).body().get("reason")),"invalid wire cannot alter view or native settings");
                check(!malformed.isAlive(),"invalid native protocol ends only its own child");
            }
        }
    }
    private static void cancelDuringSpawn()throws Exception{
        var child=new FakeSender();var entered=new CountDownLatch(1);var unfreeze=new CountDownLatch(1);
        try(var m=new DesktopVideoSession(BIND,System::nanoTime,(b,p,s,c)->{
            entered.countDown();try{if(!unfreeze.await(3,TimeUnit.SECONDS))throw new IOException("fixture timeout");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}return child;
        })){
            String key=key(m.start(PEER,71,LEFT,OFFER));check(entered.await(1,TimeUnit.SECONDS),"spawn runs outside coordinator monitor");
            m.stop("display_changed");unfreeze.countDown();await(()->!child.isAlive(),"stop while spawning reaps late child");
            check(child.commands().isEmpty()&&m.poll(PEER,key,0).body().get("reason").equals("display_changed"),"late child gets no screen offer");
        }
    }
    private static void progress(FakeSender child,DesktopVideoSession m,String key,int cap,int enc,int sent)throws Exception{
        child.send("STAT connected "+cap+" "+enc+" "+sent+"\n");
        await(()->Integer.valueOf(sent).equals(m.poll(PEER,key,0).body().get("submitted")),"native progress received");
    }
    private static int occurrences(String text,String term){return (text.length()-text.replace(term,"").length())/term.length();}
    private static String key(DesktopVideoSession.Result r){
        check(r.status()==202&&r.body().get("state").equals("starting"),"new media attempt is asynchronous");
        String key=(String)r.body().get("key");check(key.matches("[A-Za-z0-9_-]{32}"),"opaque media key");return key;
    }
    private static InetAddress ip(int a,int b,int c,int d){
        try{return InetAddress.getByAddress(new byte[]{(byte)a,(byte)b,(byte)c,(byte)d});}catch(IOException e){throw new AssertionError(e);}
    }
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
    private static void await(BooleanSupplier condition,String name)throws InterruptedException{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!condition.getAsBoolean()){if(System.nanoTime()>=until)throw new AssertionError(name);Thread.sleep(10);}checks++;
    }
    private static final class FakeSender extends Process{
        private final PipedInputStream stdout=new PipedInputStream(32768);
        private final PipedOutputStream writer=new PipedOutputStream(stdout);
        private final ByteArrayOutputStream stdin=new ByteArrayOutputStream();
        private final CountDownLatch exited=new CountDownLatch(1);
        FakeSender()throws IOException{}
        String commands(){return stdin.toString(StandardCharsets.US_ASCII);}
        void send(String ascii)throws IOException{writer.write(ascii.getBytes(StandardCharsets.US_ASCII));writer.flush();}
        @Override public InputStream getInputStream(){return stdout;}
        @Override public OutputStream getOutputStream(){return stdin;}
        @Override public InputStream getErrorStream(){return InputStream.nullInputStream();}
        @Override public int waitFor()throws InterruptedException{exited.await();return 0;}
        @Override public int exitValue(){if(isAlive())throw new IllegalThreadStateException();return 0;}
        @Override public boolean isAlive(){return exited.getCount()>0;}
        @Override public void destroy(){try{writer.close();}catch(IOException ignored){}exited.countDown();}
        @Override public Process destroyForcibly(){destroy();return this;}
    }
}
