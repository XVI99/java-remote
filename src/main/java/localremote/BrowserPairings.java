package localremote;

import com.sun.net.httpserver.Headers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** Opaque, revocable browser credentials for the private listener. Serialized by RemoteServer. */
final class BrowserPairings {
    // Browsers can cap persistent cookies. Renew on successful remembered connections;
    // the host-side grant itself has no time-based expiry.
    private static final long COOKIE_MAX_AGE = 365L * 24 * 60 * 60;
    private static final int MAX_BROWSERS = 8;
    private static final Pattern CREDENTIAL = Pattern.compile("[A-Za-z0-9_-]{32}");
    private final String name, tokenBinding;
    private final Path file;
    private Set<String> entries = new LinkedHashSet<>();

    static BrowserPairings open(String authority, boolean demo, String configuredToken) throws IOException {
        String local = System.getenv("LOCALAPPDATA");
        Path root = local == null || local.isBlank() ? Path.of(System.getProperty("user.home"), ".java-remote")
                : Path.of(local, "JavaRemote");
        String scope = (demo ? "demo-" : "desktop-") + authority.replace(':', '-');
        return new BrowserPairings(root.resolve("browser-pairings").resolve(scope + ".txt"), scope, configuredToken);
    }

    private BrowserPairings(Path file, String scope, String configuredToken) throws IOException {
        this.file = file;
        this.name = "jr-pair-" + scope;
        // A startup-generated pairing code is temporary; an explicitly configured code binds
        // the grants so switching to a different configured code rejects earlier credentials.
        this.tokenBinding = configuredToken;
        boolean migrate = false;
        long now = Instant.now().getEpochSecond();
        try (var in = Files.newInputStream(file)) {
            byte[] saved = in.readNBytes(2049);
            if (saved.length > 2048) throw new IOException("Pairing state exceeds size limit");
            for (String line : new String(saved, StandardCharsets.US_ASCII).lines().toList()) {
                if (line.isEmpty()) continue;
                if (!line.matches("[a-f0-9]{64}( [0-9]{1,12})?")) throw new IOException("Invalid pairing state");
                if (line.length() > 64) {
                    migrate = true;
                    // Carry forward valid grants only; never revive an expired legacy grant.
                    if (Long.parseLong(line.substring(65)) <= now) continue;
                }
                entries.add(line.substring(0, 64));
                if (entries.size() > MAX_BROWSERS) throw new IOException("Too many browser pairings");
            }
        } catch (NoSuchFileException ignored) { /* First pairing has not happened yet. */ }
        if (migrate) save(entries);
    }

    String credentialFrom(Headers headers) {
        String raw = null;
        for (String line : headers.getOrDefault("Cookie", List.of())) {
            if (line.length() > 8192) return null;
            for (String item : line.split(";")) {
                String field = item.strip();
                if (!field.startsWith(name + "=")) continue;
                if (raw != null) return null; // Ambiguous cookie: fail closed.
                raw = field.substring(name.length() + 1);
                if (!CREDENTIAL.matcher(raw).matches()) return null;
            }
        }
        return raw;
    }

    String key(String credential) {
        try {
            // The random 192-bit browser credential is never stored on the host, nor is
            // the pairing code. Scope separates desktop/DEMO and listener addresses.
            byte[] bytes = (name + "\n" + credential + "\n" + tokenBinding).getBytes(StandardCharsets.US_ASCII);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    boolean active(String key) {
        return key != null && entries.contains(key);
    }

    void remember(String previous, String key) throws IOException {
        Set<String> next = new LinkedHashSet<>(entries);
        next.remove(previous);
        next.remove(key);
        if (next.size() >= MAX_BROWSERS) next.remove(next.iterator().next());
        next.add(key);
        save(next);
    }

    void forget(String key) throws IOException {
        if (key == null || !entries.contains(key)) return;
        Set<String> next = new LinkedHashSet<>(entries);
        next.remove(key);
        save(next);
    }

    String cookie(String credential) {
        // This listener is HTTP inside the encrypted tailnet (or on loopback). Never
        // enable this path in public mode; Secure would break private IPv4 HTTP.
        return name + "=" + (credential == null ? "" : credential) + "; Max-Age="
                + (credential == null ? 0 : COOKIE_MAX_AGE) + "; Path=/api; HttpOnly; SameSite=Strict";
    }

    private void save(Set<String> next) throws IOException {
        StringBuilder text = new StringBuilder();
        next.forEach(key -> text.append(key).append('\n'));
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "pair-", ".tmp");
        try {
            Files.writeString(temp, text, StandardCharsets.US_ASCII);
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
            entries = next;
        } finally { Files.deleteIfExists(temp); }
    }
}
