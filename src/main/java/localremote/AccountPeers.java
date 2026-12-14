package localremote;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Private Tailscale-only account discovery. No public registration service or web UI. */
final class AccountPeers implements AutoCloseable {
    record PairIntent(String address,String certificate,String pin,long expires,String deviceId,String name) {}
    private final UserAccount account;
    private final AccountPeerProtocol protocol;
    // Independent workers and replay window keep bulk traffic out of pairing and discovery.
    private final AccountPeerProtocol fileProtocol;
    private final ThreadPoolExecutor fileRequests=new ThreadPoolExecutor(3,3,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),WorkerBridge.daemon("account-file-http"),new ThreadPoolExecutor.AbortPolicy());
    private volatile FileTransfers transfers;
    // The viewing certificate differs from the Sunshine server certificate in Device.
    private final FileControlProof fileIdentity=new FileControlProof();
    Map<String,String> fileChallenges(){return fileIdentity.challenges();}
    void fileProof(String target,Map<String,Object> proof)throws IOException{
        fileIdentity.accept(target,proof);
    }
    private volatile String controlClient="";
    void controlClient(String fingerprint){
        controlClient=fingerprint!=null&&fingerprint.matches("[a-f0-9]{64}")?fingerprint:"";
    }
    static final String PAIR_MESSAGE="请先在工作台连接此设备，确认已配对并且双方在线后重试。";
    private static final class FileAnnouncementPending extends IOException {}
    static final class FilePairRequired extends IOException {
        final boolean firstConnection;
        FilePairRequired(){this(false);}
        FilePairRequired(boolean firstConnection){super(PAIR_MESSAGE);this.firstConnection=firstConnection;}
    }
    // A failed path check, stale admin snapshot, disabled client or a
    // revocation must not produce an automatic first-pairing invitation.
    private final java.util.Set<String> seenControlClients=new java.util.HashSet<>();
    private volatile ControlPairHistory controlHistory;
    void controlHistory(ControlPairHistory history){controlHistory=history;}
    private long pairCheckedAt=-1;
    private synchronized boolean firstControlPair(String fingerprint,String deviceId)throws IOException{
        long now=clock.millis();
        var history=controlHistory;
        return self.host()&&self.files()&&pairCheckedAt>=0&&now>=pairCheckedAt&&now-pairCheckedAt<=15_000&&
                fingerprint.matches("[a-f0-9]{64}")&&seenControlClients.size()<4096&&!seenControlClients.contains(fingerprint)&&
                (history==null||history.first(fingerprint,deviceId));
    }
    record FileAccess(AccountPeers owner,AccountDevices.Device device,String fingerprint){
        void check()throws IOException{
            var allowed=owner.pairedSenders;
            long now=owner.clock.millis();
            if(owner.closed||!owner.self.host()||!owner.self.files()||allowed==null ||
                    now<allowed.checkedAt()||now-allowed.checkedAt()>15_000||
                    !allowed.fingerprints().contains(fingerprint))throw new FilePairRequired();
            try{
                var live=owner.devices.fileSource(device.address(),device.id(),now);
                if(!live.sameEndpoint(device))throw new FilePairRequired();
                if(!live.files())owner.devices.tabletInbox(live,now);
            }catch(IOException expired){throw new FilePairRequired();}
        }
    }
    FileAccess authorizeFiles(AccountDevices.Device device,Map<String,Object> request)throws IOException{
        String origin=device.files()?request.get("controlClient") instanceof String value?value:"":device.certificate();
        if(device.files()==tabletIdentity(device) || !device.files()&&!pairedTablet(device))throw new FilePairRequired();
        if(device.files() && "browse".equals(request.get("op")) && request.containsKey("fileEpoch") &&
                !fileIdentity.challenge(device).equals(request.get("fileEpoch")))throw new FileControlProof.Pending();
        try{fileIdentity.check(device,origin,request);}
        catch(IOException invalid){throw new FilePairRequired();}
        if("browse".equals(request.get("op"))&&device.files()&&firstControlPair(origin,device.id())){
            if(!device.host())throw new FileAnnouncementPending();
            throw new FilePairRequired(true);
        }
        var access=new FileAccess(this,device,origin);
        access.check();
        return access;
    }
    private static boolean selection(Map<String,Object> request){
        String op=String.valueOf(request.get("op"));
        return op.equals("copy")||op.equals("browse")||op.equals("pull")&&request.containsKey("paths")
                ||op.equals("start")&&request.get("destination") instanceof String path&&!path.isEmpty();
    }
    private record PairedSenders(java.util.Set<String> fingerprints,long checkedAt) {}
    private volatile PairedSenders pairedSenders;
    synchronized void pairedSenders(java.util.List<SunshineAdminClient.Client> clients) {
        for(var client:clients)if(client.fingerprint().length()==64&&seenControlClients.size()<4096)
            seenControlClients.add(client.fingerprint());
        var fingerprints=clients.stream().filter(SunshineAdminClient.Client::enabled)
                .map(SunshineAdminClient.Client::fingerprint).filter(s->s.length()==64)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        long now=clock.millis();
        pairCheckedAt=now;
        var previous=pairedSenders;
        var retained=previous==null || now<previous.checkedAt() || now-previous.checkedAt()>15_000
                ? java.util.Set.<String>of() : fingerprints;
        pairedSenders=fingerprints.isEmpty()?null:new PairedSenders(fingerprints,now);
        devices.retainTabletReceivers(retained);
        var manager=transfers;
        if(manager!=null)manager.retainTablets(retained);
    }
    private record TabletIdentity(String fingerprint,String id) {}
    private volatile TabletIdentity lastIdentity;
    private boolean tabletIdentity(AccountDevices.Device sender)throws IOException {
        // Hot path: reuse only the account-scoped identity for this exact
        // fingerprint. Never cache online, approval or revocation decisions.
        var identity=lastIdentity;
        if(identity==null || !identity.fingerprint().equals(sender.certificate())){
            var id=java.util.HexFormat.of().formatHex(account.sign("ipad-device-v1",
                    sender.certificate().getBytes(StandardCharsets.US_ASCII)),0,16);
            identity=new TabletIdentity(sender.certificate(),id);
            lastIdentity=identity;
        }
        return sender.id().replace("-","").equals(identity.id());
    }
    @FunctionalInterface interface ScreenRequest {String open(ScreenAccess access)throws IOException;}
    private volatile ScreenRequest screenRequest;
    void screenRequest(ScreenRequest handler){screenRequest=handler;}

    record ScreenAccess(AccountPeers owner, AccountDevices.Device tablet){
        void check()throws IOException{
            var current=owner.devices.fileSource(tablet.address(),tablet.id(),owner.clock.millis());
            if(owner.closed||!current.sameEndpoint(tablet)||!owner.pairedTablet(current)||
                    !owner.tabletIdentity(current))throw new IOException();
        }
    }

    private String receiveScreen(String source,Map<String,Object> request)throws IOException{
        var handler=screenRequest;
        if(handler==null||!source.equals(request.get("source"))||!self.id().equals(request.get("target"))
                ||!(request.get("sender") instanceof String sender))throw new IOException();
        var tablet=devices.fileSource(source,sender,clock.millis());
        var access=new ScreenAccess(this,tablet);
        access.check();
        fileIdentity.checkScreen(tablet,request);
        return handler.open(access);
    }

    private boolean pairedTablet(AccountDevices.Device sender){
        var allowed=pairedSenders;
        if(allowed==null||sender.host()||sender.files()||!self.host()||!self.files()||
                !allowed.fingerprints().contains(sender.certificate()))return false;
        long age=clock.millis()-allowed.checkedAt();
        return age>=0 && age<=15_000;
    }
    static final class FileUnavailable extends IOException {
        FileUnavailable(){super("请等待 Tailscale 和文件服务重新上线。");}
    }
    // Only a signed response from the same endpoint advertising a file inbox
    // without a browsing challenge qualifies. Never downgrade a denied read.
    static final class InboxOnly extends IOException {
        InboxOnly(){super("可以直接发送到对方收件目录。");}
    }
    static final class FileVersionException extends IOException {
        FileVersionException(){super("对方未提供兼容的文件传输接口。");}
    }
    private final AccountDevices devices;
    private volatile AccountDevices.Device self;
    private final HttpServer server;
    private final java.time.Clock clock;
    private final java.util.function.Function<String,InetSocketAddress> routes;
    private final java.util.function.Function<InetAddress,String> sources;
    private final ThreadPoolExecutor requests=new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),WorkerBridge.daemon("account-peer-http"),new ThreadPoolExecutor.AbortPolicy());
    // New candidates can be online in Tailscale while this app is closed.
    // Their connect timeouts must not starve established peers' heartbeats.
    private final ThreadPoolExecutor candidatesPool=new ThreadPoolExecutor(3,3,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256),WorkerBridge.daemon("account-first-contact"),new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor scan=new ThreadPoolExecutor(4,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(256),WorkerBridge.daemon("account-peer-scan"),new ThreadPoolExecutor.AbortPolicy());
    private final java.util.Set<String> inFlight=ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean enumerating=new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<String,PairIntent> intents=new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor deadlines=new java.util.concurrent.ScheduledThreadPoolExecutor(1,WorkerBridge.daemon("account-peer-deadline"));
    private volatile boolean closed;
    private volatile long nextScan;
    AccountPeers(UserAccount account,AccountDevices devices,AccountDevices.Device self)throws IOException{
        this(account,devices,self,java.time.Clock.systemUTC(),
                new InetSocketAddress(InetAddress.getByName(self.address()),AccountPeerProtocol.PORT),
                address->new InetSocketAddress(address,AccountPeerProtocol.PORT),InetAddress::getHostAddress);
    }
    static AccountPeers outgoing(UserAccount account, AccountDevices devices, AccountDevices.Device self)throws IOException {
        return new AccountPeers(account,devices,self,java.time.Clock.systemUTC(),null,
                address->new InetSocketAddress(address,AccountPeerProtocol.PORT),InetAddress::getHostAddress);
    }
    // Injectable sockets keep integration tests on isolated loopback ports. Product uses the Tailscale-only constructor above.
    AccountPeers(UserAccount account,AccountDevices devices,AccountDevices.Device self,java.time.Clock clock,
                 InetSocketAddress bind,java.util.function.Function<String,InetSocketAddress> routes,
                 java.util.function.Function<InetAddress,String> sources)throws IOException{
        if(!AccountDevices.tailscale(self.address()))throw new IOException("需要可用的本机 Tailscale 地址。");
        this.account=account;this.protocol=new AccountPeerProtocol(account,clock);this.devices=devices;this.self=self;
        this.fileProtocol=new AccountPeerProtocol(account,clock);
        this.clock=clock;this.routes=routes;this.sources=sources;
        if (bind == null) {
            if (self.host() || self.files()) throw new IOException("本机尚未启动接收服务。");
            server=null;
            return;
        }
        server=HttpServer.create(bind,16);
        deadlines.setRemoveOnCancelPolicy(true);
        server.createContext("/v1/file",exchange->{
            try { fileRequests.execute(()->{try{handle(exchange);}catch(IOException ignored){exchange.close();}}); }
            catch(java.util.concurrent.RejectedExecutionException busy){try(exchange){exchange.sendResponseHeaders(503,-1);}}
        });
        server.createContext("/v1/",this::handle);server.setExecutor(requests);server.start();
    }
    private volatile DeviceUpdates updates;
    void updateChannel(DeviceUpdates channel){updates=channel;}
    String updateBlock(String address,String digest,long pos)throws IOException {
        var known=devices.byAddress(address);
        if(closed||known==null||!AccountDevices.tailscale(address)||!devices.authenticated(known.id(),address,clock.millis()))
            throw new IOException("发布设备不在线。");
        var data=Map.of("digest",digest,"offset",pos);
        var reply=exchange(address,"update",Json.stringify(data).getBytes(StandardCharsets.UTF_8),null,12000);
        if(!(reply.get("block") instanceof String block))throw new IOException("更新包不可用。");
        return block;
    }
    void attach(FileTransfers manager){transfers=manager;}
    void advertise(int port, String fingerprint) {
        var previous=self;
        boolean host=fingerprint!=null && receiving();
        if (previous.host()==host && previous.port()==port &&
                (!host || fingerprint.equals(previous.certificate()))) return;
        publish(new AccountDevices.Device(previous.id(),previous.name(),previous.address(),port,
                host?fingerprint:previous.certificate(),clock.millis(),false,0,host,receiving()));
    }
    void publish(AccountDevices.Device next) {
        if (!self.id().equals(next.id()) || !self.address().equals(next.address()) ||
                (server==null && (next.host() || next.files()))) throw new IllegalArgumentException("本机设备状态无效。");
        if (!next.host()) intents.clear();
        if (!next.host() || !next.certificate().equals(self.certificate())) pairedSenders(List.of());
        self=next;
        if(next.host()&&next.files())for(var address:devices.addresses()){
            var peer=devices.byAddress(address);
            if(peer!=null&&peer.files()&&devices.authenticated(peer.id(),address,clock.millis()))queueSync(address);
        }
    }
    boolean receiving(){return server!=null&&!closed;}
    record FileDestination(String id,AccountDevices.Device tablet,String inbox){}
    FileDestination destination(String address,String id,String inbox)throws IOException{
        if (!receiving() || !self.files() || !AccountDevices.tailscale(address) || address.equals(self.address()))
            throw new FileUnavailable();
        var device=id.isEmpty()?devices.byAddress(address):devices.fileSource(address,id,clock.millis());
        if(device!=null && !device.files() && tabletIdentity(device) && pairedTablet(device)){
            var current=devices.tabletInbox(device,clock.millis());
            String token=inbox.isEmpty()?current:inbox;
            if(!TransferInboxes.DEFAULT.equals(token) && (!TransferInboxes.customToken(token)||!token.equals(current)))
                throw new IOException("iPad 接收目录不可用或已更改。");
            return new FileDestination(device.id(),device,token);
        }
        if(device!=null && tabletIdentity(device))throw new IOException("请让已配对的 iPad 上线。");
        return new FileDestination(fileTarget(address,id),null,inbox);
    }
    String fileTarget(String address)throws IOException{return fileTarget(address,"");}
    String fileTarget(String address,String id)throws IOException{
        if (!receiving() || !self.files()) throw new FileUnavailable();
        if (!id.isEmpty()) return devices.transferPeer(address,id,clock.millis()).id();
        var target=devices.byAddress(address);
        if(target==null||!AccountDevices.tailscale(address)||address.equals(self.address()))throw new IOException("请选择在线的账号设备。");
        return devices.transferPeer(address,target.id(),clock.millis()).id();
    }
    Map<String,Object> browse(String address,String target,String path,long offset)throws IOException{
        var peer=devices.transferPeer(address,target,clock.millis());
        var request=Map.<String,Object>of("op","browse","path",path,"offset",offset);
        Map<String,Object> reply;
        try{
            reply=file(address,target,request,new byte[0]);
        }catch(FileControlProof.Pending pending){
            if(!fileIdentity.learned(peer))refreshBrowser(peer);
            throw pending;
        }
        if("session".equals(reply.get("reason"))){
            refreshBrowser(peer);
            throw new FileControlProof.Pending();
        }
        // A read can reach the receiver before our host-ready announcement.
        // Re-announce once for this signed reply only. Never retry a write or denial.
        if("error".equals(reply.get("status"))&&"announcement".equals(reply.get("reason"))&&
                self.host()&&self.files()&&!closed){
            var current=exchange(address,"sync",identityPayload());
            if(current==null||!target.equals(current.id())||!peer.sameEndpoint(current)||closed)
                throw new FilePairRequired();
            reply=file(address,target,request,new byte[0]);
        }
        return reply;
    }
    private void refreshBrowser(AccountDevices.Device peer)throws IOException{
        var current=exchange(peer.address(),"sync",identityPayload());
        if(closed || current==null || !peer.id().equals(current.id()) || !peer.sameEndpoint(current))
            throw new FilePairRequired();
        if(!fileIdentity.learned(current))throw new InboxOnly();
    }
    Map<String,Object> file(String address,String target,Map<String,Object> metadata,byte[] chunk)throws IOException{
        if(closed)throw new FileUnavailable();
        if(!AccountDevices.tailscale(address)||address.equals(self.address()))throw new IOException("设备连接不可用。");
        devices.transferPeer(address,target,clock.millis());
        var header=new java.util.LinkedHashMap<>(metadata);
        header.put("sender",self.id());header.put("source",self.address());header.put("target",target);
        if(self.files()&&selection(header)){
            var fingerprint=controlClient;
            if(fingerprint.isEmpty())throw new FilePairRequired();
            fileIdentity.sign(target,address,fingerprint,header);
            header.put("controlClient",fingerprint);
        }
        byte[] bytes=(Json.stringify(header)+"\n").getBytes(StandardCharsets.UTF_8);
        if(selection(header)&&bytes.length>60*1024)throw new IOException("文件路径过长，请减少数量后重试。");
        if(bytes.length>AccountPeerProtocol.MAX_BODY||chunk.length>AccountPeerProtocol.FILE_CHUNK)throw new IOException("文件分块过大。");
        byte[] body=java.util.Arrays.copyOf(bytes,bytes.length+chunk.length);
        System.arraycopy(chunk,0,body,bytes.length,chunk.length);
        int timeout=switch(String.valueOf(metadata.get("op"))){
            case "publish" -> 120_000; // Final validation may walk a large folder.
            case "data" -> 25_000;
            default -> 6_000;
        };
        return exchange(address,"file",body,null,timeout);
    }
    private Map<String,Object> receiveFile(String source,byte[] body)throws IOException{
        int line=0;
        while(line<body.length&&line<AccountPeerProtocol.MAX_BODY&&body[line]!='\n')line++;
        if(line==body.length||line>=AccountPeerProtocol.MAX_BODY||body.length-line-1>AccountPeerProtocol.FILE_CHUNK)
            throw new IOException("文件消息无效。");
        var header=Json.object(new String(body,0,line,StandardCharsets.UTF_8));
        if(!source.equals(header.get("source"))||!self.id().equals(header.get("target"))
                ||!(header.get("sender") instanceof String sender))throw new IOException("文件来源无效。");
        if(selection(header)&&line>=60*1024)throw new IOException();
        AccountDevices.Device device;
        try {device=devices.fileSource(source,sender,clock.millis());}
        catch(AccountDevices.TransferPending pending){
            if(selection(header))throw new FilePairRequired();
            // A matching stored record is not authorization. Return the
            // existing retry status without opening a job or accepting bytes.
            return Map.of("status","restart");
        }
        var manager=transfers;
        if(closed)throw new IOException("文件服务未就绪。");
        if(manager==null)return Map.of("status","restart");
        // Explicit path access is narrower than a normal inbox delivery.
        if(selection(header))authorizeFiles(device,header);
        if(device.files() ? tabletIdentity(device) : !tabletIdentity(device) || !pairedTablet(device))
            throw new IOException("需要最近确认的已配对设备。");
        if(!device.files())devices.tabletInbox(device,clock.millis());
        return manager.receive(device,header,java.util.Arrays.copyOfRange(body,line+1,body.length));
    }
    String tabletShare(AccountDevices.Device sender)throws IOException {
        if(!receiving()||!pairedTablet(sender)||!tabletIdentity(sender))throw new IOException("请保持已配对 iPad 在线。");
        return devices.tabletShare(sender,clock.millis());
    }
    int listeningPort(){return server==null?0:server.getAddress().getPort();}
    List<Map<String,Object>> view(){
        var rows=devices.view(clock.millis());
        var allowed=pairedSenders;
        for(var row:rows)if(Boolean.TRUE.equals(row.get("tabletFiles")) &&
                (allowed==null || !allowed.fingerprints().contains(row.get("certificate")) ||
                 clock.millis()-allowed.checkedAt()>15_000)){
            row.remove("tabletFiles");
            row.remove("tabletShare");
            row.remove("fileInbox");
        }
        return rows;
    }
    String address(){return self.address();}
    void discover(){discover(()->TailscaleStatus.snapshot().peers());}
    boolean syncing(){return !closed && (!inFlight.isEmpty()||enumerating.get());}
    void refreshDiscovery(){nextScan=0;}

    // Try Tailnet candidates before a potentially large offline cache. Neither
    // the UI nor a cached peer must block on an unrelated, unreachable host.
    synchronized void discover(List<String> online){
        long now=clock.millis();
        if(closed || (now<nextScan && nextScan-now<=10_000))return;
        nextScan=now+10_000;
        var ordered=new LinkedHashSet<>(online);
        ordered.addAll(devices.addresses());
        for(var address:ordered)queueSync(address);
    }
    synchronized void discover(java.util.function.Supplier<List<String>> candidates) {
        long now=clock.millis();
        if (closed || (now<nextScan && nextScan-now<=10_000)) return;
        nextScan=now+10_000;
        var known=new LinkedHashSet<>(devices.addresses());
        known.add(self.address());
        for (String address:known) queueSync(address);
        if (!enumerating.compareAndSet(false,true)) return;
        try {
            scan.execute(()->{
                try {
                    for (String address:candidates.get()) if (known.add(address)) queueSync(address);
                } finally { enumerating.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException overload) { enumerating.set(false); }
    }
    private void queueSync(String address) {
        if (closed || self.address().equals(address) || !AccountDevices.tailscale(address) || !inFlight.add(address)) return;
        try {
            var pool=devices.byAddress(address)==null?candidatesPool:scan;
            pool.execute(()->{
                var advertised=self;
                try {
                    if(closed)return;
                    var known=devices.byAddress(address);
                    // Other applications can be online on this tailnet. Before
                    // disclosing even our device name, verify a signed empty
                    // exchange. A probe itself never establishes presence.
                    boolean current=known!=null&&devices.authenticated(known.id(),address,clock.millis());
                    // An active tablet polls us from the foreground. It has no account listener.
                    // Once that presence expires, a reused address can be discovered again.
                    if(current&&tabletIdentity(known))return;
                    if(!current)exchange(address,"hello",Map.of());
                    if(!closed){
                        var sync=payload();
                        if(known!=null && receiving() && self.files())sync.put("fileChallenge",fileIdentity.challenge(known));
                        exchange(address,"sync",sync);
                    }
                }
                catch (IOException|RuntimeException unavailable) { /* Only a verified reply can establish presence. */ }
                finally {
                    inFlight.remove(address);
                    // A successful contact during a cold start may have used
                    // the pre-capture advertisement. Refresh only that peer.
                    if(!closed&&advertised!=self){
                        var current=devices.byAddress(address);
                        if(current!=null&&current.files()&&devices.authenticated(current.id(),address,clock.millis()))
                            queueSync(address);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException overload) { inFlight.remove(address); }
    }
    void add(String address)throws IOException{
        if(self.address().equals(address))throw new IOException("请选择另一台电脑的地址。");
        if(exchange(address,"sync",identityPayload(),true)==null)
            throw new IOException("设备列表已满，请移除不再使用的设备后重试。");
    }
    AccountDevices.Device preparePair(String address,String certificate,String pin)throws IOException{
        if(!certificate.matches("[a-f0-9]{64}")||!pin.matches("[0-9]{4}"))throw new IOException("设备验证信息无效。");
        var request=identityPayload();
        request.put("certificate",certificate);request.put("pin",pin);
        var target=exchange(address,"pair",request);
        if(target==null||!target.host())throw new IOException("对方尚未提供桌面连接服务。");
        return target;
    }
    List<PairIntent> pending(){
        long now=clock.millis();intents.values().removeIf(value->value.expires()<now);return List.copyOf(intents.values());
    }
    boolean consumed(PairIntent intent) {
        return !closed && self.host() && intent.expires()>=clock.millis() &&
                devices.authenticated(intent.deviceId(),intent.address(),clock.millis()) &&
                intents.remove(intent.address()+"/"+intent.certificate(),intent);
    }
    private Map<String,Object> identityPayload(){
        var local=self;
        var manager=transfers;
        var data=new java.util.LinkedHashMap<String,Object>();
        data.put("self",local.json());
        if(manager!=null&&local.files()){
            data.put("fileInbox",manager.advertisedInbox());
            if(local.host() && pairedSenders!=null)data.put("tabletFiles",1);
        }
        return data;
    }
    private Map<String,Object> payload(){
        var data=identityPayload();
        data.put("devices",devices.gossip());
        var channel=updates;
        if(channel!=null)channel.advertise(data);
        return data;
    }
    private AccountDevices.Device exchange(String address,String action,Map<String,Object> payload)throws IOException{
        return exchange(address,action,payload,false);
    }
    private AccountDevices.Device exchange(String address,String action,Map<String,Object> payload,boolean restore)throws IOException{
        if(closed||!AccountDevices.tailscale(address)||self.address().equals(address))throw new IOException("请输入另一台电脑的 Tailscale IPv4 地址。");
        var data=exchange(address,action,Json.stringify(payload).getBytes(StandardCharsets.UTF_8),null,2500);
        // Use the one validated identity for both persistence and the caller.
        // Only an explicit add may restore a deletion and accept its fresh challenge.
        return action.equals("hello")?null:acceptData(data,address,restore);
    }
    private Map<String,Object> exchange(String address,String action,byte[] body,String correctedTime,int timeout)throws IOException{
        boolean file=action.equals("file");
        var protocol=file?fileProtocol:this.protocol;
        var request=correctedTime==null?protocol.request(address,action,body):protocol.request(address,action,body,correctedTime);
        var endpoint=routes.apply(address);
        var connection=(HttpURLConnection)new URL("http://"+endpoint.getHostString()+":"+endpoint.getPort()+"/v1/"+action).openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(file?4000:1300);connection.setReadTimeout(timeout);connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");connection.setDoOutput(true);connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type",file?"application/octet-stream":"application/json");connection.setRequestProperty("X-JRC-Account",account.id());
        connection.setRequestProperty("X-JRC-Nonce",request.nonce());connection.setRequestProperty("X-JRC-Time",request.timestamp());connection.setRequestProperty("X-JRC-Proof",request.proof());
        boolean reuse=false;
        try {
            try(var output=connection.getOutputStream()){output.write(body);}
            int status=connection.getResponseCode();
            if(status==409&&correctedTime==null){
                String time=connection.getHeaderField("X-JRC-Time");
                if(!protocol.verifiesClock(address,action,request,time,connection.getHeaderField("X-JRC-Proof")))
                    throw new IOException("对方设备的时间校验未通过，请更新两端应用。");
                connection.disconnect();
                return exchange(address,action,body,time,timeout);
            }
            if(file&&(status==408||status==429||status==502||status==503||status==504))throw new FileUnavailable();
            if(file&&status==403)throw new FilePairRequired();
            if(file&&(status==404||status==405))throw new FileVersionException();
            if(status==403)throw new IOException("对方应用已响应，但账号验证未通过。请确认两端使用相同账号和密码，并更新至同一版本。");
            if(status==404||status==405)throw new IOException("对方应用版本不兼容，请更新两端 giantsRemote。");
            if(status==409)throw new IOException("两端时间校验未完成，请稍后重试。");
            if(status==429||status==503)throw new IOException("对方设备正在准备连接，请稍后重试。");
            if(status!=200)throw new IOException("对方设备返回连接错误（HTTP "+status+"）。请检查对方应用状态。");
            byte[] response;try(var input=connection.getInputStream()){response=input.readNBytes(AccountPeerProtocol.replyLimit(action)+1);}
            if(!protocol.verifiesResponse(address,action,request,response,connection.getHeaderField("X-JRC-Proof")))throw new IOException("对方设备身份未通过验证。");
            var data=Json.object(new String(response,StandardCharsets.UTF_8));
            // A folder may contain thousands of small files. The fully drained response
            // lets HttpURLConnection reuse the Tailscale connection for the next block.
            reuse=file||action.equals("update");
            return data;
        }catch(java.net.SocketTimeoutException unavailable){
            if(file)throw new FileUnavailable();
            throw new IOException("连接超时。请确认对方已打开 giantsRemote，且 Tailscale 网络和防火墙允许连接。",unavailable);
        }catch(java.net.SocketException|java.io.EOFException|java.net.UnknownHostException unavailable){
            if(file)throw new FileUnavailable();
            throw new IOException("无法连接对方应用。请确认对方已上线，并允许 giantsRemote 通过防火墙。",unavailable);
        }catch(IllegalArgumentException invalid){throw new IOException("对方设备返回无效信息。");}
        finally{if(!reuse)connection.disconnect();}
    }
    private AccountDevices.Device acceptData(Map<String,Object> data,String address,boolean restore)throws IOException{
        long now=clock.millis();var device=AccountDevices.parse(data.get("self"),now);
        if(closed||device.removed()||!device.address().equals(address)||device.id().equals(self.id()))throw new IOException("设备地址与身份不一致。");
        devices.merge(data.getOrDefault("devices",List.of()),now);
        boolean tabletId=tabletIdentity(device);
        boolean tablet=tabletId&&Long.valueOf(1).equals(data.get("tabletFiles"))&&pairedTablet(device);
        // Never promote a tablet identity to a listening desktop. A conflicting
        // advertisement grants neither an inbound file route nor a callback.
        if(tabletId&&(device.host()||device.files()))
            device=new AccountDevices.Device(device.id(),device.name(),address,device.port(),device.certificate(),
                    device.seen(),false,device.revision(),false,false);
        boolean accepted=devices.direct(device,now,restore,data.get("fileInbox"),tablet,data.get("tabletShare"));
        var channel=updates;
        if(accepted && channel!=null)channel.observe(address,data.get("windowsRelease"));
        if(accepted)fileIdentity.received(device,data.get("fileChallenge"));
        if(restore&&accepted)devices.save();else devices.saveIfDue();
        return accepted?device:null;
    }
    private void handle(HttpExchange exchange)throws IOException{
        boolean file="/v1/file".equals(exchange.getRequestURI().getPath());
        var protocol=file?fileProtocol:this.protocol;
        var deadline=deadlines.schedule(exchange::close,file?125:5,TimeUnit.SECONDS);
        try(exchange){
            String action=exchange.getRequestURI().getPath().replaceFirst("^/v1/","");
            String source=sources.apply(exchange.getRemoteAddress().getAddress());
            if(closed||!AccountDevices.tailscale(source)||!exchange.getRequestMethod().equals("POST")
                    ||!action.matches("hello|sync|pair|file|update|screen")||exchange.getRequestURI().getRawQuery()!=null){exchange.sendResponseHeaders(403,-1);return;}
            byte[] body=exchange.getRequestBody().readNBytes(AccountPeerProtocol.limit(action)+1);
            var headers=exchange.getRequestHeaders();
            var request=new AccountPeerProtocol.Request(headers.getFirst("X-JRC-Nonce"),headers.getFirst("X-JRC-Time"),headers.getFirst("X-JRC-Proof"),body);
            if(!protocol.accept(self.address(),action,headers.getFirst("X-JRC-Account"),request)){
                if(protocol.needsClockCorrection(self.address(),action,headers.getFirst("X-JRC-Account"),request)){
                    String time=Long.toString(clock.millis());
                    exchange.getResponseHeaders().set("X-JRC-Time",time);
                    exchange.getResponseHeaders().set("X-JRC-Proof",protocol.clockProof(self.address(),action,request,time));
                    exchange.getResponseHeaders().set("Cache-Control","no-store");
                    exchange.sendResponseHeaders(409,-1);
                }else exchange.sendResponseHeaders(403,-1);
                return;
            }
            Map<String,Object> response;
            if(action.equals("hello")){
                if(!Json.object(new String(body,StandardCharsets.UTF_8)).isEmpty()){exchange.sendResponseHeaders(400,-1);return;}
                response=Map.of();
            }else if(action.equals("screen")){
                try {
                    response=Map.of("status",receiveScreen(source,Json.object(new String(body,StandardCharsets.UTF_8))));
                } catch(IOException|IllegalArgumentException invalid){
                    exchange.sendResponseHeaders(403,-1);return;
                }
            }else if(action.equals("update")){
                var device=devices.byAddress(source);
                var channel=updates;
                if(channel==null||device==null||!devices.authenticated(device.id(),source,clock.millis())){
                    exchange.sendResponseHeaders(403,-1);return;
                }
                response=channel.chunk(Json.object(new String(body,StandardCharsets.UTF_8)));
            }else if(file){
                try {response=receiveFile(source,body);}
                catch(FileControlProof.Pending stale){
                    response=Map.of("status","error","reason","session");
                }
                catch(FileAnnouncementPending pending){
                    response=Map.of("status","error","reason","announcement");
                }
                catch(FilePairRequired denied){
                    response=denied.firstConnection
                            ?Map.of("status","error","error",PAIR_MESSAGE,"reason","pair","pairRequired",true)
                            :Map.of("status","error","error",PAIR_MESSAGE,"reason","pair");
                }
                catch(ControlPairHistory.Unavailable unavailable){
                    response=Map.of("status","error","error",ControlPairHistory.WARNING,"reason","history");
                }
                catch(IOException|IllegalArgumentException invalid){response=Map.of("status","error","error","文件请求未通过验证，或设备需要重新上线。");}
            } else {
                var data=Json.object(new String(body,StandardCharsets.UTF_8));
                var from=acceptData(data,source,false);
                if(action.equals("pair")){
                    if (!self.host() || from==null) {exchange.sendResponseHeaders(503,-1);return;}
                    if(!(data.get("certificate") instanceof String cert)||!cert.matches("[a-f0-9]{64}")
                            ||!(data.get("pin") instanceof String pin)||!pin.matches("[0-9]{4}")){exchange.sendResponseHeaders(400,-1);return;}
                    intents.values().removeIf(value->value.expires()<clock.millis());
                    if(intents.size()>=32){exchange.sendResponseHeaders(429,-1);return;}
                    intents.put(source+"/"+cert,new PairIntent(source,cert,pin,clock.millis()+25_000,from.id(),from.name()));
                }
                response=payload();
                if(from!=null && receiving() && self.files()){
                    response.put("fileChallenge",fileIdentity.challenge(from));
                    if(from.files() && !fileIdentity.learned(from))queueSync(from.address());
                }
            }
            byte[] reply=Json.stringify(response).getBytes(StandardCharsets.UTF_8);
            if(reply.length>AccountPeerProtocol.replyLimit(action)){exchange.sendResponseHeaders(503,-1);return;}
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.getResponseHeaders().set("Cache-Control","no-store");
            exchange.getResponseHeaders().set("X-JRC-Proof",protocol.responseProof(self.address(),action,request,reply));
            exchange.sendResponseHeaders(200,reply.length);exchange.getResponseBody().write(reply);
        }catch(IllegalArgumentException|NullPointerException invalid){/* No request bodies, keys, or private names in logs. */}
        finally{deadline.cancel(false);}
    }
    @Override public void close(){closed=true;if(server!=null)server.stop(0);candidatesPool.shutdownNow();scan.shutdownNow();inFlight.clear();requests.shutdownNow();fileRequests.shutdownNow();deadlines.shutdownNow();intents.clear();try{devices.save();}catch(IOException ignored){}}
}
