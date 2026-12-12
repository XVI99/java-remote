package localremote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/** Fresh-credential format and DPAPI-independent store contract; no Windows secret or existing credential is read. */
public final class SunshineCredentialsTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        byte[] password="correct horse battery staple".getBytes(StandardCharsets.UTF_8);String salt="abcdef0123456789";
        byte[] digest=MessageDigest.getInstance("SHA-256").digest((new String(password,StandardCharsets.UTF_8)+salt).getBytes(StandardCharsets.UTF_8));
        byte[] reversed=new byte[32];for(int i=0;i<32;i++)reversed[i]=digest[31-i];
        String expected=HexFormat.of().withUpperCase().formatHex(reversed);
        check(SunshineCredentials.upstreamHash(password,salt).equals(expected),"upstream hash = UPPERCASE hex of byte-reversed SHA-256(password+salt)");
        check(!SunshineCredentials.upstreamHash(password,salt).equals(HexFormat.of().formatHex(digest)),"not conventional lowercase hex");
        check(SunshineCredentials.upstreamHash(password,salt).length()==64&&SunshineCredentials.upstreamHash(password,salt).matches("[0-9A-F]{64}"),"64 uppercase hex characters");

        try(var seed=SunshineCredentials.generate("6f1c2d3e-4a5b-4c6d-8e7f-90a1b2c3d4e5",SunshineTestFixture.IDENTITY_STORE)){
            Map<String,Object> stored=Json.object(new String(seed.credentialsJson(),StandardCharsets.UTF_8));
            String storedSalt=(String)stored.get("salt");
            check(SunshineCredentials.USERNAME.equals(stored.get("username")),"single managed admin username");
            check(storedSalt.length()==16&&storedSalt.chars().allMatch(c->"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!%&()=-".indexOf(c)>=0),"16-char salt from the audited alphabet");
            check(stored.get("password").equals(SunshineCredentials.upstreamHash(seed.protectedPassword(),storedSalt)),"stored verifier matches the upstream credential format");
            check(seed.protectedPassword().length>=43,"random high-entropy password");
            String header=SunshineCredentials.authorization(seed.protectedPassword(),"6f1c2d3e-4a5b-4c6d-8e7f-90a1b2c3d4e5",SunshineTestFixture.IDENTITY_STORE);
            String decoded=new String(Base64.getDecoder().decode(header.substring(6)),StandardCharsets.UTF_8);
            check(header.startsWith("Basic ")&&decoded.equals(SunshineCredentials.USERNAME+":"+new String(seed.protectedPassword(),StandardCharsets.UTF_8)),"Basic header uses the exact managed username spelling");
            byte[] copy=seed.protectedPassword().clone();seed.close();
            check(Arrays.equals(copy,seed.protectedPassword())==false||seed.protectedPassword()[0]==0,"closing the seed wipes the protected copy");
        }
        for(String bad:new String[]{"","not-a-uuid","6f1c2d3e4a5b4c6d8e7f90a1b2c3d4e5","6F1C2D3E-4A5B-4C6D-8E7F-90A1B2C3D4E5"}){
            try{SunshineCredentials.binding(bad);throw new AssertionError("accepted malformed id "+bad);}catch(java.io.IOException rejected){checks++;}
        }
        check(SunshineCredentials.binding("6f1c2d3e-4a5b-4c6d-8e7f-90a1b2c3d4e5").equals("jrc-sunshine-6f1c2d3e-4a5b-4c6d-8e7f-90a1b2c3d4e5"),"secret binding names the instance");
        System.out.println("PASS "+checks+" managed credential checks (synthetic store only)");
    }
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
}
