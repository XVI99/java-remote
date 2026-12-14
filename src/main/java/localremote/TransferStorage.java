package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** One selected file or directory per job. Receivers resolve and pin every destination locally. */
final class TransferStorage implements AutoCloseable {
    record Entry(String path, boolean directory, long size, long modified) {}

    private static final int MAX_ENTRIES = 100_000;
    private static final Pattern UNSAFE = Pattern.compile(
            "[\\\\:*?\"<>|\\p{Cc}\\p{Cs}\u202a-\u202e\u2066-\u2069]|[ .]$|^(?i:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]) *(?:\\.|$)");
    private static final String PARTIALS = ".JavaRemote-partials";
    private final Path inbox, stage;
    private final String inboxIdentity;
    private final Map<String,Entry> complete = new HashMap<>();
    private String root;
    private Entry current;
    private FileChannel output;
    private MessageDigest digest;
    private long unhashed;
    private ByteBuffer prefixBuffer;
    private boolean ended;

    static Entry singleFile(Path source)throws IOException {
        var selected=local(source);
        directories(selected.getParent(),false);
        String name=selected.getFileName().toString();
        validateFile(name);
        var attrs=regular(selected);
        if(!attrs.isRegularFile())throw new IOException("暂不支持向 iPad 发送文件夹，请选择普通文件。");
        return new Entry(name,false,attrs.size(),attrs.lastModifiedTime().toMillis());
    }

    static List<Entry> scan(Path source) throws IOException {
        return scan(source,false);
    }
    static List<Entry> scan(Path source,boolean remote) throws IOException {
        Path selected = local(source);
        directories(selected.getParent(), false);
        var result = new ArrayList<Entry>();
        collect(selected, selected.getFileName().toString(), result,remote);
        result.sort(Comparator.comparing(Entry::path)); // Stable resume key and parent before child.
        return List.copyOf(result);
    }

    private static void collect(Path item, String path, List<Entry> result,boolean remote) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("已中断文件扫描。");
        if (result.size() >= MAX_ENTRIES) throw new IOException("单次传输最多包含 100000 个文件和目录。");
        validate(path);
        var attrs = remote?TransferPaths.visible(item):regular(item);
        result.add(new Entry(path, attrs.isDirectory(), attrs.isDirectory() ? 0 : attrs.size(),
                attrs.lastModifiedTime().toMillis()));
        if (attrs.isDirectory()) {
            try (var children = Files.newDirectoryStream(item)) {
                for (Path child : children) collect(child, path + "/" + child.getFileName(), result,remote);
            }
        }
    }

    static InputStream open(Path source, Entry entry, long offset) throws IOException {
        Path selected = local(source);
        validate(entry.path());
        Path file = selected.getParent().resolve(entry.path());
        if (!file.startsWith(selected) || entry.directory() || offset < 0 || offset > entry.size())
            throw new IOException("源文件或续传位置无效。");
        directories(file.getParent(), false);
        var attrs = regular(file);
        if (!attrs.isRegularFile() || attrs.size() != entry.size() || attrs.lastModifiedTime().toMillis() != entry.modified())
            throw new IOException("源文件已改变，请重新发送。");
        var channel = FileChannel.open(file, READ, NOFOLLOW_LINKS);
        try {
            return new FilterInputStream(Channels.newInputStream(channel.position(offset))) {
                @Override public void close() throws IOException {
                    super.close();
                    var after = regular(file);
                    if (!after.isRegularFile() || after.size() != attrs.size()
                            || !after.lastModifiedTime().equals(attrs.lastModifiedTime()))
                        throw new IOException("传输期间源文件已改变，请重新发送。");
                }
            };
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
    }

    static String id(String peerId, List<Entry> entries) {
        var hash = sha256();
        hash.update((peerId + "\0").getBytes(UTF_8));
        for (var entry : entries) {
            hash.update((entry.path() + "\0" + entry.directory() + ":" + entry.size() + ":" + entry.modified() + "\n").getBytes(UTF_8));
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    TransferStorage(Path inbox, String peerId, String id) throws IOException {
        this(inbox, peerId, id, "");
    }

    TransferStorage(Path inbox, String peerId, String id, String identity) throws IOException {
        if (peerId == null || peerId.isBlank() || id == null || !id.matches("[a-f0-9]{64}"))
            throw new IOException("传输标识无效。");
        this.inbox = local(inbox);
        String key = HexFormat.of().formatHex(sha256().digest((peerId + "\0" + id).getBytes(UTF_8)));
        this.inboxIdentity = identity;
        prepareInbox(this.inbox, identity);
        Path partials = this.inbox.resolve(PARTIALS);
        if (directory(partials, true) && java.io.File.separatorChar == '\\') {
            Files.getFileAttributeView(partials, DosFileAttributeView.class, NOFOLLOW_LINKS).setHidden(true);
        }
        stage = partials.resolve(key);
        directory(stage, true);
    }

    long begin(Entry entry) throws IOException {
        validate(entry.path());
        if (ended || entry.size() < 0 || (entry.directory() && entry.size() != 0)
                || (current != null && !current.equals(entry)))
            throw new IOException("文件顺序或长度无效。");
        String name = entry.path();
        int slash = name.lastIndexOf('/');
        if (slash < 0) {
            if (root != null && !root.equals(name)) throw new IOException("传输只能包含一个顶层项目。");
            root = name;
        } else {
            Entry parent = complete.get(name.substring(0, slash));
            if (parent == null || !parent.directory()) throw new IOException("请先传输父目录。");
        }
        if (complete.containsKey(name) || complete.size() >= MAX_ENTRIES)
            throw new IOException("文件清单无效。");
        Path file = stage.resolve(name);
        directories(file.getParent(), false);
        verifyInbox();
        if (entry.directory()) {
            directory(file, true);
            complete.put(name, entry);
            return 0;
        }
        closeOutput();
        current = entry;
        try {
            Files.createFile(file);
        } catch (FileAlreadyExistsException resume) {
            if (!regular(file).isRegularFile()) throw new IOException("续传文件无效。");
            checkSingleLink(file);
        }
        output = FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS);
        try {
            // Keep the lock through finish() so changes cannot race the streaming digest on Windows.
            try {
                if (output.tryLock() == null) throw new IOException("续传文件正在使用。");
            } catch (OverlappingFileLockException busy) {
                throw new IOException("续传文件正在使用。", busy);
            }
            if (output.size() > entry.size()) output.truncate(0);
            digest = sha256();
            unhashed = output.size();
            return unhashed;
        } catch (IOException | RuntimeException failure) {
            closeOutput();
            throw failure;
        }
    }

    /** Bounded work per request keeps a multi-GB restart responsive to pause and cancellation. */
    boolean prepare() throws IOException {
        if (output == null) throw new IOException("请先指定续传文件。");
        if (unhashed == 0) return true;
        if (prefixBuffer == null) prefixBuffer = ByteBuffer.allocate(256 * 1024);
        long started = System.nanoTime();
        do {
            int length = output.read(prefixBuffer.clear());
            if (length <= 0 || length > unhashed) throw new IOException("续传文件已改变。");
            digest.update(prefixBuffer.flip());
            unhashed -= length;
        } while (unhashed > 0 && System.nanoTime() - started < 250_000_000L);
        return unhashed == 0;
    }

    void write(long offset, byte[] data) throws IOException {
        if (output == null || offset != output.position() + unhashed || data == null || data.length > current.size() - offset)
            throw new IOException("数据块位置或长度无效。");
        while (unhashed > 0) prepare();
        var buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) output.write(buffer);
        digest.update(data);
    }

    void finish(String sha256) throws IOException {
        if (output == null || output.position() + unhashed != current.size() || output.size() != current.size())
            throw new IOException("文件尚未接收完整。");
        while (unhashed > 0) prepare();
        if (!HexFormat.of().formatHex(digest.digest()).equals(sha256)) {
            try { output.truncate(0); } finally { closeOutput(); }
            throw new IOException("文件校验失败，请重新传输。");
        }
        closeOutput();
        // Record the receiver's actual write time. A folder may wait for other files after this check.
        long written = regular(stage.resolve(current.path())).lastModifiedTime().toMillis();
        complete.put(current.path(), new Entry(current.path(), false, current.size(), written));
        current = null;
    }

    Path publish() throws IOException {
        if (ended || current != null || root == null || !complete.containsKey(root)) throw new IOException("传输尚未完成。");
        prepareInbox(inbox, inboxIdentity);
        Path item = stage.resolve(root);
        // A stale partial or a locally inserted file must never hitch a ride with a resumed folder.
        var actual = scan(item);
        if (actual.size() != complete.size()) throw new IOException("接收目录已改变。");
        for (Entry entry : actual) {
            Entry expected = complete.get(entry.path());
            if (expected == null || expected.directory() != entry.directory() || (!entry.directory() && !entry.equals(expected)))
                throw new IOException("接收文件已改变。");
        }
        for (int i = 0; i < 10000; i++) {
            Path target = inbox.resolve(i == 0 ? root : numbered(root, i, complete.get(root).directory()));
            try {
                Files.move(item, target); // Same volume. No REPLACE_EXISTING, even for an empty directory.
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            ended = true;
            try { Files.delete(stage); } catch (IOException ignored) { /* The file is already delivered. */ }
            return target;
        }
        throw new IOException("接收目录中的同名文件过多。");
    }

    private static String numbered(String name, int index, boolean directory) {
        String suffix = " (" + index + ")";
        int dot = directory ? -1 : name.lastIndexOf('.');
        if (dot <= 0 || name.length() - dot + suffix.length() >= 255) dot = name.length();
        int end = Math.min(dot, 255 - suffix.length() - (name.length() - dot));
        if (Character.isHighSurrogate(name.charAt(end - 1))) end--;
        return name.substring(0, end) + suffix + name.substring(dot);
    }

    void cancel() throws IOException {
        if (ended) return;
        close();
        directories(stage, false);
        verifyInbox();
        // Refuse reparse points before traversing or removing anything, including on cancellation.
        try (var children = Files.newDirectoryStream(stage)) {
            for (Path child : children) {
                var entries = scan(child);
                for (int i = entries.size() - 1; i >= 0; i--) Files.delete(stage.resolve(entries.get(i).path()));
            }
        }
        Files.delete(stage);
        ended = true;
    }

    /** Closing on disconnection deliberately leaves the partial for a new session. */
    @Override public void close() throws IOException {
        closeOutput();
        complete.clear();
        current = null;
        root = null;
        prefixBuffer = null;
    }

    private void closeOutput() throws IOException {
        if (output != null) {
            output.close();
            output = null;
            digest = null;
        }
    }

    private static Path local(Path item) throws IOException {
        Path path = item.toAbsolutePath().normalize();
        if (path.getParent() == null || path.toString().startsWith("\\\\")) throw new IOException("请选择本机文件或目录。");
        return path;
    }

    // Recheck directory identity on resume and publication. Explicit remote
    // selections pass the stricter fixed-volume policy before reaching here.
    static String inboxIdentity(Path path) throws IOException {
        if (!path.isAbsolute() || !path.normalize().equals(path) || path.getParent() == null ||
                path.toString().length() > 4096 || path.toString().startsWith("\\\\"))
            throw new IOException("请选择本机磁盘上的普通文件夹。");
        for (Path part : path) {
            validate(part.toString());
            if (PARTIALS.equalsIgnoreCase(part.toString())) throw new IOException("不能使用传输临时目录。");
        }
        checkVolume(path);
        directories(path, false);
        if (!Files.isWritable(path)) throw new IOException("所选目录不可写。");
        return directoryIdentity(path);
    }

    private void verifyInbox() throws IOException {
        if (!inboxIdentity.isEmpty() && !inboxIdentity.equals(directoryIdentity(inbox)))
            throw new IOException("接收目录已改变，请重新选择。");
    }

    private static String directoryIdentity(Path path) throws IOException {
        if (java.io.File.separatorChar != '\\') {
            var key = regular(path).fileKey();
            if (key == null) throw new IOException("无法验证目录标识。");
            return key.toString();
        }
        var api = Kernel.INSTANCE;
        // FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT
        var handle = api.CreateFileW(new WString("\\\\?\\" + path), 0, 7, null, 3, 0x02200000, null);
        if (handle == null || Pointer.nativeValue(handle) == -1L) throw new IOException("无法验证接收目录。");
        try (var info = new Memory(52)) {
            if (api.GetFileInformationByHandle(handle, info) == 0 || (info.getInt(0) & 0x410) != 0x10)
                throw new IOException("所选目录不是普通本地目录。");
            return Integer.toHexString(info.getInt(28)) + "-" + Integer.toHexString(info.getInt(44)) +
                    "-" + Integer.toHexString(info.getInt(48));
        } finally { api.CloseHandle(handle); }
    }

    private static void checkVolume(Path path) throws IOException {
        if (java.io.File.separatorChar != '\\') return;
        int drive = Kernel.INSTANCE.GetDriveTypeW(new WString(path.getRoot().toString()));
        if (drive != 2 && drive != 3 && drive != 6)
            throw new IOException("不支持网络驱动器或不可用的磁盘。");
    }

    static boolean fixedVolume(Path root){
        if(java.io.File.separatorChar!='\\')return true;
        String text=root.toString();
        if(text.length()!=3||text.charAt(1)!=':'||text.charAt(2)!='\\')return false;
        // A substituted drive can report DRIVE_FIXED while concealing the
        // directory it points into. Permit direct device mappings only.
        char[] mapping=new char[1024];
        var api=Kernel.INSTANCE;
        return api.QueryDosDeviceW(new WString(text.substring(0,2)),mapping,mapping.length)>0 &&
                Native.toString(mapping).startsWith("\\Device\\") && api.GetDriveTypeW(new WString(text))==3;
    }

    static void prepareInbox(Path inbox, String identity) throws IOException {
        if (identity.isEmpty()) {
            checkVolume(local(inbox));
            directories(inbox, true);
        } else if (!identity.equals(inboxIdentity(inbox))) {
            throw new IOException("接收目录已改变，请重新选择。");
        }
    }

    static void validateFile(String name) throws IOException {
        if(name==null||name.isBlank()||name.contains("/"))throw new IOException("文件名无效。");
        validate(name);
    }

    private static void validate(String path) throws IOException {
        if (path == null || path.length() > 4096) throw new IOException("文件路径无效。");
        String[] components = path.split("/", -1);
        if (components.length > 128) throw new IOException("文件夹层级过多。");
        for (String part : components) {
            if (part.isEmpty() || part.length() > 255 || UNSAFE.matcher(part).find())
                throw new IOException("文件名包含无效字符或保留名称。");
        }
    }

    static BasicFileAttributes regular(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        // On Windows a junction can report both isDirectory() and isOther().
        if (attrs.isSymbolicLink() || attrs.isOther() || !(attrs.isDirectory() || attrs.isRegularFile()))
            throw new IOException("不支持链接、重解析点或特殊文件。");
        return attrs;
    }

    private static void directories(Path path, boolean create) throws IOException {
        Path current = path.getRoot();
        for (Path part : path) {
            current = current.resolve(part);
            directory(current, create);
        }
    }

    private static boolean directory(Path path, boolean create) throws IOException {
        if (create && Files.notExists(path, NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(path);
                return true;
            } catch (FileAlreadyExistsException concurrent) { /* Check below. */ }
        }
        if (!regular(path).isDirectory()) throw new IOException("需要常规目录。");
        if (java.io.File.separatorChar == '\\' && (((int)Files.getAttribute(path, "dos:attributes", NOFOLLOW_LINKS)) & 0x400) != 0)
            throw new IOException("不支持重解析目录。");
        return false;
    }

    static void checkSingleLink(Path file) throws IOException {
        if (java.io.File.separatorChar != '\\') {
            if ((int) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) != 1) throw new IOException("续传文件存在硬链接。");
            return;
        }
        // A hard link in the staging area could otherwise cause an append to an unrelated local file.
        var api = Kernel.INSTANCE;
        var handle = api.CreateFileW(new WString("\\\\?\\" + file), 0, 7, null, 3, 0x00200000, null);
        if (handle == null || Pointer.nativeValue(handle) == -1L) throw new IOException("无法检查续传文件。");
        try (var info = new Memory(52)) {
            if (api.GetFileInformationByHandle(handle, info) == 0 || (info.getInt(0) & 0x410) != 0 || info.getInt(40) != 1)
                throw new IOException("续传文件存在链接或无法检查。");
        } finally { api.CloseHandle(handle); }
    }

    private interface Kernel extends StdCallLibrary {
        Kernel INSTANCE = Native.load(NativeDisplays.systemDll("kernel32"), Kernel.class);
        Pointer CreateFileW(WString path, int access, int sharing, Pointer security, int creation, int flags, Pointer template);
        int GetDriveTypeW(WString root);
        int QueryDosDeviceW(WString name,char[] buffer,int maxChars);
        int GetFileInformationByHandle(Pointer file, Pointer info);
        int CloseHandle(Pointer file);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
}
