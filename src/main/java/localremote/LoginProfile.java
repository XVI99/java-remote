package localremote;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

/** One local account. Only a salted password verifier is written to disk. */
final class LoginProfile {
    private static final Pattern PHONE = Pattern.compile("[+]?[0-9]{8,15}");
    private static final int ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String phone, binding;
    private final byte[] salt, verifier;

    private LoginProfile(String phone, byte[] salt, byte[] verifier, String binding) {
        this.phone = phone;
        this.salt = salt;
        this.verifier = verifier;
        this.binding = binding;
    }

    static Path defaultPath() {
        String local = System.getenv("LOCALAPPDATA");
        Path dir = local == null || local.isBlank() ? Path.of(System.getProperty("user.home"), ".java-remote")
                : Path.of(local, "JavaRemote");
        return dir.resolve("desktop-login.properties");
    }

    static LoginProfile create(String phone, char[] password) {
        phone = phone == null ? "" : phone.strip();
        if (!PHONE.matcher(phone).matches()) throw new IllegalArgumentException("请输入 8–15 位手机号，可带 +。");
        if (!validPassword(password) || Arrays.equals(password, phone.replaceFirst("^[+]", "").toCharArray())
                || Arrays.equals(password, phone.toCharArray())) {
            throw new IllegalArgumentException("密码需 8–128 个字符，不能和手机号相同，也不能含控制字符。");
        }
        byte[] salt = random(16);
        String binding = Base64.getUrlEncoder().withoutPadding().encodeToString(random(24));
        return new LoginProfile(phone, salt, derive(password, salt), binding);
    }

    static LoginProfile load(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(4097);
            if (bytes.length > 4096) throw new IOException("Invalid desktop login profile");
            Properties p = new Properties();
            p.load(new ByteArrayInputStream(bytes));
            if (!"1".equals(p.getProperty("format"))) throw new IOException("Unsupported desktop login profile");
            String phone = p.getProperty("phone", ""), binding = p.getProperty("binding", "");
            byte[] salt = Base64.getDecoder().decode(p.getProperty("salt", ""));
            byte[] verifier = Base64.getDecoder().decode(p.getProperty("verifier", ""));
            if (!PHONE.matcher(phone).matches() || !binding.matches("[A-Za-z0-9_-]{32}")
                    || salt.length != 16 || verifier.length != 32) throw new IOException("Invalid desktop login profile");
            return new LoginProfile(phone, salt, verifier, binding);
        } catch (IllegalArgumentException e) { throw new IOException("Invalid desktop login profile"); }
    }

    void save(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "login-", ".tmp");
        try {
            Properties p = new Properties();
            p.setProperty("format", "1");
            p.setProperty("phone", phone);
            p.setProperty("salt", Base64.getEncoder().encodeToString(salt));
            p.setProperty("verifier", Base64.getEncoder().encodeToString(verifier));
            p.setProperty("binding", binding);
            try (var out = Files.newOutputStream(temporary)) { p.store(out, "Local Java Remote login"); }
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    String phone() { return phone; }
    String pairingBinding() { return "account-" + binding; }

    /** A deliberate password change creates a new pairing generation. */
    LoginProfile withNewPassword(char[] current, char[] replacement) {
        if (!matches(phone, current)) throw new IllegalArgumentException("当前密码不正确。");
        if (Arrays.equals(current, replacement)) throw new IllegalArgumentException("新密码需与当前密码不同。");
        return create(phone, replacement);
    }

    boolean matches(String submittedPhone, char[] submittedPassword) {
        if (submittedPhone == null || !PHONE.matcher(submittedPhone).matches() || !validPassword(submittedPassword)) return false;
        byte[] candidate = derive(submittedPassword, salt);
        try {
            boolean samePhone = MessageDigest.isEqual(phone.getBytes(StandardCharsets.US_ASCII),
                    submittedPhone.getBytes(StandardCharsets.US_ASCII));
            return samePhone & MessageDigest.isEqual(verifier, candidate);
        } finally { Arrays.fill(candidate, (byte) 0); }
    }

    private static boolean validPassword(char[] password) {
        if (password == null || password.length < 8 || password.length > 128) return false;
        for (char c : password) if (Character.isISOControl(c)) return false;
        return true;
    }

    private static byte[] derive(char[] password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, ITERATIONS, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("Password verifier unavailable", e); }
        finally { spec.clearPassword(); }
    }

    private static byte[] random(int count) {
        byte[] result = new byte[count];
        RANDOM.nextBytes(result);
        return result;
    }
}
