package localremote;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Isolates Robot/native calls in a killable process. All queues and frames are bounded. */
final class WorkerBridge implements AutoCloseable {
    static final int TILE=256, MAX_PIXELS=12_000_000;
    static final int WORKER_MAGIC=0x4A524D33; // JRM3: mode-sequenced PNG publication.
    static final int BEGIN_CAPTURE=7, STOP_CAPTURE=8, SELECT_DISPLAY=9, GUARDED_INPUT=10, VIDEO_INPUT_ONLY=11; // Parent to worker.
    static final int DISPLAY_CATALOG=6; // Worker to parent, ordered with frames on the same pipe.
    private static final long WATCHDOG_NS=TimeUnit.SECONDS.toNanos(8);
    private static final long DISPLAY_SWITCH_NS=TimeUnit.SECONDS.toNanos(6);
    private static final long PNG_RESUME_NS=TimeUnit.SECONDS.toNanos(6);
    private static final long STOP_NS=TimeUnit.MILLISECONDS.toNanos(1500);
    interface Command { void write(DataOutputStream out) throws IOException; }
    private final int fps; private final boolean demo; private final CaptureMode captureMode;
    private final ScheduledExecutorService supervisor=Executors.newSingleThreadScheduledExecutor(daemon("worker-supervisor"));
    private final Set<Integer> heldKeys=new HashSet<>(),heldButtons=new HashSet<>();
    private volatile Connection connection;
    private volatile boolean closed,stopping;
    private boolean captureRequested,videoInputOnly,pngResumePending;
    private long nextStart=System.nanoTime(),restarts,captureEpoch,displayGeneration;
    private final FrameState frames=new FrameState();
    WorkerBridge(int fps,boolean demo){this(fps,demo,CaptureMode.COMPATIBILITY);}
    WorkerBridge(int fps,boolean demo,CaptureMode captureMode){this.fps=fps;this.demo=demo;this.captureMode=captureMode;}
    String captureMode(){return demo?"demo":captureMode.id;}
    void start(){supervisor.scheduleWithFixedDelay(this::supervise,0,500,TimeUnit.MILLISECONDS);}

    synchronized void requestCapture(boolean requested){
        if(closed||stopping||captureRequested==requested)return;
        captureRequested=requested;
        if(!requested){
            videoInputOnly=false;pngResumePending=false;
            invalidateCapture();
            if(connection!=null)retire(connection);
        }
    }
    /** Switch only after native presentation is confirmed. Does not revoke the source/privacy epoch. */
    synchronized void setVideoInputOnly(boolean wanted){
        if(closed||stopping||videoInputOnly==wanted)return;
        Connection c=connection;
        if(wanted&&(!healthy()||!demo&&captureMode!=CaptureMode.DXGI||DesktopCanvas.ID.equals(c.catalog.active())))return;
        videoInputOnly=wanted;
        // Keep metadata and the existing complete baseline for privacy validation, never for delivery.
        if(!wanted)pngResumePending=true;
        if(c==null||c.retiring){if(wanted)videoInputOnly=false;return;}
        if(!c.enqueue(out->{out.writeByte(VIDEO_INPUT_ONLY);out.writeBoolean(wanted);},null,null)){
            invalidateCapture();c.process.destroyForcibly();return;
        }
        c.modeSequence=c.issued;
        // A heartbeat/idle DXGI timeout is not proof that the new PNG baseline exists.
        c.pngResumeDeadline=wanted?0:System.nanoTime()+PNG_RESUME_NS;
    }
    synchronized boolean pngResumePending(){return pngResumePending;}
    private boolean needed(){return captureRequested||!heldKeys.isEmpty()||!heldButtons.isEmpty();}
    private void retire(Connection c){
        if(c.retiring)return;
        c.retiring=true;c.pngResumeDeadline=0;
        c.stopDeadline=System.nanoTime()+STOP_NS;
        // No new viewer reuses this connection. Preserve recovery UPs but discard queued input.
        if(!c.recovering)c.queue.clear();
        if(c.enqueue(out->out.writeByte(STOP_CAPTURE),null,null))c.stopSequence=c.issued;
        else c.process.destroyForcibly();
    }
    private void beginIfReady(Connection c){
        if(!captureRequested||c.retiring||c.recovering||c.begun)return;
        if(c.enqueue(out->out.writeByte(BEGIN_CAPTURE),null,null)){c.begun=true;c.beginSequence=c.issued;}
        else c.process.destroyForcibly();
    }
    private void supervise(){
        synchronized(this){
            if(closed||stopping)return;
            Connection c=connection;
            long now=System.nanoTime();
            if(c!=null){
                if(c.process.isAlive()){
                    if(c.retiring){
                        if(now-c.stopDeadline>=0)c.process.destroyForcibly();
                    }else if(now-c.lastProgress>WATCHDOG_NS||(c.pendingDisplay!=0&&now-c.displayDeadline>=0)
                            ||(pngResumePending&&c.pngResumeDeadline!=0&&now-c.pngResumeDeadline>=0)){
                        invalidateCapture();c.process.destroyForcibly();
                    }else beginIfReady(c);
                    return;
                }
                // A pipe may still contain the last release ACK after the process exits.
                if(c.retiring&&!c.readFinished&&now-c.stopDeadline<0)return;
                connection=null;videoInputOnly=false;invalidateCapture();
                if(!c.retiring||c.lastAck<c.stopSequence){
                    System.err.println("媒体工作进程无响应或退出，准备恢复");
                    ++restarts;nextStart=now+TimeUnit.SECONDS.toNanos(2);
                }
            }
            if(!needed()||now-nextStart<0)return;
        }
        Process p=null;
        try {
            String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
            p=new ProcessBuilder(java,"-Dfile.encoding=UTF-8","-Dsun.java2d.uiScale=1.0","-Xmx256m","-cp",System.getProperty("java.class.path"),
                    demo?"localremote.DemoWorker":"localremote.CaptureWorker",String.valueOf(fps),String.valueOf(TILE),captureMode.name())
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            Connection n=new Connection(p);
            synchronized(this){
                if(stopping||closed||!needed()){p.destroyForcibly();return;}
                n.recoveryKeys.addAll(heldKeys);n.recoveryButtons.addAll(heldButtons);
                for(int key:heldKeys)n.enqueue(key(key,false),null,null);
                for(int button:heldButtons)n.enqueue(button(button,false),null,null);
                n.recoveryLast=n.issued;n.recovering=n.recoveryLast>0;
                connection=n;
                if(captureRequested)beginIfReady(n);
                else retire(n); // After a crash, release held input without starting a screen capture.
            }
            daemon("worker-reader").newThread(()->read(n)).start();
            daemon("worker-writer").newThread(()->write(n)).start();
        }catch(Exception ex){
            if(p!=null)p.destroyForcibly();
            System.err.println("启动媒体工作进程失败: "+ex.getClass().getSimpleName());
            synchronized(this){nextStart=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);}
        }
    }
    private void read(Connection c){
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(c.process.getInputStream(),65536))){
            if(in.readInt()!=WORKER_MAGIC)throw new IOException("worker magic");
            boolean first=true;
            while(!closed && connection==c){
                int type=in.readUnsignedByte();
                if(type==0){c.lastProgress=System.nanoTime();continue;}
                if(type==2){
                    String reason=in.readUTF();c.lastProgress=System.nanoTime();
                    synchronized(this){
                        if(connection==c&&!c.retiring){
                            c.captureError=reason.matches("[a-zA-Z0-9 ._():,+/\\-]{1,140}")?reason:"Capture unavailable";
                            invalidateCapture();release();
                        }
                    }
                    continue;
                }
                if(type==DISPLAY_CATALOG){
                    DisplayCatalog catalog=DisplayCatalog.read(in);
                    synchronized(this){
                        if(connection!=c)break;
                        if(!c.retiring)acceptCatalog(c,catalog);
                    }
                    first=true;continue;
                }
                if(type==WorkerTimings.TICK){
                    int capture=in.readInt(),png=in.readInt(),changed=in.readUnsignedByte();
                    long now=System.nanoTime();c.timings.loop(now,capture,png,changed);c.lastProgress=now;continue;
                }
                if(type==4){
                    int backend=in.readUnsignedByte();
                    if(demo||(backend==3)!=(captureMode==CaptureMode.DXGI))throw new IOException("unexpected capture backend");
                    c.captureBackend=switch(backend){
                        case 1->"robot";
                        case 2->"windows-gdi";
                        case 3->"windows-dxgi";
                        default->throw new IOException("capture backend");
                    };
                    continue;
                }
                if(type==3){
                    long seq=in.readLong();int nk=in.readInt();if(nk<0||nk>128)throw new IOException("ACK keys");Set<Integer> keys=new HashSet<>();
                    for(int i=0;i<nk;i++){int k=in.readInt();if(k<1||k>65535)throw new IOException("ACK key");keys.add(k);}
                    int nb=in.readInt();if(nb<0||nb>3)throw new IOException("ACK buttons");Set<Integer> buttons=new HashSet<>();
                    for(int i=0;i<nb;i++){int k=in.readInt();if(k<1||k>3)throw new IOException("ACK button");buttons.add(k);}
                    acknowledge(c,seq,keys,buttons);continue;
                }
                if(type!=1)throw new IOException("worker message");
                long modeSequence=in.readLong();
                if(modeSequence<0)throw new IOException("frame mode sequence");
                int w=in.readInt(),h=in.readInt(),count=in.readInt();
                if(w<1||h<1||(long)w*h>MAX_PIXELS)throw new IOException("frame dimensions");
                int max=((w+TILE-1)/TILE)*((h+TILE-1)/TILE);
                if(count<1||count>max)throw new IOException("tile count");
                List<Tile> tiles=new ArrayList<>(count);Set<Long> seen=new HashSet<>();long bytes=0;
                for(int i=0;i<count;i++){
                    int x=in.readInt(),y=in.readInt(),tw=in.readInt(),th=in.readInt(),len=in.readInt();
                    if(x<0||y<0||x>=w||y>=h||x%TILE!=0||y%TILE!=0||tw!=Math.min(TILE,w-x)||th!=Math.min(TILE,h-y)||len<8||len>512*1024)throw new IOException("tile bounds");
                    if(!seen.add((((long)y)<<32)|(x&0xffffffffL)))throw new IOException("duplicate tile");
                    bytes+=len;if(bytes>64L*1024*1024)throw new IOException("frame too large");
                    byte[] png=in.readNBytes(len);if(png.length!=len)throw new EOFException();
                    if(png[0]!=(byte)137||png[1]!=80||png[2]!=78||png[3]!=71)throw new IOException("PNG signature");
                    tiles.add(new Tile(x,y,tw,th,Base64.getEncoder().encodeToString(png)));
                }
                if(first&&count!=max)throw new IOException("first frame must be full");
                synchronized(this){
                    if(connection!=c)break;
                    if(modeSequence>c.issued)throw new IOException("frame mode sequence");
                    if(!c.retiring){
                        if(!c.begun||c.catalog==null||(!demo&&"pending".equals(c.captureBackend)))throw new IOException("frame before display or backend");
                        DisplayCatalog.Source source=c.catalog.find(c.catalog.active());
                        if(source==null||source.width()!=w||source.height()!=h)throw new IOException("frame dimensions differ from display catalog");
                        if(c.pendingDisplay==0&&!videoInputOnly&&modeSequence==c.modeSequence){
                            boolean full=first||pngResumePending;
                            if(full&&count!=max)throw new IOException("mode resume frame must be full");
                            frames.publish(w,h,tiles,full);pngResumePending=false;c.pngResumeDeadline=0;
                            c.captureError=null;c.lastProgress=System.nanoTime();first=false;
                        }
                    }
                }
            }
        }catch(IOException|RuntimeException ex){
            synchronized(this){
                if(!closed&&connection==c&&!c.retiring){invalidateCapture();c.process.destroyForcibly();}
            }
        }finally{c.readFinished=true;}
    }
    private void write(Connection c){
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(c.process.getOutputStream()))){
            while(!closed&&connection==c&&c.process.isAlive()){
                Pending cmd=c.queue.poll(500,TimeUnit.MILLISECONDS);if(cmd!=null){out.writeLong(cmd.sequence);cmd.command.write(out);out.flush();}
            }
        }catch(Exception ex){if(!closed&&connection==c)c.process.destroyForcibly();}
    }
    private void acceptCatalog(Connection c,DisplayCatalog catalog)throws IOException{
        if(!c.begun||(c.catalog!=null&&catalog.epoch()<=c.catalog.epoch())
                ||catalog.command()!=0&&catalog.command()!=c.pendingDisplay)throw new IOException("unexpected display epoch");
        if(!demo&&captureMode!=CaptureMode.DXGI&&catalog.sources().size()>1)throw new IOException("compatibility output count");
        c.catalog=catalog;
        if(c.pendingDisplay!=0&&catalog.command()==c.pendingDisplay)c.pendingDisplay=0;
        if(++displayGeneration>DisplayCatalog.MAX_SAFE_INTEGER)throw new IOException("display generation exhausted");
        c.displayChangedAt=c.lastProgress=System.nanoTime();
        invalidateCapture();
        // No input from the old viewport stays queued. Do not drop an outstanding SELECT.
        if(c.pendingDisplay==0&&(!heldKeys.isEmpty()||!heldButtons.isEmpty()))release();
    }

    enum DisplayChange { ACCEPTED, SAME, STALE, UNKNOWN, UNAVAILABLE }

    synchronized DisplayChange selectDisplay(String id,long viewedGeneration,Runnable beforeSwitch){
        Connection c=connection;
        if(viewedGeneration!=displayGeneration||c!=null&&c.pendingDisplay!=0)return DisplayChange.STALE;
        if(!healthy()||(!demo&&captureMode!=CaptureMode.DXGI))return DisplayChange.UNAVAILABLE;
        if(c.catalog.find(id)==null)return DisplayChange.UNKNOWN;
        if(c.catalog.active().equals(id))return DisplayChange.SAME;
        beforeSwitch.run();
        c.queue.clear(); // Any in-flight old input is ordered before the worker's own release barrier.
        if(!c.enqueue(out->{out.writeByte(SELECT_DISPLAY);out.writeUTF(id);},null,null)){
            c.process.destroyForcibly();
            return DisplayChange.UNAVAILABLE;
        }
        c.pendingDisplay=c.issued;
        // SELECT is an unconditional force-PNG command, even if queue.clear removed a mode command.
        c.modeSequence=c.issued;videoInputOnly=false;pngResumePending=true;
        c.displayDeadline=System.nanoTime()+DISPLAY_SWITCH_NS;
        invalidateCapture();
        return DisplayChange.ACCEPTED;
    }

    private boolean enqueueGuarded(long generation,Command command,Integer key,Integer button,boolean paste){
        Connection c=connection;
        if(generation!=displayGeneration||!healthy())return false;
        long nativeEpoch=c.catalog.epoch();
        return c.enqueueInput(out->{out.writeByte(GUARDED_INPUT);out.writeLong(nativeEpoch);command.write(out);},key,button,paste);
    }
    synchronized boolean submit(Command command){return submit(displayGeneration,command);}
    synchronized boolean submit(long generation,Command command){return enqueueGuarded(generation,command,null,null,false);}
    synchronized boolean keyInput(int key,boolean down){return keyInput(displayGeneration,key,down);}
    synchronized boolean keyInput(long generation,int key,boolean down){
        if(!enqueueGuarded(generation,key(key,down),down?key:null,null,false))return false;
        if(down)heldKeys.add(key);return true;
    }
    synchronized boolean buttonInput(int button,boolean down){return buttonInput(displayGeneration,button,down);}
    synchronized boolean buttonInput(long generation,int button,boolean down){
        if(!enqueueGuarded(generation,button(button,down),null,down?button:null,false))return false;
        if(down)heldButtons.add(button);return true;
    }
    synchronized boolean textInput(long generation,String text){
        if(!enqueueGuarded(generation,text(text),null,null,true))return false;
        heldKeys.add(java.awt.event.KeyEvent.VK_CONTROL);heldKeys.add(java.awt.event.KeyEvent.VK_V);return true;
    }
    synchronized void release(){
        Connection c=connection;
        if(c!=null&&!c.retiring){
            // Preserve recovery, BEGIN and SELECT barriers. All queued inputs are generation-tagged.
            if(c.pendingDisplay==0&&!c.recovering&&c.lastAck>=c.modeSequence
                    &&(!c.begun||c.lastAck>=c.beginSequence))c.queue.clear();
            if(!c.enqueue(out->out.writeByte(5),null,null))c.process.destroyForcibly();
        }
        // Forget states only after execution ACK, never when merely queued or written.
    }
    private synchronized void acknowledge(Connection c,long seq,Set<Integer> keys,Set<Integer> buttons)throws IOException{
        if(connection!=c)return;
        if(seq<=c.lastAck||seq>c.issued)throw new IOException("invalid ACK sequence");
        c.lastAck=seq;c.pendingDowns.headMap(seq,true).clear();
        Long queuedAt=c.inputQueuedAt.remove(seq);
        c.inputQueuedAt.headMap(seq,false).clear(); // Dropped events do not have an execution timing.
        if(queuedAt!=null)c.timings.ack(System.nanoTime(),queuedAt);
        if(seq>=c.recoveryLast)c.recovering=false;
        heldKeys.clear();heldKeys.addAll(keys);heldButtons.clear();heldButtons.addAll(buttons);
        if(c.recovering){heldKeys.addAll(c.recoveryKeys);heldButtons.addAll(c.recoveryButtons);}
        for(Pending down:c.pendingDowns.values()){if(down.key!=null)heldKeys.add(down.key);if(down.button!=null)heldButtons.add(down.button);if(down.paste){heldKeys.add(java.awt.event.KeyEvent.VK_CONTROL);heldKeys.add(java.awt.event.KeyEvent.VK_V);}}
        notifyAll();
    }
    synchronized boolean healthy(){
        Connection c=connection;
        return captureRequested&&!stopping&&c!=null&&!c.retiring&&c.begun&&!c.recovering
                &&c.catalog!=null&&c.pendingDisplay==0&&c.process.isAlive()
                &&System.nanoTime()-c.lastProgress<WATCHDOG_NS&&frames.ready();
    }
    private void invalidateCapture(){
        ++captureEpoch;frames.invalidate();
        if(connection!=null)connection.pngResumeDeadline=0;
        // Errors/source changes revoke the baseline normally. A new worker must publish a full image.
        pngResumePending=captureRequested;
    } // Call only under bridge lock.

    record PrivacyFeed(long epoch, int width, int height, VirtualDisplayBinding.Target virtualTarget, String topologyProof) {
        PrivacyFeed(long epoch, int width, int height) {
            this(epoch, width, height, null, "");
        }
    }

    synchronized PrivacyFeed privacyFeed(){
        Connection c=connection;
        if(demo||captureMode!=CaptureMode.DXGI||!healthy()||!"windows-dxgi".equals(c.captureBackend)
                ||System.nanoTime()-c.lastProgress>TimeUnit.SECONDS.toNanos(2))return null;
        // The cover process validates the physical primary and all active outputs, not just the viewed monitor.
        DisplayCatalog.Source primary=c.catalog.primary();
        return primary==null?null:new PrivacyFeed(captureEpoch,primary.width(),primary.height());
    }
    /** Exact approved worker output, not inferred from the request, DPI or display ordinal. */
    synchronized DisplayCatalog.Source nativeVideoSource(long generation){
        if(demo||captureMode!=CaptureMode.DXGI||generation!=displayGeneration||!healthy())return null;
        Connection c=connection;
        if(!"windows-dxgi".equals(c.captureBackend)||System.nanoTime()-c.lastProgress>TimeUnit.SECONDS.toNanos(3))return null;
        var source=c.catalog.find(c.catalog.active());
        return source!=null&&source.captureIdentity()!=null&&source.width()==width()&&source.height()==height()?source:null;
    }
    synchronized long displayGeneration(){return displayGeneration;}
    synchronized boolean displaySwitching(){
        Connection c=connection;
        return c!=null&&(c.pendingDisplay!=0||c.catalog!=null&&!c.catalog.active().isEmpty()
                &&!frames.ready()&&c.captureError==null&&System.nanoTime()-c.displayChangedAt<DISPLAY_SWITCH_NS);
    }
    synchronized Map<String,Object> displayStatus(boolean allowed){
        Connection c=connection;
        DisplayCatalog catalog=c==null||c.retiring?null:c.catalog;
        return Map.of("displaySelection",allowed,"displayGeneration",displayGeneration,"displaySwitching",displaySwitching(),
                "displayId",catalog==null?"":catalog.active(),"displays",catalog==null?List.of():catalog.sources().stream().map(DisplayCatalog.Source::json).toList());
    }
    synchronized Map<String,Object> frame(long after,long deliveredGeneration){
        if(videoInputOnly||pngResumePending||!healthy())return null;
        Map<String,Object> result=new LinkedHashMap<>(frames.snapshot(deliveredGeneration==displayGeneration?after:-1));
        result.put("displayGeneration",displayGeneration);
        return result;
    }
    synchronized Map<String,Object> frame(long after){return frame(after,displayGeneration);}
    int width(){return frames.width();} int height(){return frames.height();}
    synchronized Map<String,Object> status(){
        Connection c=connection;Map<String,Object> m=new LinkedHashMap<>();m.put("captureHealthy",healthy());m.put("lastFrameAgeMs",frames.age());m.put("workerProgressAgeMs",c==null?-1:TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-c.lastProgress));m.put("width",width());m.put("height",height());m.put("restarts",restarts);m.put("demo",demo);m.put("fps",fps);
        m.put("captureMode",captureMode());
        m.put("captureBackend",demo?"demo":c==null?"pending":c.captureBackend);
        if(c!=null){
            if(c.captureError!=null)m.put("captureError",c.captureError);
            m.put("timing",c.timings.snapshot(System.nanoTime()));
        }
        return m;
    }
    void crashForTest(){Connection c=connection;if(c!=null)c.process.destroyForcibly();}
    @Override public void close(){
        final Connection c;
        synchronized(this){
            if(stopping)return;
            stopping=true;captureRequested=false;invalidateCapture();
            c=connection;
            if(c!=null)retire(c);
        }
        supervisor.shutdownNow();
        if(c!=null){
            try {
                long left=Math.max(0,c.stopDeadline-System.nanoTime());
                if(!c.process.waitFor(left,TimeUnit.NANOSECONDS)){
                    c.process.destroyForcibly();
                    c.process.waitFor(500,TimeUnit.MILLISECONDS);
                }
            }catch(InterruptedException ex){c.process.destroyForcibly();Thread.currentThread().interrupt();}
        }
        closed=true;
    }
    static Command move(int x,int y){return o->{o.writeByte(1);o.writeInt(x);o.writeInt(y);};}
    static Command button(int n,boolean down){return o->{o.writeByte(2);o.writeInt(n);o.writeBoolean(down);};}
    static Command key(int n,boolean down){return o->{o.writeByte(3);o.writeInt(n);o.writeBoolean(down);};}
    static Command wheel(int n){return o->{o.writeByte(4);o.writeInt(n);};}
    static Command text(String s){return o->{o.writeByte(6);o.writeUTF(s);};}
    static ThreadFactory daemon(String name){return r->{Thread t=new Thread(r,name);t.setDaemon(true);return t;};}
    private record Pending(long sequence,Command command,Integer key,Integer button,boolean paste){}
    private static final class Connection{
        final Process process;final ArrayBlockingQueue<Pending> queue=new ArrayBlockingQueue<>(128);
        final NavigableMap<Long,Pending> pendingDowns=new TreeMap<>();
        final NavigableMap<Long,Long> inputQueuedAt=new TreeMap<>(); // Bounded by issued - lastAck.
        final WorkerTimings timings=new WorkerTimings();
        final Set<Integer> recoveryKeys=new HashSet<>(),recoveryButtons=new HashSet<>();
        volatile long lastProgress=System.nanoTime();volatile boolean readFinished;
        volatile String captureBackend="pending";
        boolean recovering,begun,retiring;
        String captureError;
        DisplayCatalog catalog;
        long pendingDisplay,displayDeadline,displayChangedAt,modeSequence,pngResumeDeadline;
        long issued,lastAck,recoveryLast,beginSequence,stopDeadline,stopSequence=Long.MAX_VALUE;
        Connection(Process p){process=p;}
        boolean enqueue(Command command,Integer key,Integer button){return enqueue(command,key,button,false);}
        boolean enqueue(Command command,Integer key,Integer button,boolean paste){return enqueue(command,key,button,paste,false);}
        boolean enqueueInput(Command command,Integer key,Integer button,boolean paste){return enqueue(command,key,button,paste,true);}
        private boolean enqueue(Command command,Integer key,Integer button,boolean paste,boolean measure){
            if(issued-lastAck>=256)return false;
            long queuedAt=measure?System.nanoTime():0;
            Pending p=new Pending(issued+1,command,key,button,paste);
            if(!queue.offer(p))return false;issued++;
            if(measure)inputQueuedAt.put(p.sequence,queuedAt);
            if(key!=null||button!=null||paste)pendingDowns.put(p.sequence,p);
            return true;
        }
    }
    record Tile(int x,int y,int w,int h,String png){Map<String,Object> json(){return Map.of("x",x,"y",y,"w",w,"h",h,"png",png);}}
    static final class FrameState {
        private int w,h;private long version,baseline,lastImage;private boolean valid;
        private record Revised(Tile tile,long lastChanged){}
        private final Map<Long,Revised> all=new LinkedHashMap<>();
        synchronized void invalidate(){valid=false;w=h=0;lastImage=0;all.clear();}
        synchronized boolean ready(){return valid;}
        synchronized int width(){return w;}synchronized int height(){return h;}
        synchronized long age(){return lastImage==0?-1:TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-lastImage);}
        synchronized void publish(int nw,int nh,List<Tile> tiles,boolean first){
            boolean full=first||nw!=w||nh!=h||!valid;
            int expected=((nw+TILE-1)/TILE)*((nh+TILE-1)/TILE);
            if(full&&tiles.size()!=expected)throw new IllegalArgumentException("full resync required");
            ++version;
            if(full){all.clear();baseline=version;}
            for(Tile t:tiles)all.put((((long)t.y)<<32)|(t.x&0xffffffffL),new Revised(t,version));
            w=nw;h=nh;valid=true;lastImage=System.nanoTime();
        }
        synchronized Map<String,Object> snapshot(long after){
            boolean full=after<baseline||after>version;
            List<Object> json=new ArrayList<>();
            if(after!=version) for(Revised item:all.values()) {
                // Latest value per changed tile suffices even if HTTP missed multiple intermediate frames.
                if(full||item.lastChanged()>after)json.add(item.tile().json());
            }
            return Map.of("version",version,"width",w,"height",h,"full",full,"tiles",json);
        }
    }
}
