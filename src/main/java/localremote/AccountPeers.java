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
    record PairIntent(String address,String certificate,String pin,long expires) {}
    private final UserAccount account;
    private final AccountPeerProtocol protocol;
    private final AccountDevices devices;
    private final AccountDevices.Device self;
    private final HttpServer server;
    private final ThreadPoolExecutor requests=new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),WorkerBridge.daemon("account-peer-http"),new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor scan=new ThreadPoolExecutor(4,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(256),WorkerBridge.daemon("account-peer-scan"),new ThreadPoolExecutor.DiscardPolicy());
    private final Map<String,PairIntent> intents=new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor deadlines=new java.util.concurrent.ScheduledThreadPoolExecutor(1,WorkerBridge.daemon("account-peer-deadline"));
    private volatile boolean closed;
    private volatile long nextScan;
    AccountPeers(UserAccount account,AccountDevices devices,AccountDevices.Device self)throws IOException{
        if(!AccountDevices.tailscale(self.address()))throw new IOException("需要可用的本机 Tailscale 地址。");
        this.account=account;this.protocol=new AccountPeerProtocol(account);this.devices=devices;this.self=self;
        server=HttpServer.create(new InetSocketAddress(InetAddress.getByName(self.address()),AccountPeerProtocol.PORT),16);
        deadlines.setRemoveOnCancelPolicy(true);
        server.createContext("/v1/",this::handle);server.setExecutor(requests);server.start();
    }
    List<Map<String,Object>> view(){return devices.view(System.currentTimeMillis());}
    String address(){return self.address();}
    void discover(){
        long now=System.currentTimeMillis();if(closed||now<nextScan)return;nextScan=now+10_000;
        scan.execute(()->{
            var addresses=new LinkedHashSet<>(devices.addresses());addresses.addAll(TailscaleStatus.peers());addresses.remove(self.address());
            for(String address:addresses){if(closed)break;scan.execute(()->{try{exchange(address,"sync",payload());}catch(Exception ignored){/* Offline and foreign accounts disclose no details. */}});}
        });
    }
    void add(String address)throws IOException{
        if(self.address().equals(address))throw new IOException("请选择另一台电脑的地址。");
        var data=exchange(address,"sync",payload());devices.restore(address);
        devices.direct(AccountDevices.parse(data.get("self"),System.currentTimeMillis()),System.currentTimeMillis());devices.save();
    }
    AccountDevices.Device preparePair(String address,String certificate,String pin)throws IOException{
        if(!certificate.matches("[a-f0-9]{64}")||!pin.matches("[0-9]{4}"))throw new IOException("设备验证信息无效。");
        var result=exchange(address,"pair",Map.of("self",self.json(),"certificate",certificate,"pin",pin));
        return AccountDevices.parse(result.get("self"),System.currentTimeMillis());
    }
    List<PairIntent> pending(){
        long now=System.currentTimeMillis();intents.values().removeIf(value->value.expires()<now);return List.copyOf(intents.values());
    }
    boolean consumed(PairIntent intent){return intent.expires()>=System.currentTimeMillis()&&intents.remove(intent.address()+"/"+intent.certificate(),intent);}
    private Map<String,Object> payload(){return Map.of("self",self.json(),"devices",devices.gossip());}
    private Map<String,Object> exchange(String address,String action,Map<String,Object> payload)throws IOException{
        if(closed||!AccountDevices.tailscale(address)||self.address().equals(address))throw new IOException("请输入另一台电脑的 Tailscale IPv4 地址。");
        byte[] body=Json.stringify(payload).getBytes(StandardCharsets.UTF_8);
        var request=protocol.request(address,action,body);
        var connection=(HttpURLConnection)new URL("http://"+address+":"+AccountPeerProtocol.PORT+"/v1/"+action).openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(1300);connection.setReadTimeout(2500);connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");connection.setDoOutput(true);connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type","application/json");connection.setRequestProperty("X-JRC-Account",account.id());
        connection.setRequestProperty("X-JRC-Nonce",request.nonce());connection.setRequestProperty("X-JRC-Time",request.timestamp());connection.setRequestProperty("X-JRC-Proof",request.proof());
        try {
            try(var output=connection.getOutputStream()){output.write(body);}
            if(connection.getResponseCode()!=200)throw new IOException("设备无法通过账号验证，或尚未上线。");
            byte[] response;try(var input=connection.getInputStream()){response=input.readNBytes(AccountPeerProtocol.MAX_BODY+1);}
            if(!protocol.verifiesResponse(address,action,request,response,connection.getHeaderField("X-JRC-Proof")))throw new IOException("对方设备身份未通过验证。");
            var data=Json.object(new String(response,StandardCharsets.UTF_8));acceptData(data,address);return data;
        }catch(IllegalArgumentException invalid){throw new IOException("对方设备返回无效信息。");}
        finally{connection.disconnect();}
    }
    private void acceptData(Map<String,Object> data,String address)throws IOException{
        long now=System.currentTimeMillis();var device=AccountDevices.parse(data.get("self"),now);
        if(!device.address().equals(address)||device.id().equals(self.id()))throw new IOException("设备地址与身份不一致。");
        devices.merge(data.getOrDefault("devices",List.of()),now);devices.direct(device,now);devices.saveIfDue();
    }
    private void handle(HttpExchange exchange)throws IOException{
        var deadline=deadlines.schedule(exchange::close,5,TimeUnit.SECONDS);
        try(exchange){
            String action=exchange.getRequestURI().getPath().replaceFirst("^/v1/","");
            String source=exchange.getRemoteAddress().getAddress().getHostAddress();
            if(closed||!AccountDevices.tailscale(source)||!exchange.getRequestMethod().equals("POST")
                    ||!action.matches("sync|pair")||exchange.getRequestURI().getRawQuery()!=null){exchange.sendResponseHeaders(403,-1);return;}
            byte[] body=exchange.getRequestBody().readNBytes(AccountPeerProtocol.MAX_BODY+1);
            var headers=exchange.getRequestHeaders();
            var request=new AccountPeerProtocol.Request(headers.getFirst("X-JRC-Nonce"),headers.getFirst("X-JRC-Time"),headers.getFirst("X-JRC-Proof"),body);
            if(!protocol.accept(self.address(),action,headers.getFirst("X-JRC-Account"),request)){exchange.sendResponseHeaders(403,-1);return;}
            var data=Json.object(new String(body,StandardCharsets.UTF_8));acceptData(data,source);
            if(action.equals("pair")){
                if(!(data.get("certificate") instanceof String cert)||!cert.matches("[a-f0-9]{64}")
                        ||!(data.get("pin") instanceof String pin)||!pin.matches("[0-9]{4}")){exchange.sendResponseHeaders(400,-1);return;}
                intents.values().removeIf(value->value.expires()<System.currentTimeMillis());
                if(intents.size()>=32){exchange.sendResponseHeaders(429,-1);return;}
                intents.put(source+"/"+cert,new PairIntent(source,cert,pin,System.currentTimeMillis()+25_000));
            }
            byte[] reply=Json.stringify(payload()).getBytes(StandardCharsets.UTF_8);
            if(reply.length>AccountPeerProtocol.MAX_BODY){exchange.sendResponseHeaders(503,-1);return;}
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.getResponseHeaders().set("Cache-Control","no-store");
            exchange.getResponseHeaders().set("X-JRC-Proof",protocol.responseProof(self.address(),action,request,reply));
            exchange.sendResponseHeaders(200,reply.length);exchange.getResponseBody().write(reply);
        }catch(IllegalArgumentException|NullPointerException invalid){/* No request bodies, keys, or private names in logs. */}
        finally{deadline.cancel(false);}
    }
    @Override public void close(){closed=true;server.stop(0);scan.shutdownNow();requests.shutdownNow();deadlines.shutdownNow();intents.clear();try{devices.save();}catch(IOException ignored){}}
}
