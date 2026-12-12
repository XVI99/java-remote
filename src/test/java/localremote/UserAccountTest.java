package localremote;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

public final class UserAccountTest {
    public static void main(String[] args)throws Exception{
        String pasted=UserAccount.normalize("\u00a0\u2007 Ｔｅｓｔ-用户\u202f ");
        check(pasted.equals("test-用户") && pasted.equals(UserAccount.normalize(pasted)),
                "compatibility spaces normalize before trimming, including after restart");
        char[] password="synthetic-passphrase-中文".toCharArray();
        try(var first=UserAccount.fromPassword("  Ｔｅｓｔ-用户  ",password);
            var second=UserAccount.fromPassword("test-用户",password);
            var wrong=UserAccount.fromPassword("test-用户","different-synthetic-passphrase".toCharArray())){
            check(first.matches(second),"same account/password interoperates across devices");
            check(!first.matches(wrong),"different password rejected");
            byte[] challenge="server-device|client-device|fresh-nonce".getBytes(StandardCharsets.UTF_8);
            byte[] proof=first.sign("login",challenge);
            check(second.verifies("login",challenge,proof),"mutual credential proof");
            check(!wrong.verifies("login",challenge,proof),"proof requires matching password");
            check(!second.verifies("pairing",challenge,proof),"proof cannot cross action domains");
            proof[0]^=1;check(!second.verifies("login",challenge,proof),"tampered proof rejected");
            var root=Files.createTempDirectory("jrc-account-fixture-");
            first.remember(root,SunshineTestFixture.IDENTITY_STORE);
            try(var restored=UserAccount.remembered(root,SunshineTestFixture.IDENTITY_STORE)){
                check(restored!=null&&restored.matches(first),"remembered account restores without storing password");
            }
            byte[] saved=Files.readAllBytes(root.resolve("account.dpapi"));
            check(!new String(saved,StandardCharsets.UTF_8).contains(new String(password)),"password is absent from persisted payload");
            if(NativeDisplays.supportsPlatform()){
                var protectedRoot=Files.createTempDirectory("jrc-account-dpapi-fixture-");
                first.remember(protectedRoot,SunshineSecretStore.windows());
                try(var restored=UserAccount.remembered(protectedRoot,SunshineSecretStore.windows())){
                    check(restored!=null&&restored.matches(first),"Windows DPAPI restores remembered login for current user");
                }
                check(!Arrays.equals(saved,Files.readAllBytes(protectedRoot.resolve("account.dpapi"))),"OS-protected file differs from plaintext fixture payload");
            }
        }finally{Arrays.fill(password,'\0');}
        System.out.println("PASS peer account normalization, matching, domain-bound proof, tamper rejection and remembered login");
    }
    static void check(boolean condition,String reason){if(!condition)throw new AssertionError(reason);}
}
