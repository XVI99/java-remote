package localremote;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A signed portable Windows release carried over the authenticated account connection.
 * The peer supplies neither a filename nor a command. Nothing is launched or installed on discovery. */
final class DeviceUpdates implements AutoCloseable {
    static final int BLOCK=256*1024;
    record Release(String version,long length,String digest,String signature) {
        byte[] body() {
            return ("giantsRemote-windows-x64-v1|"+version+"|"+length+"|"+digest).getBytes(StandardCharsets.US_ASCII);
        }
        Map<String,Object> json(){return Map.of("version",version,"length",length,"digest",digest,"signature",signature);}
        String label(){return version.substring(0,4)+"."+version.substring(4,6)+"."+version.substring(6,8)+" · "
                +version.substring(8,10)+":"+version.substring(10,12)+":"+version.substring(12)+" UTC";}
        static Release verify(Object raw,PublicKey key) {
            if (!(raw instanceof Map<?,?> map) || !(map.get("version") instanceof String version)
                    || !version.matches("[0-9]{14}") || !(map.get("length") instanceof Long length)
                    || length<1 || length>512L*1024*1024 || !(map.get("digest") instanceof String hash)
                    || !hash.matches("[a-f0-9]{64}") || !(map.get("signature") instanceof String sig) || sig.length()>1024) return null;
            try {
                var release=new Release(version,length,hash,sig);
                var verifier=Signature.getInstance("SHA256withRSA");
                verifier.initVerify(key);
                verifier.update(release.body());
                return verifier.verify(Base64.getDecoder().decode(sig))?release:null;
            } catch(GeneralSecurityException|IllegalArgumentException invalid){return null;}
        }
    }
    private record Offer(Release release,String remote,long seen) {}
    private final Path portable, publication;
    private final String original,current;
    private final PublicKey key;
    private Offer offer;
    private long nextPoll;
    private record Package(Release release,Path path) {}
    private volatile Package published;
    private long checkingUntil;
    private boolean refreshing;
    private boolean invalidPublication;
    private volatile boolean closed,installed;
    private boolean downloading;
    private volatile int percent;
    private String message="";
    private final java.util.concurrent.ExecutorService worker=
            java.util.concurrent.Executors.newSingleThreadExecutor(WorkerBridge.daemon("device-update"));

    DeviceUpdates(Path portable,Path publication,String original,String current,PublicKey key) {
        this.portable=portable;this.publication=publication;this.original=original;this.current=current;this.key=key;
    }
    static DeviceUpdates load() {
        try(var config=DeviceUpdates.class.getResourceAsStream("/windows-update.json")) {
            if(config==null)return null;
            var metadata=Json.object(new String(config.readAllBytes(),StandardCharsets.UTF_8));
            String version=(String)metadata.get("version");
            var key=KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(
                    Base64.getDecoder().decode((String)metadata.get("key"))));
            var path=Path.of(System.getenv("GIANTSREMOTE_PORTABLE"));
            String hash=System.getenv("GIANTSREMOTE_ORIGINAL");
            if(!version.matches("[0-9]{14}")||!hash.matches("[a-f0-9]{64}")||!path.isAbsolute()
                    ||path.toString().startsWith("\\\\")||!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe")
                    ||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||!path.toRealPath().equals(path))return null;
            return new DeviceUpdates(path,Path.of(System.getenv("LOCALAPPDATA"),"JavaRemote","updates","windows.json"),
                    hash,version,key);
        } catch(Exception unavailable){return null;}
    }
    private Release readManifest(Path path)throws IOException {
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>4096)return null;
        return Release.verify(Json.object(Files.readString(path)),key);
    }
    private static boolean matches(Path path,Release entry)throws IOException {
        return Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)&&path.toRealPath().equals(path)
                &&Files.size(path)==entry.length()&&SunshineManagedProfile.digest(path).equals(entry.digest());
    }
    synchronized void checkNow(){
        if(closed || downloading || installed)return;
        checkingUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        nextPoll=0;
        message="";
        refresh();
    }
    synchronized void refresh() {
        long now=System.nanoTime();
        if(closed||refreshing||downloading||now-nextPoll<0&&nextPoll!=0)return;
        nextPoll=now+TimeUnit.SECONDS.toNanos(10);
        refreshing=true;
        worker.execute(()->{
            Package found=null;
            boolean present=Files.exists(publication,LinkOption.NOFOLLOW_LINKS);
            try {
                var entry=readManifest(publication);
                var last=published;
                if(entry!=null){
                    // The publisher may have started another copy of the portable
                    // app. A build stages its signed bytes independently of that copy.
                    var cache=publication.resolveSibling("windows.payload");
                    if(last!=null && last.release().equals(entry) && Files.isRegularFile(last.path(),LinkOption.NOFOLLOW_LINKS)
                            && Files.size(last.path())==entry.length())found=last;
                    else if(matches(cache,entry))found=new Package(entry,cache);
                    else if(matches(portable,entry))found=new Package(entry,portable);
                }
            }catch(Exception unavailable){ /* A malformed manifest is never a source. */ }
            synchronized(this){
                refreshing=false;
                if(closed)return;
                published=found;
                invalidPublication=present&&found==null;
                if(offer!=null && offer.remote()==null && found==null)offer=null;
                if(found!=null && !installed)consider(null,found.release());
            }
        });
    }
    void advertise(Map<String,Object> envelope) {
        var source=published;
        if(!closed&&source!=null)envelope.put("windowsRelease",source.release().json());
    }
    synchronized void observe(String remote,Object raw) {
        if(closed||installed||raw==null)return;
        consider(remote,Release.verify(raw,key));
    }
    private void consider(String remote,Release release){
        long now=System.nanoTime();
        if(remote!=null && offer!=null && offer.remote()==null && offer.release().equals(release))return;
        if(release!=null && release.version().compareTo(current)>0 && (offer==null
                ||now-offer.seen()>TimeUnit.SECONDS.toNanos(30)||release.version().compareTo(offer.release().version())>=0)){
            if(offer==null||!release.equals(offer.release()))message="";
            offer=new Offer(release,remote,now);
        }
    }
    Map<String,Object> chunk(Map<String,Object> request)throws IOException{
        var source=published;
        if(source==null)return Map.of();
        var release=source.release();
        if(closed||!release.digest().equals(request.get("digest"))||
                !(request.get("offset") instanceof Long pos)||pos<0||pos>=release.length()||pos%BLOCK!=0)return Map.of();
        byte[] data=new byte[(int)Math.min(BLOCK,release.length()-pos)];
        try(var input=FileChannel.open(source.path(),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            if(input.size()!=release.length())return Map.of();
            input.position(pos);
            ByteBuffer block=ByteBuffer.wrap(data);
            while(block.hasRemaining())if(input.read(block)<0)return Map.of();
        }
        return Map.of("block",Base64.getEncoder().encodeToString(data));
    }
    synchronized Map<String,Object> view() {
        if(!downloading&&offer!=null&&System.nanoTime()-offer.seen()>TimeUnit.SECONDS.toNanos(30))offer=null;
        var state=new HashMap<String,Object>();
        state.put("current",new Release(current,0,"","").label());
        state.put("busy",downloading);state.put("installed",installed);state.put("percent",percent);
        boolean checking=!installed&&!downloading&&offer==null&&System.nanoTime()-checkingUntil<0;
        state.put("checking",checking);
        state.put("local",offer!=null && offer.remote()==null);
        if(offer!=null&&!installed) {
            state.put("digest",offer.release().digest());state.put("version",offer.release().label());
        }
        state.put("message",downloading?"正在下载并验证更新 · "+percent+"%":!message.isEmpty()?message:
                checking?"正在检查本机和同账号设备的更新…":
                offer==null&&invalidPublication?"发布包缺失或签名不匹配，请检查发布文件。":
                offer==null&&published!=null&&published.release().version().equals(current)?"已是最新发布版本。本机可向同账号设备提供更新。":
                offer==null?"暂未发现更新。请确认发布电脑已打开 giantsRemote 并连接 Tailscale。":
                "已验证版本签名 · "+((offer.release().length()+1048575)/1048576)+" MB");
        return state;
    }

    interface Fetch { String block(String remote,String digest,long offset)throws IOException; }
    synchronized void confirm(String digest,Fetch fetch)throws IOException {
        var pending=offer;
        if(closed||installed||downloading||pending==null||!pending.release().digest().equals(digest)||
                System.nanoTime()-pending.seen()>TimeUnit.SECONDS.toNanos(30))
            throw new IOException("更新信息已变化，请重新确认。");
        downloading=true;percent=0;
        worker.execute(()->{
            boolean done=false;
            try {download(pending,fetch);done=true;}
            catch(Exception ignored){ /* Never send paths or details from the file system to the UI. */ }
            finally { synchronized(this) {
                downloading=false;
                message=done?"新版已就绪，重启后生效。":
                        "更新未完成。请检查发布电脑是否在线、当前文件是否可写，然后重试。";
            }}
        });
    }
    private Path receipt(){return publication.resolveSibling("installed.json");}
    private void saveReceipt(Release release)throws IOException{
        Files.createDirectories(publication.getParent());
        Path temp=Files.createTempFile(publication.getParent(),"receipt-",".tmp");
        try{
            Files.writeString(temp,Json.stringify(release.json()),StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            Files.move(temp,receipt(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(temp);}
    }
    // Only relaunch the original portable path, never a path supplied by a peer.
    Path verifiedRestart()throws IOException{
        var release=readManifest(receipt());
        if(release==null || release.version().compareTo(current)<=0 || !matches(portable,release))
            throw new IOException("更新文件未通过校验，已停止自动重启。");
        return portable;
    }
    private void download(Offer pending,Fetch fetch)throws IOException{
        var release=pending.release();
        // A build may have already replaced the launcher while this version
        // is still running. Confirming it needs no fetch and no second write.
        if(matches(portable,release)){
            synchronized(this){
                if(closed)throw new IOException();
                saveReceipt(release);
                installed=true;percent=100;
            }
            return;
        }
        var source=published;
        boolean local=pending.remote()==null;
        if(local&&(source==null||!source.release().equals(release)))throw new IOException();
        Path stage=Files.createTempFile(portable.getParent(),".giantsRemote-",".part");
        try{
            if(local){
                try(var in=Files.newInputStream(source.path(),LinkOption.NOFOLLOW_LINKS);
                    var out=Files.newOutputStream(stage,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
                    if(in.transferTo(out)!=release.length())throw new IOException();
                }
            } else try(var out=Files.newOutputStream(stage,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
                for(long pos=0;pos<release.length();pos+=BLOCK){
                    if(closed||Thread.currentThread().isInterrupted())throw new IOException();
                    var data=Base64.getDecoder().decode(fetch.block(pending.remote(),release.digest(),pos));
                    if(data.length!=Math.min(BLOCK,release.length()-pos))throw new IOException();
                    out.write(data);percent=(int)((pos+data.length)*99/release.length());
                }
            }
            if(!matches(stage,release)||!SunshineManagedProfile.digest(portable).equals(original))throw new IOException();
            synchronized(this) {
                if(closed||!portable.toRealPath().equals(portable))throw new IOException();
                saveReceipt(release);
                Files.move(stage,portable,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
                installed=true;percent=100;
            }
        }finally{Files.deleteIfExists(stage);}
    }
    @Override public synchronized void close(){closed=true;offer=null;published=null;worker.shutdownNow();}
}
