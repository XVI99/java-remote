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
    record Device(String id,String name,String address,int port,String certificate,long seen,boolean removed,long revision) {
        Device(String id,String name,String address,int port,String certificate,long seen){this(id,name,address,port,certificate,seen,false,0);}
        Map<String,Object> json(){return Map.of("id",id,"name",name,"address",address,"port",port,"certificate",certificate,"seen",seen,"removed",removed,"revision",revision);}
    }
    private final Map<String,Device> devices=new LinkedHashMap<>();
    private final Map<String,Long> verified=new LinkedHashMap<>();
    private final Path file;
    private final String binding;
    private final SunshineSecretStore secrets;
    private final String self;
    private long nextSave;
    AccountDevices(Path root,String accountId,String self,SunshineSecretStore secrets)throws IOException{
        this.file=root.resolve("devices-"+accountId+".dpapi");this.binding="JRC-Devices-"+accountId;this.self=self;this.secrets=secrets;
        if(Files.exists(file)){
            if(!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(file)>65536)throw new IOException("设备列表记录无效。");
            byte[] plain=secrets.unprotect(Files.readAllBytes(file),binding);
            try{merge(Json.parse(new String(plain,StandardCharsets.UTF_8)),System.currentTimeMillis());}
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
        long revision=row.get("revision") instanceof Long version?version:0;
        if(revision<0||revision>=Long.MAX_VALUE-1)throw new IOException("设备列表版本无效。");
        return new Device(id,name,address,port.intValue(),certificate,seen,Boolean.TRUE.equals(row.get("removed")),revision);
    }
    synchronized void merge(Object values,long now)throws IOException{
        if(!(values instanceof List<?> rows)||rows.size()>96)throw new IOException("账号设备列表无效。");
        // Validate the entire update before changing local state.
        var update=new ArrayList<Device>();for(var value:rows)update.add(parse(value,now));
        for(var device:update){
            if(device.id().equals(self))continue;
            var old=devices.get(device.id());
            if((old==null&&devices.size()<96)||(old!=null&&(device.revision()>old.revision()||
                    (device.revision()==old.revision()&&device.seen()>old.seen()))))devices.put(device.id(),device);
        }
    }
    synchronized void direct(Device device,long now){
        if(device.id().equals(self))return;
        var old=devices.get(device.id());if(old!=null&&old.removed())return;
        if(devices.size()<96||devices.containsKey(device.id())){
            devices.put(device.id(),new Device(device.id(),device.name(),device.address(),device.port(),device.certificate(),now,false,old==null?0:old.revision()));verified.put(device.id(),now);
        }
    }
    synchronized List<Map<String,Object>> gossip(){return devices.values().stream().map(Device::json).toList();}
    synchronized List<Map<String,Object>> view(long now){
        return devices.values().stream().filter(device->!device.removed()).map(device->{var row=new LinkedHashMap<>(device.json());row.put("online",now-verified.getOrDefault(device.id(),0L)<25_000);return (Map<String,Object>)row;}).toList();
    }
    synchronized void forget(String id)throws IOException{
        var old=devices.get(id);if(old==null)return;
        long now=System.currentTimeMillis();devices.put(id,new Device(old.id(),old.name(),old.address(),old.port(),old.certificate(),now,true,Math.max(now,old.revision()+1)));verified.remove(id);save();
    }
    synchronized void restore(String address){
        long now=System.currentTimeMillis();devices.replaceAll((id,old)->old.removed()&&old.address().equals(address)?
                new Device(old.id(),old.name(),old.address(),old.port(),old.certificate(),now,false,Math.max(now,old.revision()+1)):old);
    }
    synchronized List<String> addresses(){return devices.values().stream().map(Device::address).distinct().toList();}
    synchronized Device byAddress(String address){return devices.values().stream().filter(d->d.address().equals(address)).findFirst().orElse(null);}
    synchronized void save()throws IOException{
        byte[] plain=Json.stringify(gossip()).getBytes(StandardCharsets.UTF_8),encrypted=null;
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
