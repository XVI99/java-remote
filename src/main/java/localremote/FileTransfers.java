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
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Per-login queue. Disk browsing and remote selections require a verified control pairing.
 * Each delivery pins its destination, independently of later changes to the inbox setting.
 */
final class FileTransfers implements AutoCloseable {
    static final int CAPACITY=64;
    private static final byte[] EMPTY=new byte[0];
    private final TransferBudget budget=new TransferBudget();
    private final TabletBrowser tabletBrowser;
    private final TransferBrowser browser;
    private final LongSupplier retryClock;
    private final TransferInboxes folders;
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
    // Best effort only. Never put congestion hints ahead of pause, cancel or copy.
    private final ThreadPoolExecutor hints=new ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,
            new SynchronousQueue<>(),WorkerBridge.daemon("file-stream-hint"),new ThreadPoolExecutor.DiscardPolicy());
    private volatile boolean closed;
    private volatile String viewer="", notice="";
    private volatile boolean controlling, congested;

    FileTransfers(Path inbox,String scope,Supplier<AccountPeers> peers,BooleanSupplier capture) {
        this(new TransferInboxes(inbox),scope,peers,capture);
    }

    FileTransfers(TransferInboxes folders,String scope,Supplier<AccountPeers> peers,BooleanSupplier capture) {
        this(folders,scope,peers,capture,System::nanoTime);
    }

    FileTransfers(TransferInboxes folders,String scope,Supplier<AccountPeers> peers,BooleanSupplier capture,LongSupplier retryClock) {
        this.retryClock=retryClock;
        browser=new TransferBrowser(retryClock,folders);
        this.folders=folders;
        this.scope=scope;
        this.peers=peers;
        tabletBrowser=new TabletBrowser(peers,folders);
        clipboard=capture==null?null:new TransferClipboard(capture);
        commands.scheduleWithFixedDelay(this::expire,3,3,TimeUnit.SECONDS);
    }

    String advertisedInbox(){return folders.advertised();}

    void hostActive() {
        budget.hostActive(System.nanoTime());
        if(clipboard!=null)clipboard.hostActive();
    }

    private void pressureHint(String address){
        hints.execute(()->{
            if(closed||!congested||!viewer.equals(address))return;
            try {
                var transport=channel();
                var target=transport.fileTarget(address);
                transport.file(address,target,Map.of("op","pressure","id",UUID.randomUUID().toString()),EMPTY);
            } catch(IOException unavailable){ /* Optional on older peers. Each hint expires. */ }
        });
    }

    private final class Job {
        final String id, address, peer, name, copy, route;
        final TransferInboxes.Destination destination; // Receiver only. Never serialized.
        final Path source; // Never serialized.
        final Object io=new Object();
        volatile String state="queued", error="", key="", attempt="";
        volatile long bytes, total, last=System.nanoTime(), speed;
        volatile int remoteLimit;
        volatile boolean paused, cancelled, cleaning, remotePaused;
        boolean publishing;
        int group;
        volatile Path published;
        volatile Recovery recovery;
        boolean probing;
        int furthestEntry;
        long furthestOffset;
        long sampleTime, sampleBytes;
        // The following are accessed only by the serialized receiver for this job.
        TransferStorage storage;
        TabletTransfer.Binding tablet;
        TabletTransfer download;
        String selectedPath="",returnToken="",share="";
        TransferBrowser.Batch returnBatch;
        AccountPeers.FileAccess access;
        boolean presented;
        int count, index;
        long expected;
        TransferStorage.Entry current;

        Job(String id,String address,String peer,String name,Path source,String copy,String route,
            TransferInboxes.Destination destination) {
            this.id=id;this.address=address;this.peer=peer;this.name=name;this.source=source;this.copy=copy;
            this.route=route;this.destination=destination;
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
        // Re-sending the same prefix or header cannot renew an outage forever.
        void progress(int entry,long offset){
            if(entry>furthestEntry||entry==furthestEntry&&offset>furthestOffset){
                furthestEntry=entry;furthestOffset=offset;
                if(returnBatch!=null)returnBatch.advanced(retryClock.getAsLong());
                recovery=null;
            }
        }
        Map<String,Object> view(){
            var row=new LinkedHashMap<String,Object>();
            String phase=cancelled?"cancelled":paused?"paused":state;
            long rate=phase.equals("running")&&System.nanoTime()-last<3_000_000_000L?speed:0;
            row.put("id",id);row.put("name",name);row.put("address",address);row.put("incoming",incoming());
            row.put("state",phase);row.put("error",error);row.put("bytes",bytes);row.put("total",total);
            row.put("speed",rate);row.put("eta",rate==0?-1:(long)Math.ceil((double)Math.max(0,total-bytes)/rate));
            var retry=recovery;
            if(retry!=null&&phase.equals("waiting")){
                long seconds=(retry.remainingMillis(retryClock.getAsLong())+999)/1000;
                row.put("retryCount",retry.attempts());
                row.put("retryIn",seconds);
                row.put("error",seconds>0?"连接中断，"+seconds+" 秒后进行第 "+retry.attempts()+" 次重试。"
                        :"正在等待第 "+retry.attempts()+" 次重试。");
            }
            if(tablet!=null)row.put("tablet",true);
            if(published!=null)row.put("path",published.toString());
            return row;
        }
        void release(boolean discard) {
            budget.release(id);
            if(download!=null)download.release();
            if(storage!=null){
                try{if(discard)storage.cancel();else storage.close();}
                catch(IOException unavailable){error="部分临时文件未能清理。";}
                if(discard)storage=null;
            }
        }
    }

    private AccountPeers channel()throws IOException{
        var channel=peers.get();
        if(closed||channel==null)throw new AccountPeers.FileUnavailable();
        return channel;
    }

    /** Fast one-request/one-reply local pipe, separate from the slower host readiness checks. */
    Map<String,Object> command(Map<String,Object> request) {
        String error=notice;
        String open="";
        notice="";
        try{
            String action=str(request,"action"), address=str(request,"address");
            if(action.equals("send") && request.containsKey("controlProof"))channel().fileProof(str(request,"target"),request);
            viewer=AccountDevices.tailscale(str(request,"viewer"))?str(request,"viewer"):"";
            controlling=Boolean.TRUE.equals(request.get("control"));
            congested=Boolean.TRUE.equals(request.get("congested"));
            if(budget.viewer(viewer,congested,System.nanoTime()))pressureHint(viewer);
            switch(action){
                case "status" -> {}
                case "browse" -> browser.browse(request,this::browse);
                case "pull" -> browser.pull(request,this::pull);
                case "chooseInbox" -> {folders.choose(str(request,"path"));error="";}
                case "resetInbox" -> {folders.reset();error="";}
                case "openInbox" -> {
                    String id=str(request,"id");
                    var selected=folders.current();
                    if(!id.isEmpty()){
                        Job job;
                        synchronized(registry){job=jobs.get(id);}
                        if(job==null||!job.incoming()||job.published==null)throw new IOException("接收记录不可用。");
                        selected=job.destination;
                    }
                    if(selected==null)throw new IOException("请重新选择接收目录。");
                    try{selected.prepare();}
                    catch(IOException failed){throw new IOException("接收目录不可用或已更改，请检查磁盘并重新选择。");}
                    open=selected.path().toString();
                }
                case "clear" -> {synchronized(registry){jobs.values().removeIf(Job::clearable);}}
                case "send" -> {
                    if(!(request.get("paths") instanceof List<?> values)||values.isEmpty()||values.size()>32)
                        throw new IOException("每次请选择 1 至 32 个文件或文件夹。");
                    var paths=new ArrayList<Path>();
                    for(Object raw:values){
                        if(!(raw instanceof String path)||path.isBlank())throw new IOException("请选择本机文件。");
                        paths.add(Path.of(path).normalize());
                    }
                    String route=str(request,"inbox");
                    if(!route.isEmpty()&&!route.equals(TransferInboxes.DEFAULT)&&!TransferInboxes.customToken(route))
                        throw new IOException("请在对方电脑上重新选择接收目录。");
                    var target=channel().destination(address,str(request,"target"),route);
                    String selectedPath=TransferBrowser.destination(request);
                    if(target.tablet()!=null)queueTablet(target,paths,selectedPath);
                    else enqueue(address,target.id(),paths,"",route,selectedPath,List.of(),null);
                }
                case "copy" -> {
                    if(clipboard!=null&&controlling&&address.equals(viewer)&&!address.isEmpty()){
                        String peer=channel().fileTarget(address,str(request,"target"));
                        // A remote copy must never interrupt normal keyboard forwarding.
                        if (!request.containsKey("controlProof")) break;
                        try { channel().fileProof(peer,request); }
                        catch(IOException stale){break;}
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
        var selected=folders.current();
        synchronized(registry){
            int ceiling=budget.ceiling(System.nanoTime());
            boolean limited=ceiling>0||jobs.values().stream().anyMatch(j->j.remoteLimit>0&&!j.paused&&!j.terminal());
            var result=new LinkedHashMap<String,Object>(Map.of("transfer",true,"jobs",jobs.values().stream().map(Job::view).toList(),
                    "inbox",selected==null?"":selected.path().toString(),"customInbox",selected==null||selected.custom(),
                    "openInbox",open,"limited",limited,"localLimit",ceiling,"error",error==null?"":error));
            browser.drain(result,"browse".equals(request.get("action"))?str(request,"side"):"");
            if(result.get("browser") instanceof Map<?,?> page && Boolean.TRUE.equals(page.get("retryRead"))){
                var transport=peers.get();
                if(transport!=null && !closed)result.put("fileChallenges",transport.fileChallenges());
            }
            return result;
        }
    }

    private void space(int needed)throws IOException{
        var iter=jobs.values().iterator();
        while(jobs.size()+needed>CAPACITY&&iter.hasNext())if(iter.next().clearable())iter.remove();
        if(jobs.size()+needed>CAPACITY)throw new IOException("传输队列已满，请先结束或取消部分任务。");
    }

    private void enqueue(String address,String peer,List<Path> paths,String copy,String route)throws IOException{
        enqueue(address,peer,paths,copy,route,"",List.of(),null);
    }
    private void enqueue(String address,String peer,List<Path> paths,String copy,String route,String selectedPath,
                         List<String> tokens,AccountPeers.FileAccess access)throws IOException{
        if(paths.isEmpty()||paths.size()>32)throw new IOException("每次最多传输 32 个项目。");
        synchronized(registry){
            if(closed)throw new IOException("账号已退出。");
            space(paths.size());
            for(Path path:paths){
                if(!path.isAbsolute()||path.getFileName()==null||path.toString().startsWith("\\\\"))
                    throw new IOException("请选择本机上的文件或文件夹。");
                for(var job:jobs.values())if(!job.terminal()&&job.peer.equals(peer)&&path.equals(job.source)&&job.route.equals(route)
                        &&job.selectedPath.equals(selectedPath))
                    throw new IOException("该项目已在队列中，请继续原任务。");
            }
            if(paths.stream().distinct().count()!=paths.size())throw new IOException("请勿重复选择同一项目。");
            int index=0;
            for(Path path:paths){
                var job=new Job(UUID.randomUUID().toString(),address,peer,path.getFileName().toString(),path,copy,route,null);
                job.selectedPath=selectedPath;job.access=access;
                if(!tokens.isEmpty())job.returnToken=tokens.get(index++);
                job.group=copy.isEmpty()?0:paths.size();
                jobs.put(job.id,job);
                schedule(job,0);
            }
        }
    }

    // A tablet never opens a listener. An authenticated pull can also populate this queue.
    private void queueTablet(AccountPeers.FileDestination target,List<Path> paths)throws IOException{
        queueTablet(target,paths,"");
    }

    private void queueTablet(AccountPeers.FileDestination target,List<Path> paths,String destination)throws IOException{
        queueTablet(target,paths,destination,null);
    }

    private void queueTablet(AccountPeers.FileDestination target,List<Path> paths,String destination,
                             AccountPeers.FileAccess access)throws IOException{
        var device=target.tablet();
        String lease=destination.isEmpty()?"":channel().tabletShare(device);
        if(!lease.isEmpty())TabletBrowser.path(destination);
        if(paths.isEmpty())throw new IOException("请选择要发送的文件。");
        var pending=new ArrayList<Job>();
        for(var path:paths){
            if(!path.isAbsolute()||path.getFileName()==null)throw new IOException("请选择本机文件。");
            var file=TransferStorage.singleFile(path);
            var id=UUID.randomUUID().toString();
            var job=new Job(id,device.address(),device.id(),file.path(),path,"",target.inbox(),null);
            job.attempt=UUID.randomUUID().toString();
            job.total=file.size();
            job.share=lease;
            job.selectedPath=destination;
            job.access=access;
            job.tablet=new TabletTransfer.Binding(device.id(),device.address(),device.certificate(),
                    job.id,job.attempt,job.name,job.total);
            job.download=new TabletTransfer(path,file,retryClock.getAsLong());
            job.state="waiting";job.error="等待 iPad 前台连接";
            pending.add(job);
        }
        synchronized(registry){
            if(closed)throw new IOException("账号已退出。");
            if(paths.stream().distinct().count()!=paths.size())throw new IOException("请勿重复选择同一文件。");
            for(var job:jobs.values())if(!job.terminal() && job.peer.equals(device.id()) && paths.contains(job.source))
                throw new IOException("该文件正在发送。");
            space(pending.size());
            var queue=jobs.values().stream().filter(j->j.download!=null&&!j.terminal()&&j.tablet.owns(device))
                    .map(j->j.download).findFirst().orElse(pending.get(0).download);
            for(var job:pending){
                job.download.join(queue);
                jobs.put(job.id,job);
            }
        }
    }

    void retainTablets(java.util.Set<String> paired){
        tabletBrowser.retain(paired);
        List<Job> snapshot;
        synchronized(registry){snapshot=List.copyOf(jobs.values());}
        for(var job:snapshot)if(!job.terminal()&&
                ((job.tablet!=null&&!paired.contains(job.tablet.certificate()))||
                        (job.access!=null&&!paired.contains(job.access.fingerprint())))){
            try{control(job.id,"cancel");}catch(IOException ignored){ /* A concurrent close also cancels it. */ }
        }
    }

    private void expireTablet(Job job){
        if(!job.terminal() && job.download.expired(retryClock.getAsLong())){
            job.cancelled=true;
            job.error="iPad 未继续传输，请在前台打开应用后重新发送。";
            job.release(true);
        }
    }

    private Map<String,Object> deliver(AccountDevices.Device device,String op,Map<String,Object> request)throws IOException{
        TabletTransfer.checkRequest(op,request);
        Job job;
        boolean poll=op.equals("pending");
        if(poll){
            var message=tabletBrowser.poll(device);
            if(message!=null)return message;
        }
        synchronized(registry){
            job=poll?jobs.values().stream().filter(j->j.download!=null&&!j.terminal()&&j.tablet.owns(device))
                    .findFirst().orElse(null):jobs.get(str(request,"id"));
        }
        if(job==null && poll)return Map.of("status","empty");
        if(job==null||job.download==null || !job.tablet.owns(device) ||
                (!poll&&!job.tablet.accepts(device,request)))throw new IOException();
        synchronized(job.io){
            expireTablet(job);
            if(job.access!=null)job.access.check();
            if(closed || job.cancelled)return Map.of("status",poll?"empty":"cancelled");
            if(job.terminal()){
                if(op.equals("received") && job.download.verifies(request.get("sha")))return Map.of("status","completed");
                throw new IOException();
            }
            if(op.equals("cancel")){
                job.cancelled=true;
                job.release(true);
                return Map.of("status","cancelled");
            }
            if(!job.share.isEmpty() && !currentShare(job,device)){
                job.cancelled=true;
                job.error="iPad 共享目录已更改，请重新选择。";
                job.release(true);
                return Map.of("status",poll?"empty":"cancelled");
            }
            if(poll){
                job.presented=true;
                if(!job.share.isEmpty())return Map.of("status","ok","id",job.id,"attempt",job.attempt,
                        "name",job.name,"total",job.total,"inbox",job.route,"limit",budget.share(job.id,System.nanoTime()),
                        "share",job.share,"destination",job.selectedPath);
                return Map.of("status","ok","id",job.id,"attempt",job.attempt,"name",job.name,
                        "total",job.total,"inbox",job.route,"limit",budget.share(job.id,System.nanoTime()));
            }
            if(!job.presented)throw new IOException();
            if(op.equals("received")){
                if(!job.download.verifies(request.get("sha")))throw new IOException();
                synchronized(job){
                    if(job.cancelled)return Map.of("status","cancelled");
                    job.state="completed";job.error="";
                }
                job.release(false);
                return Map.of("status","completed");
            }
            long offset=number(request,"offset");
            long sent=System.nanoTime();
            int limit=budget.share(job.id,sent);
            long previous=job.download.position;
            Map<String,Object> block;
            try{
                if(job.state.equals("waiting")){
                    job.state="running";job.error="";job.baseline(0);
                }
                if(job.access!=null&&job.download.position==0){
                    TransferPaths.checked(job.source.toString(),false);
                    TransferPaths.checkContent(job.source);
                }
                block=job.download.read(offset,limit,retryClock.getAsLong());
            }catch(IOException failure){
                job.cancelled=true;job.error="源文件或传输状态已变化，请重新发送。";
                job.release(true);
                throw failure;
            }
            job.advance((int)(job.download.position-previous));
            // Include Base64 and HTTP overhead, without holding the registry.
            int length=((String)block.get("data")).length();
            while(!job.cancelled&&!closed){
                long wait=TransferBudget.spacing(limit,length)-(System.nanoTime()-sent);
                if(wait<=0)return block;
                try{TimeUnit.NANOSECONDS.sleep(Math.min(wait,10_000_000L));}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();break;}
            }
            return Map.of("status","cancelled");
        }
    }

    private boolean currentShare(Job job,AccountDevices.Device device){
        try{return job.share.equals(channel().tabletShare(device));}
        catch(IOException expired){return false;}
    }

    private void control(String id,String action)throws IOException{
        Job job;
        synchronized(registry){job=jobs.get(id);}
        if(job==null)return;
        synchronized(job){
            if(job.terminal()||job.publishing)return;
            if(job.tablet!=null && !action.equals("cancel"))throw new IOException("此传输只能取消。");
            switch(action){
                case "pause" -> {
                    if(job.paused)return;
                    job.paused=true;job.recovery=null;
                    budget.release(job.id);
                    if(!job.incoming())signal(job,"hold");
                }
                case "resume" -> {
                    if(!job.paused&&!job.state.equals("failed"))return;
                    job.paused=false;job.error="";
                    if(job.incoming())job.state="waiting";
                    else{job.recovery=null;job.state="queued";schedule(job,0);}
                }
                case "cancel" -> {
                    job.cleaning=job.incoming()||job.download!=null;
                    job.cancelled=true;job.recovery=null;
                    budget.release(job.id);
                    if(job.cleaning)commands.execute(()->{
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
            if(job.download!=null){
                if(!job.terminal())synchronized(job.io){expireTablet(job);}
                continue;
            }
            // A different large upload may occupy the sender past this deadline.
            if(!job.incoming()&&job.recovery!=null)synchronized(job){
                if(!job.probing&&job.state.equals("waiting")&&!job.terminal()&&!job.paused)
                    expired(job,retryClock.getAsLong());
            }
            if(job.incoming()&&!job.terminal()&&job.state.equals("running")&&System.nanoTime()-job.last>30_000_000_000L){
                synchronized(job.io){
                    if(!job.terminal()&&job.state.equals("running")&&System.nanoTime()-job.last>30_000_000_000L){
                        if(job.tablet!=null){job.cancelled=true;job.release(true);}
                        else{job.state="waiting";job.release(false);}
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

    private static void checkBrowserReply(Map<String,Object> reply)throws IOException{
        if("history".equals(reply.get("reason")))throw new IOException(ControlPairHistory.WARNING);
        if("announcement".equals(reply.get("reason")))throw new IOException("正在同步本机状态，请稍后刷新。");
        if("pair".equals(reply.get("reason")))throw new AccountPeers.FilePairRequired(Boolean.TRUE.equals(reply.get("pairRequired")));
        if(!"ok".equals(reply.get("status")))throw new IOException(TransferPaths.UNAVAILABLE);
    }

    private Map<String,Object> browse(Map<String,Object> request)throws IOException{
        if(request.containsKey("controlProof"))channel().fileProof(str(request,"target"),request);
        String path=str(request,"path");
        long offset=TransferBrowser.offset(request);
        boolean resume=TransferPaths.RESUME.equals(path)&&offset==0;
        if("local".equals(request.get("side")))return resume
                ?TransferPaths.initial(folders.location("local"),TransferPaths.desktop()):TransferPaths.page(path,offset);
        var transport=channel();
        String address=str(request,"address");
        var target=transport.destination(address,str(request,"target"),"");
        if(target.tablet()!=null)return tabletBrowser.browse(target,request);
        if(resume)path=folders.location(target.id());
        var response=transport.browse(address,target.id(),path,offset);
        if(resume && !TransferPaths.DESKTOP.equals(path) && "directory".equals(response.get("reason"))){
            path=TransferPaths.DESKTOP;
            response=transport.browse(address,target.id(),path,0);
        }
        // Older hosts only support explicit paths and the fixed-drive list.
        if(resume && TransferPaths.DESKTOP.equals(path) && "error".equals(response.get("status"))
                && !response.containsKey("reason")){
            path="";
            response=transport.browse(address,target.id(),path,0);
        }
        checkBrowserReply(response);
        transport.fileTarget(address,target.id());
        return TransferPaths.received(path,offset,response);
    }

    private void pull(Map<String,Object> request)throws IOException{
        if(request.containsKey("controlProof"))channel().fileProof(str(request,"target"),request);
        var transport=channel();
        String address=str(request,"address");
        var target=transport.destination(address,str(request,"target"),"");
        if(target.tablet()!=null){tabletBrowser.pull(target,request);return;}
        var values=TransferBrowser.paths(request);
        String destination=TransferBrowser.destination(request);
        var folder=destination.isEmpty()?folders.resolve(""):TransferInboxes.selectPath(destination);
        folder.prepare();
        // The signed peer only needs a one-use return route, never the local save path.
        var tokens=browser.reserve(target.id(),address,values,folder);
        try{
            var response=transport.file(address,target.id(),Map.of("op","pull","paths",values,
                    "destination","","returnTokens",tokens),EMPTY);
            checkBrowserReply(response);
            if(number(response,"count")!=values.size())throw new IOException("对方未接受完整文件列表。");
        }catch(IOException|RuntimeException failure){
            browser.release(tokens);
            throw failure;
        }
    }

    private Map<String,Object> browserRequest(AccountDevices.Device device,String op,Map<String,Object> data)throws IOException{
        var access=channel().authorizeFiles(device,data);
        if(op.equals("browse")){
            if(!(data.get("path") instanceof String path))throw new IOException();
            long offset=TransferBrowser.offset(data);
            Map<String,Object> page;
            try{
                boolean resumeTablet=!device.files() && TransferPaths.RESUME.equals(path) && offset==0;
                page=resumeTablet ? TransferPaths.initial(folders.location("tablet/"+device.id()),TransferPaths.desktop())
                        :TransferPaths.DESKTOP.equals(path)&&offset==0
                        ?TransferPaths.initial(path,TransferPaths.desktop()):TransferPaths.page(path,offset);
            }catch(IOException|SecurityException missing){
                access.check();
                return Map.of("status","error","reason","directory");
            }
            access.check();
            if (!device.files() && offset==0 && page.get("path") instanceof String folder)
                folders.remember("tablet/"+device.id(),folder);
            return page;
        }
        if(!TransferBrowser.destination(data).isEmpty()||data.containsKey("id")||data.containsKey("offset"))
            throw new IOException();
        var values=TransferBrowser.paths(data);
        var paths=new ArrayList<Path>();
        for(var value:values){
            var path=TransferPaths.checked(value,false);
            if(!device.files()){
                TransferStorage.singleFile(path);
                TransferPaths.checkContent(path);
            }
            paths.add(path);
        }
        access.check();
        if(!device.files()){
            var target=channel().destination(device.address(),device.id(),"");
            if(target.tablet()==null||"unavailable".equals(target.inbox()))throw new IOException();
            queueTablet(target,paths,"",access);
        }else{
            if(!(data.get("returnTokens") instanceof List<?> raw)||raw.size()!=paths.size())throw new IOException();
            var tokens=new ArrayList<String>();
            for(var item:raw){
                if(!(item instanceof String token)||!TransferInboxes.customToken(token)||tokens.contains(token))throw new IOException();
                tokens.add(token);
            }
            enqueue(device.address(),device.id(),paths,"","","",tokens,access);
        }
        return Map.of("status","ok","count",paths.size());
    }

    // The wire id identifies one delivery. A distinct, deterministic key identifies only its resumable bytes.
    Map<String,Object> receive(AccountDevices.Device device,Map<String,Object> data,byte[] bytes)throws IOException{
        String op=str(data,"op"),id=str(data,"id");
        if(closed || (!op.equals("data") && bytes.length!=0))throw new IOException();
        final boolean tablet=!device.files();
        if(op.equals("browse")||op.equals("pull")&&data.containsKey("paths"))
            return browserRequest(device,op,data);
        if(op.equals("pullFailed"))return browser.failed(device,data);
        if(tablet){
            if(device.host())throw new IOException();
            switch(op){
                case "directory" -> {return tabletBrowser.reply(device,data);}
                case "pending","pull","received" -> {return deliver(device,op,data);}
                case "cancel","start","begin","data","finish","publish" -> {}
                default -> throw new IOException("文件操作不可用。");
            }
        }
        if(!id.matches("[0-9a-f-]{36}"))throw new IOException();
        if(op.equals("pressure")){
            // Already signed and source-checked by AccountPeers. This only
            // lowers a locally confirmed stream budget. It never starts one.
            budget.hostPressure(System.nanoTime());
            return Map.of("status","ok");
        }
        if(op.equals("copy")){
            var access=channel().authorizeFiles(device,data);
            if(clipboard!=null)clipboard.offer(access::check,paths->{
                try{access.check();enqueue(device.address(),device.id(),paths,id,"");}
                catch(IOException unavailable){notice=unavailable.getMessage();}
            });
            return Map.of("status","ok");
        }
        String selectedPath=op.equals("start")?TransferBrowser.destination(data):"";
        String returnToken=str(data,"returnToken");
        if(data.containsKey("returnToken")&&(!op.equals("start")||tablet||!TransferInboxes.customToken(returnToken)))
            throw new IOException();
        String share=str(data,"share");
        if(data.containsKey("share") && (!tablet || !op.equals("start") || share.isEmpty() ||
                !selectedPath.isEmpty() || !returnToken.isEmpty()))throw new IOException();
        AccountPeers.FileAccess writeAccess=null;
        TransferInboxes.Destination selected=null;
        if(!selectedPath.isEmpty()){
            if(!returnToken.isEmpty()||!"".equals(data.get("copy")))throw new IOException();
            writeAccess=channel().authorizeFiles(device,data);
            try{selected=TransferInboxes.selectPath(selectedPath);}
            catch(IOException unavailable){return Map.of("status","destination");}
        }
        Job job;
        synchronized(registry){
            if(closed)throw new IOException();
            job=jobs.get(id);
            if(job!=null && (tablet!=(job.tablet!=null) ||
                    tablet && (!job.tablet.accepts(device,data)||op.equals("start"))))throw new IOException();
            if(job!=null && job.download!=null && !op.equals("cancel"))throw new IOException();
            if(job==null&&op.equals("start")){
                String key=str(data,"key"),name=str(data,"name");
                if(!key.matches("[a-f0-9]{64}")||name.isBlank()||name.length()>255||name.contains("/")||name.contains("\\"))throw new IOException();
                var route = str(data,"inbox");
                if(data.containsKey("inbox") && !(data.get("inbox") instanceof String))throw new IOException();
                TransferInboxes.Destination destination;
                var binding=tablet?TabletTransfer.incoming(device,data):null;
                TransferBrowser.ReturnPath reservation=null;
                try{
                    if(!returnToken.isEmpty())reservation=browser.pending(device,name,returnToken,data);
                    destination=!share.isEmpty()?tabletBrowser.claim(device,data):selected!=null?selected:
                            reservation!=null?reservation.folder():folders.resolve(route);
                }
                catch(IOException stale){return Map.of("status","destination");}
                // Pin one ordinary file and the receiver's resolved folder.
                // A client restart may allocate a new job ID for the same local item.
                // The same file in a different inbox owns independent resume bytes.
                for(var old:jobs.values())if(!tablet&&old.tablet==null&&old.incoming()&&old.peer.equals(device.id())&&key.equals(old.key)
                        &&old.destination.path().equals(destination.path())){
                    if(old.cleaning)return Map.of("status","restart");
                    if(!old.terminal())synchronized(old.io){
                        if(old.cleaning)return Map.of("status","restart");
                        if(!old.terminal()){old.cancelled=true;old.release(false);}
                    }
                }
                space(1);
                if(reservation!=null&&!browser.claim(returnToken,reservation))return Map.of("status","destination");
                job=new Job(id,device.address(),device.id(),name,null,str(data,"copy"),route,destination);
                job.key=key;
                job.tablet=binding;
                job.share=share;
                job.selectedPath=selectedPath;job.returnToken=returnToken;job.access=writeAccess;
                if(reservation!=null)job.returnBatch=reservation.batch();
                jobs.put(id,job);
            }
        }
        if(job==null)return Map.of("status","restart");
        if(job.download!=null)return deliver(device,op,data);
        if(!job.incoming()||!job.peer.equals(device.id())||!job.address.equals(device.address()))throw new IOException();
        synchronized(job.io){
            if(closed||job.cancelled)return Map.of("status","cancelled");
            if(op.equals("start")&&(!job.route.equals(str(data,"inbox"))||!job.selectedPath.equals(selectedPath)
                    ||!job.returnToken.equals(returnToken)))return Map.of("status","destination");
            if(job.access!=null)job.access.check();
            if(!job.share.isEmpty() && job.published==null && !currentShare(job,device)){
                job.cancelled=true;job.error="iPad 共享已停止。";job.release(true);
                return Map.of("status","cancelled");
            }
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
                    String owner=scope+":"+device.id()+(tablet?":offer:"+UUID.randomUUID():"");
                    job.storage=new TransferStorage(job.destination.path(),owner,job.key,job.destination.identity());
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
                            if(job.access!=null||!job.returnToken.isEmpty())TransferPaths.entry(str(data,"path"));
                            if(tablet && (!Boolean.FALSE.equals(data.get("dir")) || !job.tablet.name().equals(data.get("path"))
                                    || job.tablet.size()!=number(data,"size")))throw new IOException();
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
                            budget.release(job.id);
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
                if(job.returnBatch!=null&&("data".equals(op)||"finish".equals(op)||"begin".equals(op)))
                    job.progress(job.index,job.bytes);
                job.last=System.nanoTime();
                int limit=job.state.equals("running")&&!job.paused&&!job.cancelled?budget.share(job.id,job.last):0;
                if(op.equals("start")){
                    if(!job.selectedPath.isEmpty())return Map.of("status","ok","offset",offset,"limit",limit,
                            "inbox",job.route,"destination",job.selectedPath);
                    if(!job.returnToken.isEmpty())return Map.of("status","ok","offset",offset,"limit",limit,
                            "inbox",job.route,"returnToken",job.returnToken);
                    if(!job.share.isEmpty())return Map.of("status","ok","offset",offset,"limit",limit,"inbox",job.route);
                    return Map.of("status","ok","offset",offset,"limit",limit,"inbox",job.destination.token());
                }
                return Map.of("status","ok","offset",offset,"limit",limit);
            }catch(IOException|RuntimeException failure){
                job.release(tablet);
                job.state="failed";job.error="接收或校验失败，请检查空间、目录权限和源文件。";
                return Map.of("status","error","error",job.error);
            }
        }
    }

    // Match the desktop's ten-minute recovery window. A missing response,
    // a signed restart or a temporarily offline peer can retry. A rejected
    // identity, changed file or invalid protocol response must stop immediately.
    record Recovery(long since,long next,int attempts) {
        private static final long WINDOW=TimeUnit.MINUTES.toNanos(10);
        boolean expired(long now){return now-since>=WINDOW;}
        long remainingMillis(long now){return Math.max(0,TimeUnit.NANOSECONDS.toMillis(next-now));}
        static Recovery after(Recovery prior,long now){
            long since=prior==null?now:prior.since;
            int attempts=prior==null?1:prior.attempts+1;
            long base=Math.min(15_000,500L<<Math.min(5,attempts-1));
            long delay=base+ThreadLocalRandom.current().nextLong(base/5);
            long remaining=Math.max(0,WINDOW-(now-since));
            return new Recovery(since,now+Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(delay)),attempts);
        }
    }

    private boolean expired(Job job,long now){
        if(job.recovery==null||!job.recovery.expired(now))return false;
        job.attempt="";job.recovery=null;
        job.state="failed";job.error="已等待 10 分钟。连接恢复后请按「重试」继续。";
        return true;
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
        var upload=new Upload(job,attempt);
        try{
            synchronized(job){
                check(job,attempt);
                if(expired(job,retryClock.getAsLong()))return;
                job.probing=true;
            }
            // Check local presence before rescanning a potentially large tree.
            if(job.recovery!=null)channel().fileTarget(job.address,job.peer);
            if(job.remotePaused){
                upload.send("probe",Map.of(),EMPTY);
                job.remotePaused=false;
            }
            job.state="preparing";job.error="";
            if(job.access!=null){
                job.access.check();
                TransferPaths.checked(job.source.toString(),false);
            }
            var entries=TransferStorage.scan(job.source,job.access!=null);
            // Do this on the upload worker before claiming the recipient's
            // one-use route. Check again when opening the file for delivery.
            if(job.access!=null&&entries.size()==1&&!entries.get(0).directory())
                TransferPaths.checkContent(job.source);
            String key=TransferStorage.id(job.peer+"\0"+job.source,entries);
            if(!job.key.isEmpty()&&!job.key.equals(key))throw new IOException("源项目已变化，请取消后重新发送。");
            job.key=key;
            long total=0;
            for(var entry:entries)total=Math.addExact(total,entry.size());
            job.total=total;
            var start=new LinkedHashMap<String,Object>();
            start.put("name",job.name);start.put("key",key);start.put("count",entries.size());
            start.put("total",total);start.put("copy",job.copy);
            if(!job.route.isEmpty())start.put("inbox",job.route);
            if(!job.selectedPath.isEmpty())start.put("destination",job.selectedPath);
            if(!job.returnToken.isEmpty())start.put("returnToken",job.returnToken);
            upload.send("start",start,EMPTY);
            job.baseline(0);job.state="running";
            for(var entry:entries){
                long offset=upload.send("begin",Map.of("path",entry.path(),"size",entry.size(),
                        "dir",entry.directory(),"modified",entry.modified()),EMPTY);
                if(!entry.directory())upload.file(entry,offset);
                job.progress(++upload.index,0);
            }
            synchronized(job){check(job,attempt);job.publishing=true;}
            try{upload.send("publish",Map.of("group",job.group),EMPTY);}
            finally{synchronized(job){job.publishing=false;}}
        }catch(Stop ignored){
            if(!closed&&job.cancelled&&upload.receiverActive)signal(job,"cancel");
        }catch(Retry|AccountPeers.FileUnavailable|AccountDevices.TransferPending transientFailure){
            synchronized(job){
                if(closed||job.terminal()||job.paused||!attempt.equals(job.attempt))return;
                long now=retryClock.getAsLong();
                boolean paused=transientFailure instanceof Retry retry&&retry.paused;
                if(!paused&&expired(job,now))return;
                job.remotePaused=paused;
                // A receiver pause is deliberate and consumes no recovery time.
                job.recovery=paused?null:Recovery.after(job.recovery,now);
                job.error=paused?"接收方已暂停":"连接中断，正在重试…";job.state="waiting";
                schedule(job,paused?1500:Math.max(1,job.recovery.remainingMillis(now)));
            }
        }catch(Exception failed){
            synchronized(job){
                if(closed||job.terminal()||job.paused||!attempt.equals(job.attempt))return;
                job.state="failed";job.recovery=null;
                job.error=(failed.getClass()==IOException.class||failed instanceof AccountPeers.FileVersionException
                        ||failed instanceof AccountPeers.FilePairRequired
                        ||failed instanceof AccountDevices.TransferDenied)&&failed.getMessage()!=null
                        ?failed.getMessage():"无法读取源文件，请检查权限和文件是否已变化。";
                // A permanent failure of a peer's explicit pull cannot be
                // resumed by the recipient. Release their partial instead
                // of leaving a job that waits forever for a sender action.
                if(upload.receiverActive)signal(job,job.returnToken.isEmpty()?"hold":"cancel");
                else if(!job.returnToken.isEmpty())commands.execute(()->{
                    try{channel().file(job.address,job.peer,Map.of("op","pullFailed","returnToken",job.returnToken),EMPTY);}
                    catch(IOException ignored){ /* Never expose local paths or OS errors to a peer. */ }
                });
            }
        }finally{
            synchronized(job){job.probing=false;}
            budget.release(job.id);
            job.remoteLimit=0;
        }
    }

    private final class Upload {
        final Job job;
        final String attempt;
        int index;
        boolean receiverActive;
        Upload(Job job,String attempt){this.job=job;this.attempt=attempt;}

        long send(String op,Map<String,Object> fields,byte[] data)throws Stop,Retry,IOException{
            check(job,attempt);
            if(job.access!=null)job.access.check();
            var header=new LinkedHashMap<>(fields);
            header.put("id",job.id);header.put("op",op);header.put("attempt",attempt);header.put("index",index);
            long sent=System.nanoTime();
            // Do not send even a hold message after a permanent peer rejection.
            receiverActive=false;
            var response=channel().file(job.address,job.peer,header,data);
            if("pair".equals(response.get("reason")))throw new AccountPeers.FilePairRequired();
            if((op.equals("publish")&&"ok".equals(response.get("status")))||"completed".equals(response.get("status"))){
                synchronized(job){
                    job.bytes=job.total;job.state="completed";job.paused=false;job.cancelled=false;job.error="";
                }
                throw new Stop();
            }
            if(!"ok".equals(response.get("status")))check(job,attempt);
            switch(str(response,"status")){
                case "cancelled" -> {job.cancelled=true;throw new Stop();}
                case "paused" -> throw new Retry(true);
                case "restart" -> throw new Retry(false);
                case "ready" -> {if(!op.equals("probe"))throw new IOException("传输响应无效。");return 0;}
                case "destination" -> throw new IOException("对方的接收目录已更改，请取消任务并重新选择后发送。");
                case "ok" -> {
                    if(op.equals("start")&&(!job.selectedPath.equals(str(response,"destination"))||
                            !job.returnToken.equals(str(response,"returnToken"))))
                        throw new IOException("对方未确认目标目录，请更新应用后重试。");
                    if(op.equals("start")&&!job.route.isEmpty()&&!job.route.equals(response.get("inbox")))
                        throw new IOException("对方未确认接收目录，请更新对方应用并重新发送。");
                    job.remoteLimit=TransferBudget.remote(number(response,"limit"));
                    long offset=number(response,"offset");
                    receiverActive=true;
                    pace(sent,data.length);
                    return offset;
                }
                default -> throw new IOException("接收端拒绝或未通过校验，请检查对方的传输列表。");
            }
        }

        private int rate(){
            return TransferBudget.minimum(budget.share(job.id,System.nanoTime()),job.remoteLimit);
        }

        // Count the network round trip towards the spacing, never accumulate
        // credit during stalls, and react promptly to pause and stream closure.
        private void pace(long sent,int bytes)throws Stop{
            while(true){
                check(job,attempt);
                long wait=TransferBudget.spacing(rate(),bytes)-(System.nanoTime()-sent);
                if(wait<=0)return;
                try{TimeUnit.NANOSECONDS.sleep(Math.min(wait,10_000_000L));}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new Stop();}
            }
        }

        void file(TransferStorage.Entry entry,long offset)throws Exception{
            if(offset>entry.size())throw new IOException("续传位置无效。");
            var hash=MessageDigest.getInstance("SHA-256");
            if(job.access!=null){
                var source=TransferPaths.checked(job.source.getParent().resolve(entry.path()).toString(),false);
                TransferPaths.checkContent(source);
            }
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
                    int size=TransferBudget.chunk(rate());
                    var chunk=input.readNBytes((int)Math.min(size,entry.size()-offset));
                    if(chunk.length==0)throw new IOException("源文件已变化。");
                    hash.update(chunk);
                    send("data",Map.of("offset",offset),chunk);
                    offset+=chunk.length;job.advance(chunk.length);job.progress(index,offset);
                }
                if(input.read()!=-1)throw new IOException("源文件已变化。");
            }
            send("finish",Map.of("sha",HexFormat.of().formatHex(hash.digest())),EMPTY);
        }
    }

    @Override public void close(){
        closed=true;
        tabletBrowser.close();
        browser.close();
        sender.shutdownNow();commands.shutdownNow();hints.shutdownNow();
        if(clipboard!=null)clipboard.close();
        List<Job> snapshot;
        synchronized(registry){snapshot=List.copyOf(jobs.values());jobs.clear();}
        for(var job:snapshot)if(job.incoming()||job.download!=null)synchronized(job.io){job.release(job.tablet!=null);}
    }
}
