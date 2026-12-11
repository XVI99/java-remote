package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/** Fresh owned-profile credentials, compatible with the pinned Sunshine format; never resets imported credentials. */
final class SunshineCredentials {
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final String SALT_ALPHABET="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!%&()=-";
    static final String USERNAME="jrc-managed-admin";
    private SunshineCredentials(){}

    record Seed(byte[] credentialsJson,byte[] protectedPassword) implements AutoCloseable {
        @Override public void close(){Arrays.fill(credentialsJson,(byte)0);Arrays.fill(protectedPassword,(byte)0);}
    }
    static Seed generate(String profileId,SunshineSecretStore store)throws IOException{
        byte[] random=new byte[32];RANDOM.nextBytes(random);
        byte[] password=Base64.getUrlEncoder().withoutPadding().encode(random);Arrays.fill(random,(byte)0);
        StringBuilder salt=new StringBuilder(16);
        for(int i=0;i<16;i++)salt.append(SALT_ALPHABET.charAt(RANDOM.nextInt(SALT_ALPHABET.length())));
        try{
            String digest=upstreamHash(password,salt.toString());
            byte[] file=Json.stringify(Map.of("username",USERNAME,"salt",salt.toString(),"password",digest)).getBytes(StandardCharsets.UTF_8);
            return new Seed(file,store.protect(password,binding(profileId)));
        }finally{Arrays.fill(password,(byte)0);}
    }
    static String binding(String id)throws IOException{
        try{if(id==null||!java.util.UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();}
        catch(IllegalArgumentException invalid){throw new IOException("隔离实例身份无效。");}
        return "jrc-sunshine-"+id;
    }
    static String upstreamHash(byte[] password,String salt){
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            digest.update(password);byte[] hash=digest.digest(salt.getBytes(StandardCharsets.UTF_8));
            for(int a=0,b=hash.length-1;a<b;a++,b--){byte t=hash[a];hash[a]=hash[b];hash[b]=t;}
            String result=HexFormat.of().withUpperCase().formatHex(hash);Arrays.fill(hash,(byte)0);return result;
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static String authorization(byte[] encrypted,String id,SunshineSecretStore store)throws IOException{
        byte[] password=store.unprotect(encrypted,binding(id));
        byte[] name=(USERNAME+":").getBytes(StandardCharsets.US_ASCII);
        byte[] raw=new byte[name.length+password.length];
        try{
            System.arraycopy(name,0,raw,0,name.length);System.arraycopy(password,0,raw,name.length,password.length);
            return "Basic "+Base64.getEncoder().encodeToString(raw);
        }finally{Arrays.fill(password,(byte)0);Arrays.fill(raw,(byte)0);Arrays.fill(name,(byte)0);}
    }
}
