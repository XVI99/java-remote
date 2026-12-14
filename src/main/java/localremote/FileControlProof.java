package localremote;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** A signed account envelope authenticates each operation. Browsing also
 * requires the private key of the client's actual Moonlight pairing.
 * Proofs are bound to this service lifetime and the endpoint on Tailscale.
 * No client private key ever enters this process. */
final class FileControlProof {
    static final class Pending extends IOException {
        Pending(){super("暂时无法打开远端目录，请检查两端的连接和版本。");}
    }
    private final String epoch;
    private final LinkedHashMap<String,Challenge> issued=new LinkedHashMap<>();
    private record Challenge(String address,String nonce,Proof proof){}
    private record Proof(String certificate,String signature,String hash){}

    FileControlProof(){
        var bytes=new byte[32];
        new SecureRandom().nextBytes(bytes);
        epoch=java.util.HexFormat.of().formatHex(bytes);
    }

    String challenge(AccountDevices.Device peer)throws IOException{
        return UserAccount.hexHash((epoch+"\n"+peer.id()+"\n"+peer.address())
                .getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] message(String challenge){
        return ("giantsRemote-file-access-v1\n"+challenge).getBytes(StandardCharsets.US_ASCII);
    }

    synchronized void received(AccountDevices.Device peer,Object value){
        if(!peer.files() || !(value instanceof String nonce) || !nonce.matches("[a-f0-9]{64}"))return;
        var current=issued.get(peer.id());
        if(current!=null && current.address.equals(peer.address()) && current.nonce.equals(nonce))return;
        if(issued.size()>=128)issued.remove(issued.keySet().iterator().next());
        issued.put(peer.id(),new Challenge(peer.address(),nonce,null));
    }

    synchronized boolean learned(AccountDevices.Device peer){
        var current=issued.get(peer.id());
        return current!=null && current.address.equals(peer.address());
    }

    synchronized Map<String,String> challenges(){
        var result=new LinkedHashMap<String,String>();
        issued.forEach((id,item)->result.put(id,item.nonce));
        return result;
    }

    synchronized void accept(String target,Map<String,Object> request)throws IOException{
        var pending=issued.get(target);
        if(pending==null)throw new Pending();
        Proof checked;
        try{checked=verify(pending.nonce,request);}
        catch(IOException stale){
            // The helper may have learned a replacement nonce before the native
            // client was notified. Only the local browser can request a retry.
            if("browse".equals(request.get("action")))throw new Pending();
            throw stale;
        }
        issued.put(target,new Challenge(pending.address,pending.nonce,checked));
    }

    synchronized void sign(String target,String address,String fingerprint,Map<String,Object> header)throws IOException{
        var current=issued.get(target);
        if(current==null||current.proof==null || !current.address.equals(address))throw new Pending();
        if(!current.proof.hash.equals(fingerprint))throw new AccountPeers.FilePairRequired();
        header.put("fileEpoch",current.nonce);
        header.put("controlPem",current.proof.certificate);
        header.put("controlProof",current.proof.signature);
    }

    void check(AccountDevices.Device sender,String expected,Map<String,Object> request)throws IOException{
        if(!expected.equals(verify(challenge(sender),request).hash))throw new IOException("设备证书不匹配。");
    }

    // A captured browser signature must never authorize a display change.
    void checkScreen(AccountDevices.Device tablet,Map<String,Object> request)throws IOException{
        var scoped=UserAccount.hexHash(("giantsRemote-screen-v1\n"+challenge(tablet))
                .getBytes(StandardCharsets.US_ASCII));
        if(!tablet.certificate().equals(verify(scoped,request).hash))throw new IOException();
    }

    private static Proof verify(String challenge,Map<String,Object> data)throws IOException{
        if(data.get("controlPem") instanceof String certificate && certificate.length()<=12_288 &&
                data.get("controlProof") instanceof String signature && signature.length()<=2_048){
            try{
                byte[] pem=Base64.getDecoder().decode(certificate);
                byte[] proof=Base64.getDecoder().decode(signature);
                var key=CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(pem)).getPublicKey();
                var verifier=Signature.getInstance(switch(key.getAlgorithm()){
                    case "RSA" -> "SHA256withRSA";
                    case "EC" -> "SHA256withECDSA";
                    default -> throw new GeneralSecurityException();
                });
                verifier.initVerify(key);
                verifier.update(message(challenge));
                if(verifier.verify(proof))return new Proof(certificate,signature,UserAccount.hexHash(pem));
            }catch(GeneralSecurityException|IllegalArgumentException invalid){/* fail closed, never log credentials */}
        }
        throw new IOException("远控连接已变化，暂时无法打开目录。");
    }
}
