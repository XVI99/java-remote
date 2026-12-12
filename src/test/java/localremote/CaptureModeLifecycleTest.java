package localremote;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Synthetic only: in-memory parent protocol, unstarted worker state, and DemoWorker subprocess. */
public final class CaptureModeLifecycleTest {
    private static int checks;
    private static void check(boolean value,String label){checks++;if(!value)throw new AssertionError(label);}
    private static void await(BooleanSupplier ready,String label)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while(System.nanoTime()<until){if(ready.getAsBoolean()){checks++;return;}Thread.sleep(10);}
        throw new AssertionError("timeout: "+label);
    }
    private static Field field(Class<?> cls,String name)throws Exception{Field f=cls.getDeclaredField(name);f.setAccessible(true);return f;}
    private static Object get(Object owner,String name)throws Exception{return field(owner.getClass(),name).get(owner);}
    private static long number(Object owner,String name){try{return field(owner.getClass(),name).getLong(owner);}catch(Exception e){throw new AssertionError(e);}}
    private static void set(Object owner,String name,Object value)throws Exception{field(owner.getClass(),name).set(owner,value);}
    private static Method method(Class<?> cls,String name,Class<?>... args)throws Exception{Method m=cls.getDeclaredMethod(name,args);m.setAccessible(true);return m;}

    private static final int W=300,H=260;
    private static final DisplayCatalog.Source MAIN=new DisplayCatalog.Source("display-1",0,0,W,H,96,96,true,
            new DisplayCatalog.CaptureIdentity(0x10021,"\\\\.\\DISPLAY1"));
    private static final DisplayCatalog.Source LEFT=new DisplayCatalog.Source("display-2",-W,0,W,H,144,144,false,
            new DisplayCatalog.CaptureIdentity(0x10022,"\\\\.\\DISPLAY2"));
    private static DisplayCatalog catalog(long epoch,long command,String active){return new DisplayCatalog(epoch,command,active,List.of(MAIN,LEFT));}

    private static final class MemoryProcess extends Process {
        final PipedInputStream incoming=new PipedInputStream(65536);
        final DataOutputStream producer;
        final ByteArrayOutputStream commands=new ByteArrayOutputStream();
        volatile boolean alive=true;
        MemoryProcess()throws IOException{producer=new DataOutputStream(new PipedOutputStream(incoming));}
        @Override public OutputStream getOutputStream(){return commands;}
        @Override public InputStream getInputStream(){return incoming;}
        @Override public InputStream getErrorStream(){return InputStream.nullInputStream();}
        @Override public int waitFor(){return 0;}
        @Override public boolean waitFor(long value,TimeUnit unit){return !alive;}
        @Override public int exitValue(){if(alive)throw new IllegalThreadStateException();return 0;}
        @Override public void destroy(){alive=false;}
        @Override public Process destroyForcibly(){alive=false;return this;}
        @Override public boolean isAlive(){return alive;}
    }
    private static final class Fixture implements AutoCloseable {
        final WorkerBridge bridge=new WorkerBridge(8,false,CaptureMode.DXGI);
        final MemoryProcess process=new MemoryProcess();
        final Object connection;
        final Queue<?> queue;
        final Thread reader;
        Fixture()throws Exception{
            Class<?> type=Class.forName("localremote.WorkerBridge$Connection");
            Constructor<?> ctor=type.getDeclaredConstructor(Process.class);ctor.setAccessible(true);
            connection=ctor.newInstance(process);set(connection,"begun",true);
            set(bridge,"captureRequested",true);set(bridge,"connection",connection);
            queue=(Queue<?>)get(connection,"queue");
            Method read=method(WorkerBridge.class,"read",type);
            reader=new Thread(()->{try{read.invoke(bridge,connection);}catch(Exception e){throw new AssertionError(e);}},"synthetic-worker-reader");
            reader.setDaemon(true);reader.start();
            process.producer.writeInt(WorkerBridge.WORKER_MAGIC);
            process.producer.writeByte(4);process.producer.writeByte(3);
            catalog(1,0,MAIN.id()).write(process.producer);
            image(0,true);
            await(bridge::healthy,"synthetic initial full image");
        }
        long mode(){return number(connection,"modeSequence");}
        void heartbeat()throws Exception{
            long before=number(connection,"lastProgress");
            process.producer.writeByte(0);process.producer.flush();
            await(()->number(connection,"lastProgress")!=before,"pipe consumed through heartbeat");
        }
        void image(long mode,boolean full)throws IOException{
            DataOutputStream out=process.producer;
            out.writeByte(1);out.writeLong(mode);out.writeInt(W);out.writeInt(H);out.writeInt(full?4:1);
            int count=0;
            for(int y=0;y<H;y+=WorkerBridge.TILE)for(int x=0;x<W;x+=WorkerBridge.TILE){
                if(!full&&count++!=0)continue;
                out.writeInt(x);out.writeInt(y);out.writeInt(Math.min(WorkerBridge.TILE,W-x));out.writeInt(Math.min(WorkerBridge.TILE,H-y));
                out.writeInt(8);out.write(new byte[]{(byte)137,80,78,71,0,0,0,0});
            }
            out.flush();
        }
        void ack()throws Exception{
            long seq=number(connection,"issued");
            process.producer.writeByte(3);process.producer.writeLong(seq);process.producer.writeInt(0);process.producer.writeInt(0);process.producer.flush();
            await(()->number(connection,"lastAck")==seq,"mode/release execution ACK");
            queue.clear(); // The in-memory writer has now consumed the commands.
        }
        @Override public void close()throws Exception{
            // Do not invoke supervisor, native APIs or a real process lifecycle.
            set(bridge,"connection",null);process.alive=false;process.producer.close();reader.join(1000);bridge.close();
        }
    }

    private static void parentLifecycle()throws Exception{
        try(Fixture f=new Fixture()){
            WorkerBridge b=f.bridge;
            long generation=b.displayGeneration(),epoch=number(b,"captureEpoch");
            var source=b.nativeVideoSource(generation);var privacy=b.privacyFeed();
            long oldVersion=((Number)b.frame(-1).get("version")).longValue();
            check(source.equals(MAIN)&&privacy!=null,"exact local source and privacy baseline");
            b.setVideoInputOnly(true);long monitor=f.mode();
            check(monitor>0&&f.queue.size()==1,"bounded sequenced monitor command");
            b.release();
            check(f.queue.size()==2,"release preserves unACKed monitor command");
            check(b.healthy()&&b.frame(-1)==null&&b.frame(-1,generation)==null,"monitor healthy but cached PNG cannot escape");
            check(b.displayGeneration()==generation&&number(b,"captureEpoch")==epoch,"mode does not fabricate source generations");
            check(source.equals(b.nativeVideoSource(generation))&&privacy.equals(b.privacyFeed()),"metadata and privacy feed survive monitor");
            f.ack();
            b.setVideoInputOnly(false);long resume=f.mode();
            b.release();
            check(f.queue.size()==2,"release preserves unACKed resume command");
            check(b.pngResumePending()&&b.healthy()&&b.frame(-1)==null,"resume barrier keeps metadata healthy but blocks old PNG");
            long deadline=number(f.connection,"pngResumeDeadline");
            check(deadline-System.nanoTime()>TimeUnit.SECONDS.toNanos(5)
                    &&deadline-System.nanoTime()<=TimeUnit.SECONDS.toNanos(6),"PNG resume has independent bounded six-second deadline");
            check(privacy.equals(b.privacyFeed())&&number(b,"captureEpoch")==epoch,"privacy startup can await PNG without epoch revocation");
            f.image(0,true);f.heartbeat();
            check(b.pngResumePending()&&b.frame(oldVersion)==null,"old in-flight complete PNG does not satisfy resume");
            f.ack();
            check(b.pngResumePending(),"mode ACK alone never satisfies full-image barrier");
            f.image(resume,true);f.heartbeat();
            Map<String,Object> fresh=b.frame(oldVersion);
            check(!b.pngResumePending()&&fresh!=null&&Boolean.TRUE.equals(fresh.get("full")),"new mode full image releases barrier as full resync");
            check(((List<?>)fresh.get("tiles")).size()==4,"complete new image contains all edge tiles");
            check(number(f.connection,"pngResumeDeadline")==0,"complete new baseline clears resume deadline");
            long freshVersion=((Number)fresh.get("version")).longValue();
            f.image(monitor,true);f.heartbeat();
            check(((Number)b.frame(-1).get("version")).longValue()==freshVersion,"late previous-mode PNG cannot overwrite fresh baseline");
            check(b.displayGeneration()==generation&&privacy.equals(b.privacyFeed()),"ordinary resume preserves exact display/privacy identity");
            // SELECT must remain safe even when it clears a still-unACKed monitor request.
            b.setVideoInputOnly(true);b.release();
            check(b.selectDisplay(LEFT.id(),generation,()->{})==WorkerBridge.DisplayChange.ACCEPTED,"SELECT accepted while monitoring");
            check(f.queue.size()==1&&b.pngResumePending(),"SELECT replaces queued mode with its own force-PNG barrier");
            long select=f.mode();
            catalog(2,select,LEFT.id()).write(f.process.producer);f.process.producer.flush();
            f.image(select,true);
            await(()->b.healthy()&&!b.pngResumePending(),"SELECT complete new source baseline");
            check(b.displayGeneration()==generation+1&&b.nativeVideoSource(generation)==null,"actual source selection alone advances generation");
            check(b.nativeVideoSource(generation+1).equals(LEFT),"selected native source retains exact metadata");
        }
        try(Fixture f=new Fixture()){
            f.bridge.setVideoInputOnly(true);f.ack();f.bridge.setVideoInputOnly(false);
            f.image(f.mode(),false);
            await(()->!f.process.isAlive(),"partial PNG resume fails closed");
            check(!f.bridge.healthy()&&f.bridge.frame(-1)==null,"partial baseline invalidates source and input health");
        }
        try(Fixture f=new Fixture()){
            long generation=f.bridge.displayGeneration();
            f.bridge.setVideoInputOnly(true);f.ack();
            catalog(2,0,LEFT.id()).write(f.process.producer);f.process.producer.flush();
            await(()->f.bridge.displayGeneration()==generation+1,"real monitor source mutation advances generation");
            check(!f.bridge.healthy()&&f.bridge.nativeVideoSource(generation)==null&&f.bridge.frame(-1)==null,
                    "actual source mutation revokes native source and old PNG even during monitor");
        }
        try(Fixture f=new Fixture()){
            f.bridge.setVideoInputOnly(true);f.ack();
            f.process.producer.writeByte(2);f.process.producer.writeUTF("Interactive desktop unavailable");f.process.producer.flush();
            await(()->!f.bridge.healthy(),"monitor security failure invalidates source");
            check(f.bridge.nativeVideoSource(f.bridge.displayGeneration())==null&&f.bridge.privacyFeed()==null,"errors revoke source/privacy normally");
            long oldMode=f.mode();f.bridge.setVideoInputOnly(false);
            check(f.mode()>oldMode&&f.bridge.pngResumePending(),"native stop still sends PNG command after source invalidation");
        }
    }

    private static void resumeWatchdog()throws Exception{
        Method supervise=method(WorkerBridge.class,"supervise");
        try(Fixture f=new Fixture()){
            WorkerBridge b=f.bridge;
            long generation=b.displayGeneration(),epoch=number(b,"captureEpoch");
            b.setVideoInputOnly(true);f.ack();b.setVideoInputOnly(false);f.ack();
            supervise.invoke(b); // Live baseline rebuild is allowed; no metadata/privacy reset.
            check(f.process.isAlive()&&number(b,"captureEpoch")==epoch&&b.privacyFeed()!=null,
                    "unexpired resume preserves worker and source/privacy epoch");
            // Idle DXGI keeps publishing timing ticks and heartbeats, but never a fresh image.
            f.process.producer.writeByte(WorkerTimings.TICK);f.process.producer.writeInt(0);
            f.process.producer.writeInt(0);f.process.producer.writeByte(0);f.heartbeat();
            set(f.connection,"lastProgress",System.nanoTime());
            set(f.connection,"pngResumeDeadline",System.nanoTime()-1);
            supervise.invoke(b);
            check(!f.process.isAlive()&&!b.healthy()&&b.frame(-1)==null,
                    "expired PNG resume reaps only its worker despite fresh idle progress");
            check(number(f.connection,"pngResumeDeadline")==0&&b.privacyFeed()==null,
                    "resume failure clears deadline and revokes source normally");
            check(number(b,"captureEpoch")>epoch&&b.displayGeneration()==generation,
                    "resume timeout invalidates capture without fabricating topology generation");
        }
        try(Fixture f=new Fixture()){
            WorkerBridge b=f.bridge;
            b.setVideoInputOnly(true);f.ack();b.setVideoInputOnly(false);
            b.setVideoInputOnly(true);
            check(number(f.connection,"pngResumeDeadline")==0,"monitor reentry cancels PNG-only deadline");
            supervise.invoke(b);
            check(f.process.isAlive(),"monitor is not killed by an obsolete PNG rebuild watchdog");
            b.setVideoInputOnly(false);
            catalog(2,0,LEFT.id()).write(f.process.producer);f.process.producer.flush();
            await(()->b.displayGeneration()==2,"source reset during pending PNG resume");
            check(number(f.connection,"pngResumeDeadline")==0,"source reset clears old-source resume deadline");
        }
        try(Fixture f=new Fixture()){
            f.bridge.setVideoInputOnly(true);f.ack();f.bridge.setVideoInputOnly(false);
            f.bridge.requestCapture(false);
            check(number(f.connection,"pngResumeDeadline")==0&&!f.bridge.pngResumePending(),
                    "capture STOP clears resume deadline and barrier");
        }
    }

    private static void childStateOnly()throws Exception{
        Constructor<CaptureWorker> ctor=CaptureWorker.class.getDeclaredConstructor(int.class,CaptureMode.class,DataInputStream.class,DataOutputStream.class);
        ctor.setAccessible(true);
        CaptureWorker child=ctor.newInstance(8,CaptureMode.DXGI,new DataInputStream(InputStream.nullInputStream()),new DataOutputStream(new ByteArrayOutputStream()));
        set(child,"inputReady",true);set(child,"hasSourceImage",true);
        Method mode=method(CaptureWorker.class,"changeModeLocked",boolean.class,long.class);
        mode.invoke(child,true,11L);
        check(number(child,"modeSequence")==11&&(boolean)get(child,"videoInputOnly"),"child revisions cancel in-flight PNG");
        check(!(boolean)get(child,"needsEpoch")&&(boolean)get(child,"inputReady"),"monitor does not forge source epoch or discard valid guarded source");
        mode.invoke(child,false,12L);
        check(!(boolean)get(child,"inputReady")&&(boolean)get(child,"forcePng")&&!(boolean)get(child,"needsEpoch"),"PNG resume forces source image but not fake topology");
        mode.invoke(child,true,13L);
        check((boolean)get(child,"inputReady")&&number(child,"modeSequence")==13,"rapid reentry uses same previously authorized exact source");
        // Cancelling stale encoding returns before reading the supplied array or invoking ImageIO.
        Method encode=method(CaptureWorker.class,"encodeTiles",int[].class,int[].class,int.class,int.class,long.class);
        check(((List<?>)encode.invoke(child,null,new int[0],300,260,12L)).isEmpty(),"old revision cannot run PNG encoding");
        mode.invoke(child,false,14L);
        method(CaptureWorker.class,"markCaptureFailedLocked").invoke(child);
        check((boolean)get(child,"needsEpoch")&&!(boolean)get(child,"inputReady"),"capture failure during PNG rebuild still revokes the previously authorized source");
    }

    private record Event(int type,long sequence,int tiles,DisplayCatalog catalog) { }
    private static void demoProcess()throws Exception{
        String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
        Process p=new ProcessBuilder(java,"-Djava.awt.headless=true","-cp",System.getProperty("java.class.path"),"localremote.DemoWorker","15").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        BlockingQueue<Event> events=new LinkedBlockingQueue<>();
        Thread reader=new Thread(()->{
            try(DataInputStream in=new DataInputStream(p.getInputStream())){
                if(in.readInt()!=WorkerBridge.WORKER_MAGIC)throw new IOException("Demo magic");
                while(true){
                    int type=in.readUnsignedByte();
                    if(type==0)events.add(new Event(0,0,0,null));
                    else if(type==3){long seq=in.readLong();int keys=in.readInt();for(int i=0;i<keys;i++)in.readInt();int buttons=in.readInt();for(int i=0;i<buttons;i++)in.readInt();events.add(new Event(3,seq,0,null));}
                    else if(type==WorkerBridge.DISPLAY_CATALOG){DisplayCatalog c=DisplayCatalog.read(in);events.add(new Event(type,0,0,c));}
                    else if(type==WorkerTimings.TICK){in.readInt();in.readInt();in.readUnsignedByte();}
                    else if(type==1){long seq=in.readLong();in.readInt();in.readInt();int n=in.readInt();for(int i=0;i<n;i++){in.readInt();in.readInt();in.readInt();in.readInt();int bytes=in.readInt();if(in.readNBytes(bytes).length!=bytes)throw new EOFException();}events.add(new Event(1,seq,n,null));}
                    else throw new IOException("Demo type");
                }
            }catch(EOFException expected){}catch(IOException bad){if(p.isAlive())events.add(new Event(-1,0,0,null));}
        },"synthetic-demo-protocol");reader.setDaemon(true);reader.start();
        try(DataOutputStream out=new DataOutputStream(p.getOutputStream())){
            command(out,1,WorkerBridge.BEGIN_CAPTURE,null);
            Event first=until(events,1,0);check(first.tiles()==6,"demo first full PNG");
            events.clear();command(out,2,WorkerBridge.VIDEO_INPUT_ONLY,true);until(events,3,2);
            long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(800);int beats=0;
            while(System.nanoTime()<deadline){Event event=events.poll(100,TimeUnit.MILLISECONDS);if(event==null)continue;check(event.type()!=1&&event.type()!=WorkerBridge.DISPLAY_CATALOG,"demo monitor has no PNG or fake topology");if(event.type()==0)beats++;}
            check(beats>=2,"demo monitor keeps approximately 250ms heartbeat");
            command(out,3,WorkerBridge.VIDEO_INPUT_ONLY,false);until(events,3,3);
            Event baseline=until(events,1,3);check(baseline.tiles()==6,"unchanged demo source resumes with all PNG tiles");
            command(out,4,WorkerBridge.VIDEO_INPUT_ONLY,true);until(events,3,4);
            out.writeLong(5);out.writeByte(WorkerBridge.SELECT_DISPLAY);out.writeUTF("demo-left");out.flush();
            Event selected=until(events,WorkerBridge.DISPLAY_CATALOG,0);check(selected.catalog().epoch()==2&&selected.catalog().command()==5,"demo SELECT alone creates new source epoch");
            check(until(events,1,5).tiles()==6,"SELECT itself exits monitor and forces full PNG");
            command(out,6,WorkerBridge.STOP_CAPTURE,null);until(events,3,6);
            check(p.waitFor(3,TimeUnit.SECONDS)&&p.exitValue()==0,"synthetic subprocess stops with release ACK");
        }finally{if(p.isAlive())p.destroyForcibly();p.waitFor(3,TimeUnit.SECONDS);reader.join(1000);}
    }
    private static void command(DataOutputStream out,long seq,int op,Boolean mode)throws IOException{out.writeLong(seq);out.writeByte(op);if(mode!=null)out.writeBoolean(mode);out.flush();}
    private static Event until(BlockingQueue<Event> events,int type,long seq)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<deadline){Event e=events.poll(100,TimeUnit.MILLISECONDS);if(e==null)continue;if(e.type()<0)throw new AssertionError("synthetic protocol reader failed");if(e.type()==type&&(seq==0||e.sequence()==seq))return e;}
        throw new AssertionError("missing event "+type+"/"+seq);
    }
    public static void main(String[] args)throws Exception{
        parentLifecycle();resumeWatchdog();childStateOnly();demoProcess();
        System.out.println("CaptureModeLifecycleTest: "+checks+" checks passed (in-memory + synthetic DemoWorker only)");
    }
}
