package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Authenticates complete peer requests and responses; passwords never leave the machine. */
final class AccountPeerProtocol {
    static final int PORT=17881, MAX_BODY=65536;
    private static final long WINDOW=30_000;
    private final UserAccount account;
    private final Clock clock;
    private final Map<String,Long> seen=new LinkedHashMap<>();
    record Request(String nonce,String timestamp,String proof,byte[] body) {}
    AccountPeerProtocol(UserAccount account){this(account,Clock.systemUTC());}
    AccountPeerProtocol(UserAccount account,Clock clock){this.account=account;this.clock=clock;}

    Request request(String address,String action,byte[] body)throws IOException{
        if(body.length>MAX_BODY)throw new IOException("设备信息过大。");
        byte[] random=new byte[24];new SecureRandom().nextBytes(random);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String timestamp=Long.toString(clock.millis());
        return new Request(nonce,timestamp,hex(account.sign("peer-request-v1",content(address,action,nonce,timestamp,body))),body);
    }
    synchronized boolean accept(String address,String action,String accountId,Request request)throws IOException{
        if(request==null||request.timestamp()==null||request.nonce()==null||request.body()==null)return false;
        long now=clock.millis(),time;
        try{time=Long.parseLong(request.timestamp());}catch(NumberFormatException invalid){return false;}
        if(time<now-WINDOW||time>now+WINDOW||request.body().length>MAX_BODY
                ||!request.nonce().matches("[A-Za-z0-9_-]{32}")||!account.id().equals(accountId)
                ||!account.verifies("peer-request-v1",content(address,action,request.nonce(),request.timestamp(),request.body()),unhex(request.proof())))return false;
        seen.values().removeIf(expiry->expiry<now);
        if(seen.containsKey(request.nonce())||seen.size()>=4096)return false;
        // A future timestamp remains replay-protected for its entire acceptance window.
        seen.put(request.nonce(),time+WINDOW);
        return true;
    }
    String responseProof(String address,String action,Request request,byte[] body)throws IOException{
        return hex(account.sign("peer-response-v1",content(address,action,request.nonce(),request.proof(),body)));
    }
    boolean verifiesResponse(String address,String action,Request request,byte[] body,String proof)throws IOException{
        return body.length<=MAX_BODY&&account.verifies("peer-response-v1",content(address,action,request.nonce(),request.proof(),body),unhex(proof));
    }
    private static byte[] content(String address,String action,String nonce,String timestamp,byte[] body)throws IOException{
        if(!action.matches("sync|pair")||!address.matches("[0-9.]{7,15}"))throw new IOException("账号协议目标无效。");
        return (address+"\n"+action+"\n"+nonce+"\n"+timestamp+"\n"+UserAccount.hexHash(body)).getBytes(StandardCharsets.US_ASCII);
    }
    private static String hex(byte[] bytes){return HexFormat.of().formatHex(bytes);}
    private static byte[] unhex(String value){try{return value!=null&&value.matches("[a-f0-9]{64}")?HexFormat.of().parseHex(value):new byte[0];}catch(IllegalArgumentException invalid){return new byte[0];}}
}
