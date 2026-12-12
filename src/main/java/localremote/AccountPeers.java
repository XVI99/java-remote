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
    static final class FileVersionException extends IOException {
        FileVersionException(){super("对方未启用文件传输或验证失败，请确认两端已更新并使用同一账号。");}
    }
    private final AccountDevices devices;
    private volatile AccountDevices.Device self;
    private final HttpServer server;
    private final java.time.Clock clock;
    private final java.util.function.Function<String,InetSocketAddress> routes;
    private final java.util.function.Function<InetAddress,String> sources;
    private final ThreadPoolExecutor requests=new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),WorkerBridge.daemon("account-peer-http"),new ThreadPoolExecutor.AbortPolicy());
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
        self=next;
    }
    boolean receiving(){return server!=null&&!closed;}
    String fileTarget(String address)throws IOException{return fileTarget(address,"");}
    String fileTarget(String address,String id)throws IOException{
        if (!receiving() || !self.files()) throw new IOException("本机文件服务未就绪。");
        if (!id.isEmpty()) return devices.transferPeer(address,id,clock.millis()).id();
        var target=devices.byAddress(address);
        if(target==null||!AccountDevices.tailscale(address)||address.equals(self.address()))throw new IOException("请选择在线的账号设备。");
        return devices.transferPeer(address,target.id(),clock.millis()).id();
    }
    Map<String,Object> file(String address,String target,Map<String,Object> metadata,byte[] chunk)throws IOException{
        if(closed||!AccountDevices.tailscale(address)||address.equals(self.address()))throw new IOException("设备连接不可用。");
        devices.transferPeer(address,target,clock.millis());
        var header=new java.util.LinkedHashMap<>(metadata);
        header.put("sender",self.id());header.put("source",self.address());header.put("target",target);
        byte[] bytes=(Json.stringify(header)+"\n").getBytes(StandardCharsets.UTF_8);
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
        var device=devices.transferPeer(source,sender,clock.millis());
        var manager=transfers;
        if(manager==null||closed)throw new IOException("文件服务未就绪。");
        return manager.receive(device,header,java.util.Arrays.copyOfRange(body,line+1,body.length));
    }
    int listeningPort(){return server==null?0:server.getAddress().getPort();}
    List<Map<String,Object>> view(){return devices.view(clock.millis());}
    String address(){return self.address();}
    void discover(){discover(TailscaleStatus::peers);}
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
            scan.execute(()->{
                try { if (!closed) exchange(address,"sync",payload()); }
                catch (IOException|RuntimeException unavailable) { /* Only a verified reply can establish presence. */ }
                finally { inFlight.remove(address); }
            });
        } catch (java.util.concurrent.RejectedExecutionException overload) { inFlight.remove(address); }
    }
    void add(String address)throws IOException{
        if(self.address().equals(address))throw new IOException("请选择另一台电脑的地址。");
        var data=exchange(address,"sync",payload());
        long now=clock.millis();
        if (!devices.direct(AccountDevices.parse(data.get("self"),now),now,true))
            throw new IOException("设备列表已满，请移除不再使用的设备后重试。");
        devices.save();
    }
    AccountDevices.Device preparePair(String address,String certificate,String pin)throws IOException{
        if(!certificate.matches("[a-f0-9]{64}")||!pin.matches("[0-9]{4}"))throw new IOException("设备验证信息无效。");
        var result=exchange(address,"pair",Map.of("self",self.json(),"certificate",certificate,"pin",pin));
        var target=AccountDevices.parse(result.get("self"),clock.millis());
        if (!target.host()) throw new IOException("对方尚未提供桌面连接服务。");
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
    private Map<String,Object> payload(){return Map.of("self",self.json(),"devices",devices.gossip());}
    private Map<String,Object> exchange(String address,String action,Map<String,Object> payload)throws IOException{
        if(closed||!AccountDevices.tailscale(address)||self.address().equals(address))throw new IOException("请输入另一台电脑的 Tailscale IPv4 地址。");
        return exchange(address,action,Json.stringify(payload).getBytes(StandardCharsets.UTF_8),null,2500);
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
            if(file&&(status==403||status==404||status==405))throw new FileVersionException();
            if(status==403)throw new IOException("对方应用已响应，但账号验证未通过。请确认两端使用相同账号和密码，并更新至同一版本。");
            if(status==404||status==405)throw new IOException("对方应用版本不兼容，请更新两端 giantsRemote。");
            if(status==409)throw new IOException("两端时间校验未完成，请稍后重试。");
            if(status==429||status==503)throw new IOException("对方设备正在准备连接，请稍后重试。");
            if(status!=200)throw new IOException("对方设备返回连接错误（HTTP "+status+"）。请检查对方应用状态。");
            byte[] response;try(var input=connection.getInputStream()){response=input.readNBytes(AccountPeerProtocol.MAX_BODY+1);}
            if(!protocol.verifiesResponse(address,action,request,response,connection.getHeaderField("X-JRC-Proof")))throw new IOException("对方设备身份未通过验证。");
            var data=Json.object(new String(response,StandardCharsets.UTF_8));
            if(!file)acceptData(data,address);
            // A folder may contain thousands of small files. The fully drained response
            // lets HttpURLConnection reuse the Tailscale connection for the next block.
            reuse=file;
            return data;
        }catch(java.net.SocketTimeoutException unavailable){throw new IOException("连接超时。请确认对方已打开 giantsRemote，且 Tailscale 网络和防火墙允许连接。",unavailable);}
        catch(java.net.ConnectException unavailable){throw new IOException("无法连接对方应用。请确认对方已上线，并允许 giantsRemote 通过防火墙。",unavailable);}
        catch(IllegalArgumentException invalid){throw new IOException("对方设备返回无效信息。");}
        finally{if(!reuse)connection.disconnect();}
    }
    private AccountDevices.Device acceptData(Map<String,Object> data,String address)throws IOException{
        long now=clock.millis();var device=AccountDevices.parse(data.get("self"),now);
        if(closed||device.removed()||!device.address().equals(address)||device.id().equals(self.id()))throw new IOException("设备地址与身份不一致。");
        devices.merge(data.getOrDefault("devices",List.of()),now);
        boolean accepted=devices.direct(device,now);
        devices.saveIfDue();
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
                    ||!action.matches("sync|pair|file")||exchange.getRequestURI().getRawQuery()!=null){exchange.sendResponseHeaders(403,-1);return;}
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
            if(file){
                try {response=receiveFile(source,body);}
                catch(IOException|IllegalArgumentException invalid){response=Map.of("status","error","error","文件请求未通过验证，或设备需要重新上线。");}
            } else {
                var data=Json.object(new String(body,StandardCharsets.UTF_8));
                var from=acceptData(data,source);
                if(action.equals("pair")){
                    if (!self.host() || from==null) {exchange.sendResponseHeaders(503,-1);return;}
                    if(!(data.get("certificate") instanceof String cert)||!cert.matches("[a-f0-9]{64}")
                            ||!(data.get("pin") instanceof String pin)||!pin.matches("[0-9]{4}")){exchange.sendResponseHeaders(400,-1);return;}
                    intents.values().removeIf(value->value.expires()<clock.millis());
                    if(intents.size()>=32){exchange.sendResponseHeaders(429,-1);return;}
                    intents.put(source+"/"+cert,new PairIntent(source,cert,pin,clock.millis()+25_000,from.id(),from.name()));
                }
                response=payload();
            }
            byte[] reply=Json.stringify(response).getBytes(StandardCharsets.UTF_8);
            if(reply.length>AccountPeerProtocol.MAX_BODY){exchange.sendResponseHeaders(503,-1);return;}
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.getResponseHeaders().set("Cache-Control","no-store");
            exchange.getResponseHeaders().set("X-JRC-Proof",protocol.responseProof(self.address(),action,request,reply));
            exchange.sendResponseHeaders(200,reply.length);exchange.getResponseBody().write(reply);
        }catch(IllegalArgumentException|NullPointerException invalid){/* No request bodies, keys, or private names in logs. */}
        finally{deadline.cancel(false);}
    }
    @Override public void close(){closed=true;if(server!=null)server.stop(0);scan.shutdownNow();inFlight.clear();requests.shutdownNow();fileRequests.shutdownNow();deadlines.shutdownNow();intents.clear();try{devices.save();}catch(IOException ignored){}}
}
