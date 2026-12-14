package localremote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Receiver-owned destinations. Only an opaque selection goes to a directly authenticated peer. */
final class TransferInboxes {
    static final String DEFAULT = "default";
    record Destination(String token, Path path, String identity) {
        boolean custom() { return !identity.isEmpty(); }
        void prepare() throws IOException { TransferStorage.prepareInbox(path, identity); }
    }

    private final Destination standard;
    private final Path settings;
    private final SunshineSecretStore secrets;
    private final String binding;
    private volatile Destination current;
    // Navigation belongs to the local user. Never change the advertised inbox or
    // let an incoming browser request rewrite the owner's last-used directory.
    private final Map<String,String> locations = new java.util.HashMap<>();

    TransferInboxes(Path inbox) {
        this(inbox, null, "", null);
    }

    TransferInboxes(Path inbox, Path accountDirectory, String scope, SunshineSecretStore secrets) {
        standard = new Destination(DEFAULT, inbox.toAbsolutePath().normalize(), "");
        settings = accountDirectory == null ? null : accountDirectory.resolve("inbox-" + scope + ".dpapi");
        binding = "giantsRemote-Inbox-" + scope;
        this.secrets = secrets;
        current = load();
    }

    static boolean customToken(String value) {
        return value != null && value.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    }

    Destination current() { return current; }

    /** Per-transfer disk destination. This never changes the remembered inbox. */
    static Destination selectPath(String absolute)throws IOException{
        var path=TransferPaths.checked(absolute,true);
        if(path.getParent()==null)throw new IOException("请选择磁盘下的普通文件夹。");
        return new Destination(DEFAULT,path,TransferStorage.inboxIdentity(path));
    }

    String advertised() {
        var selected = current;
        return selected == null ? "unavailable" : selected.token();
    }

    Destination resolve(String token) throws IOException {
        var selected = current;
        if (DEFAULT.equals(token)) return standard;
        // Older senders use the receiver's preference. A stale explicit
        // selection never falls back to another folder.
        if (selected != null && (token.isEmpty() || selected.token().equals(token))) return selected;
        throw new IOException("接收目录已更改或不可用，请重新选择。");
    }

    synchronized void choose(String path) throws IOException {
        if (path.isBlank()) throw new IOException("请选择接收目录。");
        try {
            var folder = Path.of(path);
            var identity = TransferStorage.inboxIdentity(folder);
            if (folder.equals(standard.path())) {
                reset();
                return;
            }
            var previous = current;
            if (previous != null && previous.path().equals(folder) && previous.identity().equals(identity)) return;
            var next = new Destination(UUID.randomUUID().toString(), folder, identity);
            if (settings != null) save(next);
            current = next;
        } catch (IOException | RuntimeException unavailable) {
            throw new IOException("无法使用所选目录。请选择可写的本机普通文件夹，避免根目录、链接或网络驱动器。");
        }
    }

    synchronized void reset() throws IOException {
        try {
            if (settings != null) Files.deleteIfExists(settings);
            current = standard;
        } catch (IOException failed) {
            throw new IOException("无法恢复默认接收目录，请检查设置文件权限。");
        }
    }

    private Destination load() {
        if (settings == null || Files.notExists(settings, NOFOLLOW_LINKS)) return standard;
        byte[] plain = null;
        try {
            if (!Files.isRegularFile(settings, NOFOLLOW_LINKS) || Files.size(settings) > 65536) return null;
            plain = secrets.unprotect(Files.readAllBytes(settings), binding);
            var record = Json.object(new String(plain, UTF_8));
            if (!(record.get("token") instanceof String token) || !customToken(token) ||
                    !(record.get("path") instanceof String path) || path.isBlank() || path.length() > 4096 ||
                    !(record.get("identity") instanceof String identity) || identity.isBlank()) return null;
            // A removable disk may be offline on login. Only touch the actual
            // volume when opening the folder or preparing a delivery.
            return new Destination(token, Path.of(path), identity);
        } catch (IOException | RuntimeException invalid) {
            return null;
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    private String locationKey(String peer) throws IOException {
        return UserAccount.hexHash((binding + "\n" + peer).getBytes(UTF_8));
    }

    synchronized String location(String peer) {
        if (locations.containsKey(peer)) return locations.get(peer);
        if (settings == null) return TransferPaths.DESKTOP;
        byte[] plain = null;
        try {
            String key = locationKey(peer);
            var file = settings.resolveSibling("folder-" + key + ".dpapi");
            if (Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= 65536) {
                plain = secrets.unprotect(Files.readAllBytes(file), key);
                String path = new String(plain, UTF_8);
                if (TransferPaths.parse(path).getParent() != null) {
                    locations.put(peer, path);
                    return path;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // A missing or damaged preference should never block browsing.
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
        return TransferPaths.DESKTOP;
    }

    synchronized void remember(String peer, String path) {
        try {
            if (path.isEmpty() || path.equals(locations.get(peer)) || TransferPaths.parse(path).getParent() == null) return;
            locations.put(peer, path);
            if (settings == null) return;
            String key = locationKey(peer);
            saveRecord(settings.resolveSibling("folder-" + key + ".dpapi"), key, path.getBytes(UTF_8));
        } catch (IOException | RuntimeException ignored) {
            // Session-only if local storage isn't writable.
        }
    }

    private void save(Destination folder) throws IOException {
        byte[] plain = Json.stringify(Map.of("token",folder.token(), "path",folder.path().toString(),
                "identity",folder.identity())).getBytes(UTF_8);
        saveRecord(settings, binding, plain);
    }

    private void saveRecord(Path file, String context, byte[] plain) throws IOException {
        var temp = file.resolveSibling(".inbox-" + UUID.randomUUID() + ".tmp");
        try {
            byte[] encrypted = secrets.protect(plain, context);
            Files.write(temp, encrypted, StandardOpenOption.CREATE_NEW);
            SunshineManagedProfile.secureNew(temp);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Arrays.fill(plain, (byte) 0);
            Files.deleteIfExists(temp);
        }
    }
}
