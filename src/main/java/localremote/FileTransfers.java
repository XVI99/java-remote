package localremote;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Per-login queue. Only the local workbench can nominate a source path. The wire protocol
 * accepts relative entries under one inbox, never arbitrary remote read/write requests.
 */
final class FileTransfers implements AutoCloseable {
    private static final int CAPACITY=64;
    private static final byte[] EMPTY=new byte[0];
    private static final int NORMAL=1536*1024, CONGESTED=192*1024;
    private final Path inbox;
    private final String scope;
    private final Supplier<AccountPeers> peers;
    private final TransferClipboard clipboard;
    private final Map<String,Job> jobs=new LinkedHashMap<>();
    private final Object registry=new Object();
    // At most one bulk upload at a time. Commands, discovery and inbound writes are independent.
    private final java.util.concurrent.ScheduledExecutorService sender=
            Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("file-upload"));
    private final java.util.concurrent.ScheduledExecutorService commands=
            Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("file-controls"));
    private volatile boolean closed;
    private volatile String viewer="", notice="";
    private volatile boolean controlling, congested;
    private volatile long hostActiveUntil;

    FileTransfers(Path inbox,String scope,Supplier<AccountPeers> peers,BooleanSupplier capture) {
        this.inbox=inbox.toAbsolutePath().normalize();
        this.scope=scope;
        this.peers=peers;
        clipboard=capture==null?null:new TransferClipboard(capture);
        commands.scheduleWithFixedDelay(this::expire,3,3,TimeUnit.SECONDS);
    }

    void hostActive() {
        hostActiveUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        if(clipboard!=null)clipboard.hostActive();
    }
    private int limit() {
        return !viewer.isEmpty()?(congested?CONGESTED:NORMAL):System.nanoTime()<hostActiveUntil?NORMAL:0;
    }

    private static final class Job {
        final String id, address, peer, name, copy;
        final Path source; // Never serialized.
        final Object io=new Object();
        volatile String state="queued", error="", key="", attempt="";
        volatile long bytes, total, last=System.nanoTime(), speed;
        volatile boolean paused, cancelled, cleaning, remotePaused;
        boolean publishing;
        int group;
        volatile Path published;
        int failures;
        long sampleTime, sampleBytes;
        // The following are accessed only by the serialized receiver for this job.
        TransferStorage storage;
        int count, index;
        long expected;
        TransferStorage.Entry current;

        Job(String id,String address,String peer,String name,Path source,String copy) {
            this.id=id;this.address=address;this.peer=peer;this.name=name;this.source=source;this.copy=copy;
        }
        boolean incoming(){return source==null;}
        boolean terminal(){return cancelled||state.equals("completed");}
        boolean clearable(){return terminal()&&!cleaning;}
        void baseline(long value) {
            bytes=sampleBytes=value;
            last=sampleTime=System.nanoTime();
            speed=0;
        }
        void advance(int length){
            bytes+=length;
            last=System.nanoTime();
            long elapsed=last-sampleTime;
            if(elapsed>=300_000_000L){
                long rate=(long)((bytes-sampleBytes)*1e9/elapsed);
                speed=speed==0?rate:(speed*2+rate)/3;
                sampleTime=last;sampleBytes=bytes;
            }
        }
        Map<String,Object> view(){
            var row=new LinkedHashMap<String,Object>();
            String phase=cancelled?"cancelled":paused?"paused":state;
            long rate=phase.equals("running")&&System.nanoTime()-last<3_000_000_000L?speed:0;
            row.put("id",id);row.put("name",name);row.put("address",address);row.put("incoming",incoming());
            row.put("state",phase);row.put("error",error);row.put("bytes",bytes);row.put("total",total);
            row.put("speed",rate);row.put("eta",rate==0?-1:(long)Math.ceil((double)Math.max(0,total-bytes)/rate));
            if(published!=null)row.put("path",published.toString());
            return row;
        }
        void release(boolean discard) {
            if(storage!=null){
                try{if(discard)storage.cancel();else storage.close();}
                catch(IOException unavailable){error="部分临时文件未能清理。";}
                if(discard)storage=null;
            }
        }
    }

    private AccountPeers channel()throws IOException{
        var channel=peers.get();
        if(closed||channel==null)throw new IOException("请等待 Tailscale 和本机连接服务上线。");
        return channel;
    }

    /** Fast one-request/one-reply local pipe, separate from the slower host readiness checks. */
    Map<String,Object> command(Map<String,Object> request) {
        String error=notice;
        notice="";
        try{
            String action=str(request,"action"), address=str(request,"address");
            viewer=AccountDevices.tailscale(str(request,"viewer"))?str(request,"viewer"):"";
            controlling=Boolean.TRUE.equals(request.get("control"));
            congested=Boolean.TRUE.equals(request.get("congested"));
            switch(action){
                case "status" -> {}
                case "clear" -> {synchronized(registry){jobs.values().removeIf(Job::clearable);}}
                case "send" -> {
                    if(!(request.get("paths") instanceof List<?> values)||values.isEmpty()||values.size()>32)
                        throw new IOException("每次请选择 1 至 32 个文件或文件夹。");
                    var paths=new ArrayList<Path>();
                    for(Object raw:values){
                        if(!(raw instanceof String path)||path.isBlank())throw new IOException("请选择本机文件。");
                        paths.add(Path.of(path).normalize());
                    }
                    enqueue(address,channel().fileTarget(address,str(request,"target")),paths,"");
                }
                case "copy" -> {
                    if(clipboard!=null&&controlling&&address.equals(viewer)&&!address.isEmpty()){
                        String peer=channel().fileTarget(address,str(request,"target"));
                        String token=clipboard.expect(peer);
                        commands.execute(()->{
                            try{channel().file(address,peer,Map.of("op","copy","id",token),EMPTY);}
                            catch(IOException ignored){/* A text copy must still pass through normally. */}
                        });
                    }
                }
                case "pause","resume","cancel" -> control(str(request,"id"),action);
                default -> throw new IOException("无法识别文件操作。");
            }
        }catch(IOException failure){error=failure.getMessage();}
        catch(RuntimeException invalid){error="文件操作未完成，请检查文件和连接。";}
        synchronized(registry){
            return Map.of("transfer",true,"jobs",jobs.values().stream().map(Job::view).toList(),
                    "inbox",inbox.toString(),"limited",limit()>0,"error",error==null?"":error);
        }
    }

    private void space(int needed)throws IOException{
        var iter=jobs.values().iterator();
        while(jobs.size()+needed>CAPACITY&&iter.hasNext())if(iter.next().clearable())iter.remove();
        if(jobs.size()+needed>CAPACITY)throw new IOException("传输队列已满，请先结束或取消部分任务。");
    }

    private void enqueue(String address,String peer,List<Path> paths,String copy)throws IOException{
        if(paths.isEmpty()||paths.size()>32)throw new IOException("每次最多传输 32 个项目。");
        synchronized(registry){
            if(closed)throw new IOException("账号已退出。");
            space(paths.size());
            for(Path path:paths){
                if(!path.isAbsolute()||path.getFileName()==null||path.toString().startsWith("\\\\"))
                    throw new IOException("请选择本机上的文件或文件夹。");
                for(var job:jobs.values())if(!job.terminal()&&job.peer.equals(peer)&&path.equals(job.source))
                    throw new IOException("该项目已在队列中，请继续原任务。");
            }
            if(paths.stream().distinct().count()!=paths.size())throw new IOException("请勿重复选择同一项目。");
            for(Path path:paths){
                var job=new Job(UUID.randomUUID().toString(),address,peer,path.getFileName().toString(),path,copy);
                job.group=copy.isEmpty()?0:paths.size();
                jobs.put(job.id,job);
                schedule(job,0);
            }
        }
    }

    private void control(String id,String action)throws IOException{
        Job job;
        synchronized(registry){job=jobs.get(id);}
        if(job==null)return;
        synchronized(job){
            if(job.terminal()||job.publishing)return;
            switch(action){
                case "pause" -> {
                    if(job.paused)return;
                    job.paused=true;
                    if(!job.incoming())signal(job,"hold");
                }
                case "resume" -> {
                    if(!job.paused&&!job.state.equals("failed"))return;
                    job.paused=false;job.error="";
                    if(job.incoming())job.state="waiting";
                    else{job.failures=0;job.state="queued";schedule(job,0);}
                }
                case "cancel" -> {
                    job.cleaning=job.incoming();
                    job.cancelled=true;
                    if(job.incoming())commands.execute(()->{
                        synchronized(job.io){
                            try{job.release(true);}
                            finally{job.cleaning=false;}
                        }
                    });
                    else signal(job,"cancel");
                }
            }
        }
    }

    private void signal(Job job,String op) {
        if(job.key.isEmpty())return;
        String attempt=job.attempt;
        commands.execute(()->{
            try{channel().file(job.address,job.peer,Map.of("op",op,"id",job.id,"attempt",attempt),EMPTY);}
            catch(IOException ignored){/* Disconnected receivers release the file on timeout. */}
        });
    }

    private void expire(){
        List<Job> snapshot;
        synchronized(registry){snapshot=List.copyOf(jobs.values());}
        for(var job:snapshot){
            if(job.incoming()&&!job.terminal()&&job.state.equals("running")&&System.nanoTime()-job.last>30_000_000_000L){
                synchronized(job.io){
                    if(!job.terminal()&&job.state.equals("running")&&System.nanoTime()-job.last>30_000_000_000L){
                        job.state="waiting";job.release(false);
                    }
                }
            }
        }
    }

    private static String str(Map<String,Object> data,String key){
        return data.get(key) instanceof String s?s:"";
    }
    private static long number(Map<String,Object> data,String key)throws IOException{
        if(!(data.get(key) instanceof Long n)||n<0)throw new IOException("文件参数无效。");
        return n;
    }

    // The wire id identifies one delivery. A distinct, deterministic key identifies only its resumable bytes.
    Map<String,Object> receive(AccountDevices.Device device,Map<String,Object> data,byte[] bytes)throws IOException{
        String op=str(data,"op"),id=str(data,"id");
        if(closed||!id.matches("[0-9a-f-]{36}")||(!op.equals("data")&&bytes.length!=0))throw new IOException();
        if(op.equals("copy")){
            if(clipboard!=null)clipboard.offer(device,paths->{
                try{enqueue(device.address(),device.id(),paths,id);}
                catch(IOException unavailable){notice=unavailable.getMessage();}
            });
            return Map.of("status","ok");
        }
        Job job;
        synchronized(registry){
            job=jobs.get(id);
            if(job==null&&op.equals("start")){
                String key=str(data,"key"),name=str(data,"name");
                if(!key.matches("[a-f0-9]{64}")||name.isBlank()||name.length()>255||name.contains("/")||name.contains("\\"))throw new IOException();
                // A client restart may allocate a new job ID for the same local item.
                for(var old:jobs.values())if(old.incoming()&&old.peer.equals(device.id())&&key.equals(old.key)){
                    if(old.cleaning)return Map.of("status","restart");
                    if(!old.terminal())synchronized(old.io){
                        if(old.cleaning)return Map.of("status","restart");
                        if(!old.terminal()){old.cancelled=true;old.release(false);}
                    }
                }
                space(1);
                job=new Job(id,device.address(),device.id(),name,null,str(data,"copy"));
                job.key=key;
                jobs.put(id,job);
            }
        }
        if(job==null)return Map.of("status","restart");
        if(!job.incoming()||!job.peer.equals(device.id())||!job.address.equals(device.address()))throw new IOException();
        synchronized(job.io){
            if(closed||job.cancelled)return Map.of("status","cancelled");
            if(job.published!=null)return Map.of("status","completed");
            if(op.equals("cancel")){
                job.cleaning=true;job.cancelled=true;
                try{job.release(true);return Map.of("status","cancelled");}
                finally{job.cleaning=false;}
            }
            if(op.equals("probe"))return Map.of("status",job.paused?"paused":"ready");
            String attempt=str(data,"attempt");
            if(!attempt.matches("[a-f0-9-]{36}"))throw new IOException();
            if(!op.equals("start")&&!job.attempt.equals(attempt))return Map.of("status","restart");
            if(job.paused)return Map.of("status","paused");
            long offset=0;
            try{
                if(op.equals("start")){
                    long count=number(data,"count");
                    if(!job.key.equals(data.get("key"))||count<1||count>100_000)throw new IOException();
                    job.release(false);
                    job.storage=new TransferStorage(inbox,scope+":"+device.id(),job.key);
                    job.count=(int)count;job.total=number(data,"total");job.index=0;job.expected=0;job.current=null;
                    job.attempt=attempt;job.error="";job.baseline(0);job.state="running";
                }else if(op.equals("hold")){
                    job.state="waiting";job.error="等待发送方继续";job.release(false);
                }else{
                    if(!job.state.equals("running")||job.storage==null)return Map.of("status","restart");
                    if(job.index!=number(data,"index"))throw new IOException();
                    switch(op){
                        case "begin" -> {
                            if(job.current!=null||job.index>=job.count)throw new IOException();
                            if(!(data.get("modified") instanceof Long modified))throw new IOException();
                            var entry=new TransferStorage.Entry(str(data,"path"),Boolean.TRUE.equals(data.get("dir")),
                                    number(data,"size"),modified);
                            if(job.index==0&&!entry.path().equals(job.name)||entry.size()>job.total-job.expected)throw new IOException();
                            offset=job.storage.begin(entry);
                            if(offset>0)job.baseline(job.bytes+offset);
                            job.expected+=entry.size();
                            if(entry.directory())job.index++;else job.current=entry;
                        }
                        case "prepare" -> {
                            if(job.current==null||bytes.length!=0)throw new IOException();
                            offset=job.storage.prepare()?1:0;
                        }
                        case "data" -> {
                            if(job.current==null||bytes.length==0)throw new IOException();
                            job.storage.write(number(data,"offset"),bytes);
                            job.advance(bytes.length);
                        }
                        case "finish" -> {
                            if(job.current==null)throw new IOException();
                            job.storage.finish(str(data,"sha"));
                            job.current=null;job.index++;
                        }
                        case "publish" -> {
                            if(job.current!=null||job.index!=job.count||job.bytes!=job.total)throw new IOException();
                            long group=job.copy.isEmpty()?0:number(data,"group");
                            synchronized(job){
                                if(job.cancelled)return Map.of("status","cancelled");
                                if(job.paused)return Map.of("status","paused");
                                job.publishing=true;
                            }
                            try{
                                job.published=job.storage.publish();
                                job.storage=null;
                                job.state="completed";
                            }finally{synchronized(job){job.publishing=false;}}
                            if(!job.copy.isEmpty()&&clipboard!=null)
                                clipboard.delivered(job.peer,job.copy,job.published,group);
                        }
                        default -> throw new IOException();
                    }
                }
                job.last=System.nanoTime();
                return Map.of("status","ok","offset",offset,"limit",limit());
            }catch(IOException|RuntimeException failure){
                job.release(false);
                job.state="failed";job.error="接收或校验失败，请检查空间、目录权限和源文件。";
                return Map.of("status","error","error",job.error);
            }
        }
    }

    private static final class Stop extends Exception {}
    private static final class Retry extends Exception {
        final boolean paused;
        Retry(boolean paused){this.paused=paused;}
    }

    private void schedule(Job job,long delay){
        // A new ticket invalidates stale retry timers and superseded pause/resume cycles.
        String attempt=UUID.randomUUID().toString();
        job.attempt=attempt;
        sender.schedule(()->upload(job,attempt),delay,TimeUnit.MILLISECONDS);
    }
    private void check(Job job,String attempt)throws Stop{
        if(closed||job.terminal()||job.paused||!job.attempt.equals(attempt)||Thread.currentThread().isInterrupted())throw new Stop();
    }

    private void upload(Job job,String attempt){
        try{
            check(job,attempt);
            var upload=new Upload(job,attempt);
            if(job.remotePaused){
                upload.send("probe",Map.of(),EMPTY);
                job.remotePaused=false;
            }
            job.state="preparing";job.error="";
            var entries=TransferStorage.scan(job.source);
            String key=TransferStorage.id(job.peer+"\0"+job.source,entries);
            if(!job.key.isEmpty()&&!job.key.equals(key))throw new IOException("源项目已变化，请取消后重新发送。");
            job.key=key;
            long total=0;
            for(var entry:entries)total=Math.addExact(total,entry.size());
            job.total=total;
            upload.send("start",Map.of("name",job.name,"key",key,"count",entries.size(),"total",total,"copy",job.copy),EMPTY);
            job.baseline(0);job.state="running";
            for(var entry:entries){
                long offset=upload.send("begin",Map.of("path",entry.path(),"size",entry.size(),
                        "dir",entry.directory(),"modified",entry.modified()),EMPTY);
                if(!entry.directory())upload.file(entry,offset);
                upload.index++;
            }
            synchronized(job){check(job,attempt);job.publishing=true;}
            try{upload.send("publish",Map.of("group",job.group),EMPTY);}
            finally{synchronized(job){job.publishing=false;}}
        }catch(Stop ignored){
            if(!closed&&job.cancelled)signal(job,"cancel");
        }catch(Retry retry){
            synchronized(job){
                if(closed||job.terminal()||job.paused||!attempt.equals(job.attempt))return;
                if(!retry.paused&&++job.failures>6){
                    job.state="failed";job.error="连接中断。对方上线后可继续传输。";return;
                }
                job.remotePaused=retry.paused;
                job.state="waiting";job.error=retry.paused?"接收方已暂停":"连接中断，正在重试…";
                schedule(job,retry.paused?1500:Math.min(15_000,500L<<job.failures));
            }
        }catch(Exception failed){
            if(!job.terminal()&&attempt.equals(job.attempt)){
                job.state="failed";
                job.error=(failed.getClass()==IOException.class||failed instanceof AccountPeers.FileVersionException)&&failed.getMessage()!=null
                        ?failed.getMessage():"无法读取源文件，请检查权限和文件是否已变化。";
                signal(job,"hold");
            }
        }
    }

    private final class Upload {
        final Job job;
        final String attempt;
        int index, remoteLimit;
        Upload(Job job,String attempt){this.job=job;this.attempt=attempt;}

        long send(String op,Map<String,Object> fields,byte[] data)throws Stop,Retry,IOException{
            check(job,attempt);
            var header=new LinkedHashMap<>(fields);
            header.put("id",job.id);header.put("op",op);header.put("attempt",attempt);header.put("index",index);
            Map<String,Object> response;
            try{response=channel().file(job.address,job.peer,header,data);}
            catch(AccountPeers.FileVersionException unavailable){throw unavailable;}
            catch(IOException connection){throw new Retry(false);}
            if((op.equals("publish")&&"ok".equals(response.get("status")))||"completed".equals(response.get("status"))){
                synchronized(job){
                    job.bytes=job.total;job.state="completed";job.paused=false;job.cancelled=false;job.error="";
                }
                throw new Stop();
            }
            check(job,attempt);
            switch(str(response,"status")){
                case "cancelled" -> {job.cancelled=true;throw new Stop();}
                case "paused" -> throw new Retry(true);
                case "restart" -> throw new Retry(false);
                case "ready" -> {if(!op.equals("probe"))throw new IOException("传输响应无效。");return 0;}
                case "ok" -> {
                    remoteLimit=(int)Math.min(NORMAL,number(response,"limit"));
                    return number(response,"offset");
                }
                default -> throw new IOException("接收端拒绝或未通过校验，请检查对方的传输列表。");
            }
        }

        private int rate(){
            int local=limit();
            return local==0?remoteLimit:remoteLimit==0?local:Math.min(local,remoteLimit);
        }

        void file(TransferStorage.Entry entry,long offset)throws Exception{
            if(offset>entry.size())throw new IOException("续传位置无效。");
            var hash=MessageDigest.getInstance("SHA-256");
            try(var input=TransferStorage.open(job.source,entry,0)){
                // Both sides rehash the prefix locally. No bytes of a valid prefix cross the network again.
                if(offset!=0){
                    job.state="preparing";
                    long left=offset;
                    var buffer=new byte[AccountPeerProtocol.FILE_CHUNK];
                    boolean ready=false;
                    long poll=System.nanoTime();
                    while(left>0||!ready){
                        check(job,attempt);
                        if(left==0||System.nanoTime()>=poll){
                            ready=send("prepare",Map.of(),EMPTY)==1;
                            poll=System.nanoTime()+(ready?5_000_000_000L:250_000_000L);
                        }
                        if(left>0){
                            int n=input.read(buffer,0,(int)Math.min(left,buffer.length));
                            if(n<1)throw new IOException("源文件已变化。");
                            left-=n;hash.update(buffer,0,n);
                        }
                    }
                    job.baseline(job.bytes+offset);
                    job.state="running";
                }
                while(offset<entry.size()){
                    check(job,attempt);
                    long started=System.nanoTime();
                    int rate=rate();
                    int size=rate==0?AccountPeerProtocol.FILE_CHUNK:Math.max(16*1024,rate/8);
                    var chunk=input.readNBytes((int)Math.min(size,entry.size()-offset));
                    if(chunk.length==0)throw new IOException("源文件已变化。");
                    hash.update(chunk);
                    send("data",Map.of("offset",offset),chunk);
                    offset+=chunk.length;job.advance(chunk.length);job.failures=0;
                    if(rate>0){
                        long delay=(long)(chunk.length*1e9/rate)-(System.nanoTime()-started);
                        if(delay>0)TimeUnit.NANOSECONDS.sleep(delay);
                    }
                }
                if(input.read()!=-1)throw new IOException("源文件已变化。");
            }
            send("finish",Map.of("sha",HexFormat.of().formatHex(hash.digest())),EMPTY);
        }
    }

    @Override public void close(){
        closed=true;
        sender.shutdownNow();commands.shutdownNow();
        if(clipboard!=null)clipboard.close();
        List<Job> snapshot;
        synchronized(registry){snapshot=List.copyOf(jobs.values());jobs.clear();}
        for(var job:snapshot)if(job.incoming())synchronized(job.io){job.release(false);}
    }
}
