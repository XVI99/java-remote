package localremote;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Bounded asynchronous work for the two panes and one-use return routes for explicit pulls. */
final class TransferBrowser implements AutoCloseable {
    @FunctionalInterface interface Page {
        Map<String,Object> run(Map<String,Object> request)throws IOException;
    }
    @FunctionalInterface interface Pull {
        void run(Map<String,Object> request)throws IOException;
    }
    // A large first selection may legitimately take longer than the retry
    // window. Only new bytes/entries in that batch extend its waiting routes.
    static final class Batch {
        private volatile long last;
        Batch(long now){last=now;}
        boolean expired(long now){return now-last>=TimeUnit.MINUTES.toNanos(10);}
        synchronized void advanced(long now){
            if(now-last>0&&!expired(now))last=now;
        }
    }
    record ReturnPath(String id,String address,String name,TransferInboxes.Destination folder,Batch batch) {
        boolean owns(AccountDevices.Device peer){return peer.id().equals(id)&&peer.address().equals(address);}
    }
    private final LongSupplier clock;
    private final TransferInboxes folders;
    private final Object saveLock=new Object();
    private final Map<String,ReturnPath> tickets=new HashMap<>();
    private final Map<String,Object> latest=new HashMap<>();
    private final Map<String,Map<String,Object>> pages=new LinkedHashMap<>();
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(3,3,20,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12),WorkerBridge.daemon("file-browser"),new ThreadPoolExecutor.AbortPolicy());
    private int pulls;
    private String error="";
    private boolean closed;

    TransferBrowser(){this(System::nanoTime);}
    TransferBrowser(LongSupplier clock){this(clock,null);}
    TransferBrowser(LongSupplier clock,TransferInboxes folders){
        this.clock=clock;this.folders=folders;workers.allowCoreThreadTimeOut(true);
    }

    static String destination(Map<String,Object> request)throws IOException{
        if(!(request.getOrDefault("destination","") instanceof String value)||value.length()>4096||
                (!value.isEmpty()&&value.isBlank()))throw new IOException("接收目录无效。");
        return value;
    }

    static List<String> paths(Map<String,Object> request)throws IOException{
        if(!(request.get("paths") instanceof List<?> raw)||raw.isEmpty()||raw.size()>32)
            throw new IOException("一次请选择 1 至 32 个文件或文件夹。");
        var names=new ArrayList<String>();
        for(var row:raw){
            if(!(row instanceof String text)||text.isBlank()||text.length()>4096||names.contains(text))
                throw new IOException("文件路径无效或重复。");
            names.add(text);
        }
        return names;
    }

    static long offset(Map<String,Object> request)throws IOException{
        var value=request.get("offset");
        if(!(value instanceof Long||value instanceof Integer))throw new IOException("列表位置无效。");
        long pos=((Number)value).longValue();
        if(pos<0||pos>1_000_000)throw new IOException("列表位置无效。");
        return pos;
    }

    private static String message(Exception failed){
        if(failed instanceof FileControlProof.Pending)return failed.getMessage();
        if(failed instanceof AccountPeers.FilePairRequired ||failed instanceof AccountDevices.TransferDenied ||
                failed instanceof AccountDevices.TransferPending)return AccountPeers.PAIR_MESSAGE;
        if(failed instanceof AccountPeers.FileUnavailable)return "设备暂时离线，请确认两端已连接。";
        if(failed instanceof AccountPeers.FileVersionException || failed instanceof AccountPeers.InboxOnly)return failed.getMessage();
        if(failed.getClass()==IOException.class&&failed.getMessage()!=null)return failed.getMessage();
        return TransferPaths.UNAVAILABLE;
    }
    private static IOException busy(){return new IOException("正在处理文件操作，请稍后再试。");}

    synchronized void browse(Map<String,Object> request,Page worker)throws IOException{
        if(closed || !(request.get("serial") instanceof String serial)||serial.isEmpty()||serial.length()>128||
                !(request.get("side") instanceof String side)||!side.matches("local|remote")||
                !(request.get("path") instanceof String path)||path.length()>4096)
            throw new IOException("目录请求无效。");
        long offset=offset(request);
        var ticket=new Object();
        latest.put(side,ticket);
        pages.remove(side);
        try{
            workers.execute(()->{
                synchronized(this){if(closed||latest.get(side)!=ticket)return;}
                var row=new LinkedHashMap<String,Object>();
                try{
                    var page=worker.run(request);
                    if(!(page.get("path") instanceof String)||!(page.get("parent") instanceof String)||
                            !(page.get("entries") instanceof List<?> entries)||entries.size()>TransferPaths.MAX_PAGE||
                            !(page.get("more") instanceof Boolean)||Json.stringify(page).getBytes(UTF_8).length>TransferPaths.MAX_BYTES)
                        throw new IOException("对方未返回有效目录。");
                    row.putAll(page);
                }catch(Exception failed){
                    row.putAll(Map.of("path",path,"parent","","entries",List.of(),"more",false,"error",message(failed)));
                    if(failed instanceof AccountPeers.InboxOnly)row.put("inboxOnly",true);
                    if(failed instanceof FileControlProof.Pending)row.put("retryRead",true);
                    if(failed instanceof AccountPeers.FilePairRequired pair&&pair.firstConnection)row.put("pairRequired",true);
                }
                row.putIfAbsent("error","");
                row.put("offset",offset);row.put("side",side);row.put("serial",serial);
                if(folders!=null && offset==0 && !path.isEmpty() && path.equals(row.get("path"))
                        && "".equals(row.get("error"))){
                    // Serialize preference writes on the workers. Never perform
                    // DPAPI or disk I/O under the command pipe lock.
                    synchronized(saveLock){
                        synchronized(this){if(closed||latest.get(side)!=ticket)return;}
                        folders.remember("local".equals(side)?"local":(String)request.get("target"),path);
                    }
                }
                synchronized(this){
                    if(closed||latest.get(side)!=ticket)return;
                    pages.put(side,row);latest.remove(side);
                }
            });
        }catch(RejectedExecutionException full){latest.remove(side);throw busy();}
    }

    synchronized void pull(Map<String,Object> request,Pull worker)throws IOException{
        if(closed||pulls>=8)throw busy();
        pulls++;
        try{
            workers.execute(()->{
                String failure="";
                try{worker.run(request);}
                catch(Exception failed){failure=message(failed);}
                finally{synchronized(this){pulls--;if(!failure.isEmpty())error=failure;}}
            });
        }catch(RejectedExecutionException full){pulls--;throw busy();}
    }

    synchronized void drain(Map<String,Object> result,String submittingSide){
        // Keep a just-submitted page until the next poll, even for an immediate validation error.
        String next=pages.keySet().stream().filter(side->!side.equals(submittingSide)).findFirst().orElse(null);
        if(next!=null)result.put("browser",pages.remove(next));
        result.put("browserPending",!pages.isEmpty()||!latest.isEmpty()||pulls>0);
        if(!error.isEmpty()&&"".equals(result.get("error"))){result.put("error",error);error="";}
    }

    synchronized List<String> reserve(String peer,String address,List<String> paths,TransferInboxes.Destination folder)throws IOException{
        long now=clock.getAsLong();
        expire(now);
        if(closed||tickets.size()+paths.size()>FileTransfers.CAPACITY)throw busy();
        var names=new ArrayList<String>();
        for(String path:paths){
            var parsed=TransferPaths.parse(path);
            if(parsed.getFileName()==null)throw new IOException("请选择具体的文件或文件夹。");
            names.add(parsed.getFileName().toString());
        }
        var tokens=new ArrayList<String>();
        var batch=new Batch(now);
        for(String name:names){
            String token=UUID.randomUUID().toString();
            tickets.put(token,new ReturnPath(peer,address,name,folder,batch));
            tokens.add(token);
        }
        return tokens;
    }

    synchronized void release(List<String> tokens){tokens.forEach(tickets::remove);}
    private void expire(long now){tickets.values().removeIf(t->t.batch.expired(now));}

    synchronized ReturnPath pending(AccountDevices.Device peer,String name,String token,Map<String,Object> data)throws IOException{
        expire(clock.getAsLong());
        var item=tickets.get(token);
        if(item==null||!item.owns(peer)||!name.equals(item.name)||!"".equals(data.get("copy")))throw new IOException();
        return item;
    }

    // Do not consume a route while an old job is still cleaning up. Its
    // caller can then retry a signed start with the exact same token.
    synchronized boolean claim(String token,ReturnPath item){
        return item!=null&&!item.batch.expired(clock.getAsLong())&&tickets.remove(token,item);
    }

    synchronized Map<String,Object> failed(AccountDevices.Device peer,Map<String,Object> request)throws IOException{
        expire(clock.getAsLong());
        var token=request.get("returnToken");
        var item=tickets.get(token);
        if(item==null||!item.owns(peer))throw new IOException();
        tickets.remove(token);
        error="对方未能发送所选项目。请检查访问权限、敏感文件及链接。";
        return Map.of("status","ok");
    }

    @Override public synchronized void close(){
        closed=true;workers.shutdownNow();pages.clear();latest.clear();tickets.clear();
    }
}
