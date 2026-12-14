package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** A short-lived, isolated test certificate. No personal keys or key stores. */
record FileIdentityFixture(PrivateKey key,byte[] pem) {
    static FileIdentityFixture create(Path directory)throws IOException{
        String secret=UUID.randomUUID().toString();
        var file=directory.resolve(UUID.randomUUID()+".p12");
        var tool=Path.of(System.getProperty("java.home"),"bin",java.io.File.separatorChar=='\\'?"keytool.exe":"keytool");
        Process process=null;
        try{
            var command=new ProcessBuilder(tool.toString(),"-genkeypair","-noprompt","-alias","client",
                    "-storetype","PKCS12","-keystore",file.toString(),"-storepass:env","JRC_EPHEMERAL_TEST_STORE",
                    "-keyalg","RSA","-keysize","2048","-dname","CN=Fixture","-validity","1");
            command.environment().put("JRC_EPHEMERAL_TEST_STORE",secret);
            process=command.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if(!process.waitFor(20,TimeUnit.SECONDS)||process.exitValue()!=0)throw new IOException("Fixture generation failed");
            var store=KeyStore.getInstance("PKCS12");
            try(var in=Files.newInputStream(file)){store.load(in,secret.toCharArray());}
            var cert=store.getCertificate("client").getEncoded();
            String body=Base64.getMimeEncoder(64,new byte[]{'\n'}).encodeToString(cert);
            return new FileIdentityFixture((PrivateKey)store.getKey("client",secret.toCharArray()),
                    ("-----BEGIN CERTIFICATE-----\n"+body+"\n-----END CERTIFICATE-----\n").getBytes(StandardCharsets.US_ASCII));
        }catch(GeneralSecurityException failure){throw new IOException(failure);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException(interrupted);}
        finally{
            if(process!=null&&process.isAlive())process.destroyForcibly();
            Files.deleteIfExists(file);
        }
    }

    String fingerprint()throws IOException{return UserAccount.hexHash(pem);}
    Map<String,Object> sign(String challenge)throws IOException{
        try{
            var signer=Signature.getInstance("SHA256withRSA");
            signer.initSign(key);
            signer.update(("giantsRemote-file-access-v1\n"+challenge).getBytes(StandardCharsets.US_ASCII));
            return Map.of("controlPem",Base64.getEncoder().encodeToString(pem),
                    "controlProof",Base64.getEncoder().encodeToString(signer.sign()));
        }catch(GeneralSecurityException failure){throw new IOException(failure);}
    }
}
