package localremote;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** A user-defined peer account. The shared credential is encrypted with current-user DPAPI when remembered. */
final class UserAccount implements AutoCloseable {
    private static final int MAGIC=0x4a524131;
    private static final String BINDING="JavaRemote-Account-v1";
    private final String name;
    private final byte[] key;
    private boolean closed;

    private UserAccount(String name,byte[] key){this.name=name;this.key=key.clone();}
    String name(){return name;}
    String id()throws IOException{return hexHash(name.getBytes(StandardCharsets.UTF_8));}
    String scope()throws IOException{return HexFormat.of().formatHex(sign("local-account-scope-v1",new byte[0]));}

    static UserAccount fromPassword(String input,char[] password)throws IOException{
        String name=normalize(input);
        if(password==null||password.length==0||password.length>1024)throw new IOException("请输入有效密码。");
        byte[] salt=("JavaRemote peer account v1\0"+name).getBytes(StandardCharsets.UTF_8);
        var specification=new PBEKeySpec(password,salt,600_000,256);
        try{
            byte[] derived=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).getEncoded();
            try{return new UserAccount(name,derived);}finally{Arrays.fill(derived,(byte)0);}
        }catch(GeneralSecurityException unavailable){throw new IOException("账号密钥生成失败。");}
        finally{specification.clearPassword();Arrays.fill(salt,(byte)0);}
    }

    boolean matches(UserAccount other){return !closed&&!other.closed&&name.equals(other.name)&&MessageDigest.isEqual(key,other.key);}
    byte[] sign(String domain,byte[] content)throws IOException{
        if(closed)throw new IOException("账号已退出。");
        try{
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            mac.update(domain.getBytes(StandardCharsets.US_ASCII));mac.update((byte)0);
            return mac.doFinal(content);
        }catch(GeneralSecurityException unavailable){throw new IOException("账号验证不可用。");}
    }
    boolean verifies(String domain,byte[] content,byte[] proof)throws IOException{
        byte[] expected=sign(domain,content);
        try{return MessageDigest.isEqual(expected,proof);}finally{Arrays.fill(expected,(byte)0);}
    }

    void remember(Path directory,SunshineSecretStore secrets)throws IOException{
        if(closed)throw new IOException("账号已退出。");
        Files.createDirectories(directory);
        SunshineManagedProfile.secureNew(directory);
        byte[] username=name.getBytes(StandardCharsets.UTF_8);
        byte[] plain=ByteBuffer.allocate(8+username.length+key.length).putInt(MAGIC).putInt(username.length).put(username).put(key).array();
        byte[] encrypted=null;
        try{
            encrypted=secrets.protect(plain,BINDING);
            Path temporary=directory.resolve(".account-"+UUID.randomUUID()+".tmp");
            try{
                Files.write(temporary,encrypted,StandardOpenOption.CREATE_NEW);
                SunshineManagedProfile.secureNew(temporary);
                Files.move(temporary,directory.resolve("account.dpapi"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }finally{Files.deleteIfExists(temporary);}
        }finally{Arrays.fill(plain,(byte)0);if(encrypted!=null)Arrays.fill(encrypted,(byte)0);}
    }

    static UserAccount remembered(Path directory,SunshineSecretStore secrets)throws IOException{
        Path file=directory.resolve("account.dpapi");
        if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return null;
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>65536)throw new IOException("登录记录无效，请重新登录。");
        byte[] encrypted=Files.readAllBytes(file),plain=null;
        try{
            plain=secrets.unprotect(encrypted,BINDING);
            var input=ByteBuffer.wrap(plain);
            if(input.remaining()<40||input.getInt()!=MAGIC)throw new IOException("登录记录无效，请重新登录。");
            int size=input.getInt();
            if(size<1||size>1024||input.remaining()!=size+32)throw new IOException("登录记录无效，请重新登录。");
            byte[] username=new byte[size],key=new byte[32];input.get(username);input.get(key);
            try{
                String name=new String(username,StandardCharsets.UTF_8);
                if(!normalize(name).equals(name))throw new IOException("登录记录无效，请重新登录。");
                return new UserAccount(name,key);
            }finally{Arrays.fill(key,(byte)0);}
        }catch(IllegalArgumentException malformed){throw new IOException("登录记录无效，请重新登录。");}
        finally{Arrays.fill(encrypted,(byte)0);if(plain!=null)Arrays.fill(plain,(byte)0);}
    }
    static String normalize(String input)throws IOException{
        if(input==null)throw new IOException("请输入账号。");
        String value=Normalizer.normalize(input.strip(),Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if(value.isEmpty()||value.length()>128||value.codePoints().anyMatch(Character::isISOControl))throw new IOException("请输入有效账号。");
        return value;
    }
    static String hexHash(byte[] data)throws IOException{
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(GeneralSecurityException unavailable){throw new IOException("摘要算法不可用。");}
    }
    @Override public void close(){closed=true;Arrays.fill(key,(byte)0);}
}
