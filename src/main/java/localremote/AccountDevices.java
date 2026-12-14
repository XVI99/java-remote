package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Account-scoped device gossip. Only a directly authenticated peer can be marked online. */
final class AccountDevices {
    static final int LIMIT = 96;
    private static final long ONLINE_MILLIS = 25_000;
    // Keep up to a second page of deletion records. They do not take space
    // from live devices, and remain available to peers returning from offline.
    record Device(String id, String name, String address, int port, String certificate,
                  long seen, boolean removed, long revision, boolean host, boolean files) {
        Device(String id,String name,String address,int port,String certificate,long seen) {
            this(id,name,address,port,certificate,seen,false,0,true,true);
        }
        Device(String id,String name,String address,int port,String certificate,long seen,boolean removed,long revision) {
            this(id,name,address,port,certificate,seen,removed,revision,true,true);
        }
        Device updated(long time, boolean deleted, long version) {
            return new Device(id,name,address,port,certificate,time,deleted,version,host,files);
        }
        boolean sameEndpoint(Device other) {
            return other != null && other.address.equals(address) && other.port == port &&
                    other.certificate.equals(certificate) && other.files == files && other.host == host;
        }
        Map<String,Object> json() {
            return Map.of("id",id,"name",name,"address",address,"port",port,"certificate",certificate,
                    "seen",seen,"removed",removed,"revision",revision,"host",host,"files",files);
        }
    }
    private final Map<String,Device> devices=new LinkedHashMap<>();
    // Direct-only capabilities expire with presence. Never persist them or relay them through device gossip.
    private record Presence(long seen,String inbox,boolean tabletFiles,String share) {}
    private final Map<String,Presence> verified=new LinkedHashMap<>();
    private final Path file;
    private final String binding;
    private final SunshineSecretStore secrets;
    private final String self;
    private long nextSave;
    AccountDevices(Path root,String accountId,String self,SunshineSecretStore secrets)throws IOException{
        this.file=root.resolve("devices-"+accountId+".dpapi");this.binding="JRC-Devices-"+accountId;this.self=self;this.secrets=secrets;
        if(Files.exists(file)){
            if(!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(file)>196608)throw new IOException("设备列表记录无效。");
            byte[] plain=secrets.unprotect(Files.readAllBytes(file),binding);
            try{merge(Json.parse(new String(plain,StandardCharsets.UTF_8)),System.currentTimeMillis(),2*LIMIT);}
            finally{java.util.Arrays.fill(plain,(byte)0);}
        }
    }
    static boolean tailscale(String address){
        if(address==null||!address.matches("100\\.(?:0|[1-9]\\d{0,2})\\.(?:0|[1-9]\\d{0,2})\\.(?:0|[1-9]\\d{0,2})"))return false;
        String[] parts=address.split("\\.");return Integer.parseInt(parts[1])>=64&&Integer.parseInt(parts[1])<=127&&Integer.parseInt(parts[2])<=255&&Integer.parseInt(parts[3])<=255;
    }
    static Device parse(Object value,long now)throws IOException{
        if(!(value instanceof Map<?,?> row)||!(row.get("id") instanceof String id)||!id.matches("[a-f0-9-]{36}")
                ||!(row.get("name") instanceof String name)||name.isBlank()||name.getBytes(StandardCharsets.UTF_8).length>128||name.codePoints().anyMatch(Character::isISOControl)
                ||!(row.get("address") instanceof String address)||!tailscale(address)
                ||!(row.get("port") instanceof Long port)||port<1029||port>65514
                ||!(row.get("certificate") instanceof String certificate)||!certificate.matches("[a-f0-9]{64}")
                ||!(row.get("seen") instanceof Long seen)||seen<0||seen>=Long.MAX_VALUE-1)throw new IOException("账号设备信息无效。");
        try{UUID.fromString(id);}catch(IllegalArgumentException invalid){throw new IOException("账号设备标识无效。");}
        // Gossip timestamps order signed account records; they do not establish liveness.
        // Computers may have different wall clocks. Only direct() sets local online time.
        for (String field : List.of("removed","host","files")) {
            if (row.containsKey(field) && !(row.get(field) instanceof Boolean))
                throw new IOException("设备能力信息无效。");
        }
        if (row.containsKey("revision") && !(row.get("revision") instanceof Long))
            throw new IOException("设备列表版本无效。");
        long revision=row.get("revision") instanceof Long version?version:0;
        if(revision<0||revision>=Long.MAX_VALUE-1)throw new IOException("设备列表版本无效。");
        // Old iPad builds sent this fixed name/port, without a listening desktop.
        boolean legacyDesktop = !("iPad".equals(name) && port == 47989);
        boolean host=row.get("host") instanceof Boolean v?v:legacyDesktop;
        boolean files=row.get("files") instanceof Boolean v?v:legacyDesktop;
        return new Device(id,name,address,port.intValue(),certificate,seen,Boolean.TRUE.equals(row.get("removed")),revision,host,files);
    }
    synchronized void merge(Object values,long now)throws IOException {
        merge(values,now,LIMIT);
    }
    private void merge(Object values,long now,int limit)throws IOException {
        if (!(values instanceof List<?> rows) || rows.size()>limit) throw new IOException("账号设备列表无效。");
        var update=new ArrayList<Device>();
        for (Object value:rows) update.add(parse(value,now));
        // Apply deletions first, so a full registry can replace a device in one exchange.
        update.sort(java.util.Comparator.comparing(Device::removed).reversed());
        int active=activeCount();
        for (var device:update) {
            if (device.id().equals(self)) continue;
            var old=devices.get(device.id());
            if (old!=null && (device.revision()<old.revision() ||
                    (device.revision()==old.revision() && device.seen()<=old.seen()))) continue;
            boolean wasActive=old!=null && !old.removed();
            if (!device.removed() && !wasActive && active>=LIMIT) continue;
            if (device.removed() || !device.sameEndpoint(old)) verified.remove(device.id());
            if (device.removed() && wasActive) active--;
            if (!device.removed() && !wasActive) active++;
            devices.put(device.id(),device);
        }
        trimRemoved();
    }
    private int activeCount() {
        return (int)devices.values().stream().filter(d->!d.removed()).count();
    }
    private void trimRemoved() {
        if (devices.size()<=LIMIT) return;
        devices.values().stream().filter(Device::removed)
                .sorted(java.util.Comparator.comparingLong(Device::revision).reversed())
                .skip(LIMIT).map(Device::id).toList().forEach(devices::remove);
    }
    synchronized boolean direct(Device device,long now) {
        return direct(device,now,false);
    }
    synchronized boolean direct(Device device,long now,boolean restore) {
        return direct(device,now,restore,null);
    }
    synchronized boolean direct(Device device,long now,boolean restore,Object inbox) {
        return direct(device,now,restore,inbox,false);
    }
    synchronized boolean direct(Device device,long now,boolean restore,Object inbox,boolean tablet) {
        return direct(device,now,restore,inbox,tablet,null);
    }
    synchronized boolean direct(Device device,long now,boolean restore,Object inbox,boolean tablet,Object share) {
        if (device.id().equals(self) || device.removed()) return false;
        var old=devices.get(device.id());
        if (old!=null && old.removed() && !restore) return false;
        if ((old==null || old.removed()) && activeCount()>=LIMIT) return false;
        long revision=old==null?0:old.revision();
        if (old!=null && old.removed()) revision=Math.max(now,revision+1);
        // A reused Tailscale address does not authenticate a former device.
        verified.keySet().removeIf(id->!id.equals(device.id()) && devices.get(id).address().equals(device.address()));
        devices.put(device.id(),device.updated(now,false,revision));
        String approved=(device.files() || tablet) && inbox instanceof String token && (TransferInboxes.customToken(token)
                || TransferInboxes.DEFAULT.equals(token) || token.equals("unavailable")) ? token : "";
        boolean receiving=tablet && !device.host() && !device.files() && !approved.isEmpty();
        // An iPad share is a foreground lease for this peer only. It is never
        // persisted, forwarded in gossip, or returned to QML as a token.
        String lease=receiving && !approved.equals("unavailable") && share instanceof String uuid &&
                uuid.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") ? uuid : "";
        verified.put(device.id(),new Presence(now,approved,receiving,lease));
        return true;
    }
    synchronized List<Map<String,Object>> gossip() {
        // The v1 envelope permits 96 rows. Rotate a full registry so that
        // deletions as well as current devices propagate to older clients.
        var rows=new ArrayList<>(devices.values());
        if (rows.size()>LIMIT) java.util.Collections.rotate(rows,-(int)((System.currentTimeMillis()/10000*47)%rows.size()));
        return rows.stream().limit(LIMIT).map(Device::json).toList();
    }
    private boolean online(String id,long now) {
        var last=verified.get(id);
        if (last==null) return false;
        if (now>=last.seen() && now-last.seen()<ONLINE_MILLIS) return true;
        verified.remove(id);
        return false;
    }
    synchronized List<Map<String,Object>> view(long now) {
        return devices.values().stream().filter(d->!d.removed()).map(device->{
            Map<String,Object> row=new LinkedHashMap<>(device.json());
            boolean live=online(device.id(),now);
            row.put("online",live);
            if (live) {
                var presence=verified.get(device.id());
                var token=presence.inbox();
                if (presence.tabletFiles()) row.put("tabletFiles",true);
                if (!presence.share().isEmpty()) row.put("tabletShare",true);
                if (!token.isEmpty()) row.put("fileInbox",token);
            }
            return row;
        }).toList();
    }
    synchronized void forget(String id)throws IOException {
        var old=devices.get(id);
        if (old==null || old.removed()) return;
        long now=System.currentTimeMillis();
        devices.put(id,old.updated(now,true,Math.max(now,old.revision()+1)));
        verified.remove(id);
        trimRemoved();
        save();
    }
    synchronized List<String> addresses() {
        return devices.values().stream().filter(d->!d.removed()).map(Device::address).distinct().toList();
    }
    synchronized Device byAddress(String address) {
        Device match=null;
        for (var d:devices.values()) {
            if (d.removed() || !d.address().equals(address)) continue;
            if (verified.containsKey(d.id())) return d;
            if (match==null || d.seen()>match.seen()) match=d;
        }
        return match;
    }
    synchronized boolean authenticated(String id, String address, long now) {
        var device=devices.get(id);
        return device!=null && !device.removed() && device.address().equals(address) && online(id,now);
    }
    // After a restart the stored device record may already exist while
    // direct presence still requires a fresh, signed two-way exchange.
    static final class TransferPending extends IOException {
        TransferPending(){super("正在等待设备重新验证上线。");}
    }
    static final class TransferDenied extends IOException {
        TransferDenied(String reason){super(reason);}
    }
    synchronized void retainTabletReceivers(java.util.Set<String> paired){
        verified.replaceAll((id,presence)->{
            if(!presence.tabletFiles())return presence;
            var device=devices.get(id);
            return device!=null && paired.contains(device.certificate()) ? presence : new Presence(presence.seen(),"",false,"");
        });
    }
    synchronized String tabletShare(Device sender,long now)throws IOException{
        tabletInbox(sender,now);
        String share=verified.get(sender.id()).share();
        if(share.isEmpty())throw new TransferDenied("请在 iPad 收件箱中将目录共享给此电脑。");
        return share;
    }
    synchronized String tabletInbox(Device sender,long now)throws IOException{
        var device=fileSource(sender.address(),sender.id(),now);
        var presence=verified.get(device.id());
        if(!device.certificate().equals(sender.certificate())||!presence.tabletFiles())
            throw new TransferDenied("请保持已配对 iPad 应用在前台运行。");
        return presence.inbox();
    }
    synchronized Device transferPeer(String address,String id,long now)throws IOException {
        var device=fileSource(address,id,now);
        if (!device.files()) throw new TransferDenied("对方设备未提供文件接收服务。");
        return device;
    }
    // Tablets use a foreground pull queue and never expose a file listener.
    synchronized Device fileSource(String address,String id,long now)throws IOException {
        var device=devices.get(id);
        if (!authenticated(id,address,now)) {
            if (device!=null && !device.removed() && device.files() && device.address().equals(address))
                throw new TransferPending();
            throw new TransferDenied("需要已验证的在线账号设备。");
        }
        return device;
    }
    synchronized void save()throws IOException{
        byte[] plain=Json.stringify(devices.values().stream().map(Device::json).toList()).getBytes(StandardCharsets.UTF_8),encrypted=null;
        Path temporary=file.resolveSibling(".devices-"+UUID.randomUUID()+".tmp");
        try{
            encrypted=secrets.protect(plain,binding);Files.write(temporary,encrypted,java.nio.file.StandardOpenOption.CREATE_NEW);
            SunshineManagedProfile.secureNew(temporary);Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temporary);java.util.Arrays.fill(plain,(byte)0);if(encrypted!=null)java.util.Arrays.fill(encrypted,(byte)0);}
    }
    synchronized void saveIfDue()throws IOException{
        long now=System.currentTimeMillis();if(now<nextSave)return;
        save();nextSave=now+30_000;
    }
}
