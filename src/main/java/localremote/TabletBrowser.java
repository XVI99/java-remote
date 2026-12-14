package localremote;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The tablet has no listening port. Its foreground, authenticated queue poll
 * picks up a request for one directory page or one file from a shared folder.
 * A lease belongs to one tablet, one paired desktop and one foreground share.
 * The Windows save location never crosses the network.
 */
final class TabletBrowser implements AutoCloseable {
    private static final int MAX_PAGE=32;
    private final Map<String,Request> pending=new HashMap<>();
    private final Supplier<AccountPeers> channel;
    private final TransferInboxes folders;
    private boolean closed;

    TabletBrowser(Supplier<AccountPeers> channel,TransferInboxes folders){
        this.channel=channel;
        this.folders=folders;
    }

    private static final class Request {
        final String id=UUID.randomUUID().toString(),attempt=UUID.randomUUID().toString();
        final AccountDevices.Device owner;
        final String share,path,inbox;
        final int offset;
        final TransferInboxes.Destination destination;
        final CompletableFuture<Map<String,Object>> response=new CompletableFuture<>();
        boolean presented;
        Request(AccountDevices.Device owner,String share,String path,int offset,
                String inbox,TransferInboxes.Destination destination){
            this.owner=owner;
            this.share=share;
            this.path=path;
            this.offset=offset;
            this.inbox=inbox;
            this.destination=destination;
        }
        boolean owns(AccountDevices.Device device){
            return owner.id().equals(device.id()) && owner.certificate().equals(device.certificate()) &&
                    owner.address().equals(device.address());
        }
    }

    static String path(Object value)throws IOException{
        if(!(value instanceof String s) || !s.startsWith("/") || s.length()>4096 || s.indexOf('\\')>=0 ||
                s.chars().anyMatch(Character::isISOControl))throw new IOException("iPad 共享路径无效。");
        if(!s.equals("/"))for(String part:s.substring(1).split("/",-1))
            if(part.isEmpty()||part.startsWith(".")||part.length()>255)
                throw new IOException("请选择共享目录中的可见文件。");
        return s;
    }

    private String lease(AccountDevices.Device device)throws IOException{
        var service=channel.get();
        if(service==null)throw new AccountPeers.FileUnavailable();
        return service.tabletShare(device);
    }

    Map<String,Object> browse(AccountPeers.FileDestination target,Map<String,Object> request)throws IOException{
        var value=request.getOrDefault("path","");
        String path=path("".equals(value)?"/":value);
        if(!(request.getOrDefault("offset",0L) instanceof Number offset) || offset.longValue()<0 ||
                offset.longValue()>1_000_000 || offset.doubleValue()!=offset.longValue())
            throw new IOException("目录页无效。");
        return submit(new Request(target.tablet(),lease(target.tablet()),path,offset.intValue(),"",null));
    }

    void pull(AccountPeers.FileDestination target,Map<String,Object> request)throws IOException{
        if(!(request.get("paths") instanceof List<?> paths)||paths.size()!=1)
            throw new IOException("请一次选择一个 iPad 文件。");
        String path=path(paths.get(0));
        TransferStorage.validateFile(path.substring(path.lastIndexOf('/')+1));
        String folder=TransferBrowser.destination(request);
        String inbox=folders.advertised();
        var location=folder.isEmpty()?folders.resolve(inbox):TransferInboxes.selectPath(folder);
        if(inbox.equals("unavailable"))inbox=TransferInboxes.DEFAULT;
        submit(new Request(target.tablet(),lease(target.tablet()),path,0,inbox,location));
    }

    // Only the browser worker waits. Never block polling, pairing, or video input.
    private Map<String,Object> submit(Request request)throws IOException{
        synchronized(this){
            if(closed || pending.size()>=8)throw new IOException("文件浏览暂不可用。");
            for(var old:pending.values())if(old.owns(request.owner) &&
                    (old.destination==null)==(request.destination==null))
                throw new IOException("请等待 iPad 完成上一个请求。");
            pending.put(request.id,request);
        }
        try{
            var result=request.response.get(15,TimeUnit.SECONDS);
            if(!request.share.equals(lease(request.owner)))throw new IOException("iPad 共享已更改。");
            return result;
        }catch(InterruptedException stopped){
            Thread.currentThread().interrupt();
            throw new IOException("已停止浏览。");
        }catch(TimeoutException timeout){
            throw new IOException("iPad 未响应，请等待当前传输完成，并确认应用在前台且仍在共享。");
        }catch(ExecutionException failure){
            throw new IOException("iPad 共享已停止或该项目不可用。");
        }finally{
            synchronized(this){pending.remove(request.id);}
        }
    }

    synchronized Map<String,Object> poll(AccountDevices.Device device){
        for(var req:pending.values()){
            if(!req.owns(device)||req.response.isDone())continue;
            try{
                if(!req.share.equals(lease(device)))throw new IOException();
            }catch(IOException revoked){req.response.completeExceptionally(revoked);continue;}
            req.presented=true;
            if(req.destination==null)return Map.of("status","directory","id",req.id,"attempt",req.attempt,
                    "share",req.share,"path",req.path,"offset",req.offset);
            return Map.of("status","requestFile","id",req.id,"attempt",req.attempt,
                    "share",req.share,"path",req.path,"inbox",req.inbox);
        }
        return null;
    }

    private Request match(AccountDevices.Device device,Map<String,Object> data)throws IOException{
        var req=pending.get(data.get("id"));
        if(closed || req==null || !req.presented || req.response.isDone() || !req.owns(device) ||
                !req.attempt.equals(data.get("attempt")) || !req.share.equals(data.get("share")) ||
                !req.share.equals(lease(device)))throw new IOException();
        return req;
    }

    synchronized Map<String,Object> reply(AccountDevices.Device device,Map<String,Object> data)throws IOException{
        var req=match(device,data);
        if(data.containsKey("error") && !"".equals(data.get("error"))){
            req.response.completeExceptionally(new IOException());
        }else{
            if(req.destination!=null)throw new IOException();
            req.response.complete(page(req.path,req.offset,data));
        }
        return Map.of("status","ok");
    }

    static Map<String,Object> page(String folder,int offset,Map<String,Object> data)throws IOException{
        if(!folder.equals(data.get("path")) || !Long.valueOf(offset).equals(data.get("offset")) ||
                !(data.get("more") instanceof Boolean more) || !(data.get("entries") instanceof List<?> rows) ||
                rows.size()>MAX_PAGE || (more && rows.isEmpty()))throw new IOException();
        var entries=new ArrayList<Map<String,Object>>();
        var unique=new HashSet<String>();
        String base=folder.equals("/")?"/":folder+"/";
        for(Object entry:rows){
            if(!(entry instanceof Map<?,?> row) || !(row.get("name") instanceof String name) ||
                    name.contains("/") || !unique.add(name) || !path(row.get("path")).equals(base+name) ||
                    !(row.get("directory") instanceof Boolean directory) || !(row.get("size") instanceof Long size)
                    || size<0 || size>9_007_199_254_740_991L)throw new IOException();
            entries.add(Map.of("name",name,"path",base+name,"directory",directory,"size",size));
        }
        int last=folder.lastIndexOf('/');
        return Map.of("path",folder,"parent",last<=0?"/":folder.substring(0,last),
                "offset",offset,"more",more,"entries",entries);
    }

    synchronized TransferInboxes.Destination claim(AccountDevices.Device device,Map<String,Object> data)throws IOException{
        var req=match(device,data);
        if(req.destination==null || !req.inbox.equals(data.get("inbox")) ||
                !req.path.substring(req.path.lastIndexOf('/')+1).equals(data.get("name")) ||
                !req.response.complete(Map.of()))throw new IOException();
        return req.destination;
    }

    synchronized void retain(java.util.Set<String> certificates){
        for(var req:pending.values())if(!certificates.contains(req.owner.certificate()))
            req.response.completeExceptionally(new IOException());
    }
    @Override public synchronized void close(){
        closed=true;
        retain(java.util.Set.of());
        pending.clear();
    }
}
