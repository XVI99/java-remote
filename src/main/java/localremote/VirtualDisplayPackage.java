package localremote;

import com.sun.jna.Native;
import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipInputStream;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Identify the previously signature-checked AMD64 package in the Windows Driver Store. */
final class VirtualDisplayPackage {
    private static final String INF = "MttVDD.inf";
    private static final int ARCHIVE_BYTES = 189381;
    private static final String ARCHIVE_SHA256 = "9238068c6288e05445381e7bfb111d71e1a554d44f5f9293d5156d181c83c066";
    private static final List<PackageFile> REVIEWED_FILES = List.of(
            new PackageFile(INF, 4132, "2cb2bbf71a3174bc37e5e12be245eb8b767b6b3aac0ab2b36da55ccc61f943b9"),
            new PackageFile("MttVDD.cat", 13289, "ee3501e3120210e16cf198b57cac55b23f4ad41a58f597199d99c47d6a5f5ac8"),
            new PackageFile("MttVDD.dll", 388440, "b0e39e6ea01171f1dca7b047d09100400f40883ce6a4fe1b37eb80ac095d7828"));

    enum State {
        MISSING("驱动仓库中未找到 MttVDD"),
        REVIEWED("已核对驱动仓库中的 MttVDD 26.12.3.103"),
        DIFFERENT("驱动仓库中的 MttVDD 与已审核的版本不同"),
        MULTIPLE("驱动仓库中有多个 MttVDD 候选包"),
        UNKNOWN("无法核对驱动仓库中的 MttVDD");

        final String label;
        State(String label) { this.label = label; }
    }

    record Inspection(State state, String publishedInf) { }

    private VirtualDisplayPackage() { }

    static State detect() {
        return inspect().state();
    }

    static byte[] reviewedArchive(Path selected) throws IOException {
        Path path = selected.toAbsolutePath().normalize();
        if (path.toString().startsWith("\\\\") || !Files.isRegularFile(path, NOFOLLOW_LINKS)
                || !path.toRealPath().equals(path) || Files.size(path) != ARCHIVE_BYTES) {
            throw new IOException("请选择本机已审核的 MttVDD 26.12.3 x64 驱动 ZIP。");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(ARCHIVE_BYTES + 1);
        }
        if (bytes.length != ARCHIVE_BYTES || !sha256(bytes).equals(ARCHIVE_SHA256)) {
            throw new IOException("驱动 ZIP 与已审核的 MttVDD 26.12.3 x64 发行包不一致。");
        }
        return bytes;
    }

    static void extractReviewedArchive(Path selected, Path directory) throws IOException {
        var extracted = new HashSet<String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(reviewedArchive(selected)))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                for (var file : REVIEWED_FILES) {
                    if (!file.name().equals(entry.getName())) continue;
                    byte[] content = zip.readNBytes(file.bytes() + 1);
                    if (entry.isDirectory() || !extracted.add(file.name()) || content.length != file.bytes()
                            || !sha256(content).equals(file.sha256())) {
                        throw new IOException("驱动包中的文件未通过审核摘要核对。");
                    }
                    Files.write(directory.resolve(file.name()), content, StandardOpenOption.CREATE_NEW, NOFOLLOW_LINKS);
                }
                zip.closeEntry();
            }
        }
        if (extracted.size() != REVIEWED_FILES.size()) throw new IOException("驱动包缺少审核所需的文件。");
    }

    static void clearExtractedPackage(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) return;
        for (var file : REVIEWED_FILES) Files.deleteIfExists(directory.resolve(file.name()));
        Files.deleteIfExists(directory);
    }

    @FunctionalInterface
    interface Cancelled { boolean check() throws IOException; }

    /** Holds the approved bytes in place while Windows validates and stages the driver. */
    static String stageReviewed(Path source, Cancelled cancelled) throws IOException {
        if (!source.isAbsolute() || source.toString().startsWith("\\\\") || !source.equals(source.normalize())
                || !Files.isDirectory(source, NOFOLLOW_LINKS) || !source.equals(source.toRealPath())) {
            throw new IOException("驱动准备目录不是本机的常规目录。");
        }
        var handles = new ArrayList<Pointer>();
        try {
            handles.add(lockSource(source, true));
            for (var file : REVIEWED_FILES) handles.add(lockSource(source.resolve(file.name()), false));
            if (!reviewedFiles(source)) throw new IOException("待导入的驱动文件未通过审核摘要核对。");
            var existing = inspect();
            if (existing.state() == State.REVIEWED) return existing.publishedInf();
            if (existing.state() != State.MISSING) throw new IOException(existing.state().label);
            var device = VirtualDisplayStatus.detect();
            if (device != VirtualDisplayStatus.State.MISSING) throw new IOException(device.label);
            if (cancelled.check()) throw new IOException("驱动导入已取消。");

            char[] output = new char[260];
            String inf = source.resolve(INF).toString();
            if (inf.length() >= output.length) throw new IOException("驱动准备目录路径过长。");
            // SPOST_NONE and SP_COPY_NOOVERWRITE stage the INF without binding it to a device.
            boolean copied = SetupApi.INSTANCE.SetupCopyOEMInfW(new WString(inf), null, 0, 8, output,
                    output.length, null, null);
            int error = copied ? 0 : Native.getLastError();
            var installed = inspect();
            Path destination = Path.of(Native.toString(output)).getFileName();
            if (installed.state() == State.REVIEWED && (copied || error == 80) && destination != null
                    && installed.publishedInf().equalsIgnoreCase(destination.toString())) {
                return installed.publishedInf();
            }
            throw new IOException(copied ? "Windows 已处理驱动包，但驱动仓库复核未通过。"
                    : "Windows 未能预置已审核驱动（错误 " + error + "）。");
        } finally {
            for (var handle : handles) SourceFiles.INSTANCE.CloseHandle(handle);
        }
    }

    private static Pointer lockSource(Path path, boolean directory) throws IOException {
        int flags = 0x00200000 | (directory ? 0x02000000 : 0); // OPEN_REPARSE_POINT, BACKUP_SEMANTICS for directory.
        Pointer handle = SourceFiles.INSTANCE.CreateFileW(new WString(path.toString()), 0x80000000, 1, null, 3, flags, null);
        if (handle == null || Pointer.nativeValue(handle) == -1L) throw new IOException("无法锁定已审核驱动的源文件。");
        boolean checked = false;
        try (var info = new Memory(52)) {
            if (SourceFiles.INSTANCE.GetFileInformationByHandle(handle, info) == 0) {
                throw new IOException("无法确认已锁定的驱动源文件。");
            }
            int attributes = info.getInt(0);
            if ((attributes & 0x400) != 0 || ((attributes & 0x10) != 0) != directory || !directory && info.getInt(40) != 1) {
                throw new IOException("驱动源不能使用重解析点或硬链接。");
            }
            checked = true;
            return handle;
        } finally {
            if (!checked) SourceFiles.INSTANCE.CloseHandle(handle);
        }
    }

    // The driver-only package does not advertise a tablet mode by default.
    // Never write to a registry-supplied location or override an existing file.
    static TabletSettings tabletSettings() throws IOException {
        int result=DriverRegistry.INSTANCE.RegGetValueW(Pointer.createConstant((long)(int)0x80000002),
                new WString("SOFTWARE\\MikeTheTech\\VirtualDisplayDriver"), new WString("VDDPATH"),
                0xffff, null, null, new IntByReference());
        if (result!=2 && result!=3) return null; // existing override, or cannot determine
        return TabletSettings.create(Path.of("C:\\VirtualDisplayDriver"));
    }

    private interface DriverRegistry extends StdCallLibrary {
        DriverRegistry INSTANCE=Native.load(NativeDisplays.systemDll("advapi32"),DriverRegistry.class);
        int RegGetValueW(Pointer key,WString subkey,WString value,int flags,Pointer type,Pointer data,IntByReference size);
    }

    static final class TabletSettings implements AutoCloseable {
        private final Path directory, file;
        private final boolean createdDirectory;
        private final String xml;
        private Pointer lock;
        private boolean written;

        private TabletSettings(Path directory,boolean createdDirectory) {
            this.directory=directory;
            this.createdDirectory=createdDirectory;
            file=directory.resolve("vdd_settings.xml");
            xml="""
                <?xml version="1.0" encoding="UTF-8"?>
                <!-- giantsRemote temporary monitor %s -->
                <vdd_settings>
                    <monitors><count>1</count></monitors>
                    <gpu><friendlyname>default</friendlyname></gpu>
                    <global><g_refresh_rate>60</g_refresh_rate></global>
                    <resolutions>
                        <resolution><width>1920</width><height>1440</height><refresh_rate>60</refresh_rate></resolution>
                        <resolution><width>2560</width><height>1440</height><refresh_rate>60</refresh_rate></resolution>
                    </resolutions>
                </vdd_settings>
                """.formatted(java.util.UUID.randomUUID());
        }

        static TabletSettings create(Path directory) throws IOException {
            boolean created=false;
            try { Files.createDirectory(directory); created=true; }
            catch (java.nio.file.FileAlreadyExistsException existing) { /* Respect an installed driver. */ }
            var settings=new TabletSettings(directory,created);
            try {
                settings.lock=lockSource(directory,true);
                if (!Files.exists(settings.file,NOFOLLOW_LINKS)) {
                    Files.writeString(settings.file,settings.xml,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
                    settings.written=true;
                }
                return settings;
            } catch(IOException|RuntimeException error) {
                settings.close();
                throw new IOException("无法提供临时 4:3 配置，请检查虚拟显示器的驱动目录。",error);
            }
        }

        @Override public void close() {
            if (lock==null) return;
            try {
                if (written && Files.isRegularFile(file,NOFOLLOW_LINKS) && Files.size(file)<2048) {
                    try (var input=Files.newInputStream(file,NOFOLLOW_LINKS)) {
                        if (!java.util.Arrays.equals(xml.getBytes(StandardCharsets.UTF_8),input.readNBytes(2048)))return;
                    }
                    Files.delete(file);
                }
            } catch(IOException ignored) { /* Never replace or force removal of a changed or locked file. */ }
            finally {
                SourceFiles.INSTANCE.CloseHandle(lock);
                lock=null;
            }
            if (createdDirectory) {
                try { Files.delete(directory); }
                catch(IOException ignored) { /* Leave a non-empty directory intact. */ }
            }
        }
    }

    static Inspection inspect() {
        if (!NativeDisplays.supportsPlatform()) return new Inspection(State.UNKNOWN, null);
        try {
            Path system = Path.of(NativeDisplays.systemDll("setupapi")).getParent();
            Path repository = system.resolve("DriverStore").resolve("FileRepository").toRealPath();
            Path systemInfs = system.resolveSibling("INF").toRealPath();
            try (var candidates = Files.newDirectoryStream(repository, entry ->
                    entry.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("mttvdd.inf_"))) {
                var packages = candidates.iterator();
                if (!packages.hasNext()) return new Inspection(State.MISSING, null);
                Path candidate = packages.next();
                if (packages.hasNext()) return new Inspection(State.MULTIPLE, null);
                if (!Files.isDirectory(candidate, NOFOLLOW_LINKS)
                        || !candidate.toRealPath().equals(candidate)) return new Inspection(State.UNKNOWN, null);
                String published = publishedInf(candidate.resolve(INF), systemInfs);
                if (published == null) return new Inspection(State.UNKNOWN, null);
                return reviewedFiles(candidate) ? new Inspection(State.REVIEWED, published)
                        : new Inspection(State.DIFFERENT, null);
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            return new Inspection(State.UNKNOWN, null);
        }
    }

    private static String publishedInf(Path storedInf, Path systemInfs) throws IOException {
        char[] published = new char[260]; // MAX_PATH for SetupGetInfPublishedNameW.
        SetupApi setup = SetupApi.INSTANCE;
        if (!setup.SetupGetInfPublishedNameW(new WString(storedInf.toString()), published, published.length,
                null)) return null;
        Path inf = Path.of(Native.toString(published));
        // Windows can return just OEMnnn.inf. Resolve that name only inside the system INF directory.
        if (inf.getFileName() == null
                || !inf.getFileName().toString().toLowerCase(Locale.ROOT).matches("oem[0-9]+\\.inf")) return null;
        if (!inf.isAbsolute() && inf.getRoot() == null && inf.getNameCount() == 1) inf = systemInfs.resolve(inf);
        if (!systemInfs.equals(inf.getParent()) || !Files.isRegularFile(inf, NOFOLLOW_LINKS)) return null;
        char[] storeLocation = new char[260];
        if (!setup.SetupGetInfDriverStoreLocationW(new WString(inf.toString()), null, null, storeLocation,
                storeLocation.length, null)
                || !Path.of(Native.toString(storeLocation)).toRealPath().equals(storedInf.toRealPath())) return null;
        return inf.getFileName().toString();
    }

    static boolean reviewedFiles(Path directory) throws IOException {
        for (PackageFile expected : REVIEWED_FILES) {
            Path path = directory.resolve(expected.name);
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() != expected.bytes) return false;
            try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                byte[] content = input.readNBytes(expected.bytes + 1);
                if (!sha256(content).equals(expected.sha256)) return false;
            }
        }
        return true;
    }

    private static String sha256(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private record PackageFile(String name, int bytes, String sha256) { }

    private interface SetupApi extends StdCallLibrary {
        SetupApi INSTANCE = Native.load(NativeDisplays.systemDll("setupapi"), SetupApi.class);
        boolean SetupGetInfPublishedNameW(WString driverStoreLocation, char[] buffer, int size, IntByReference required);
        boolean SetupGetInfDriverStoreLocationW(WString publishedInf, Pointer platform, Pointer locale, char[] buffer,
                                               int size, IntByReference required);
        boolean SetupCopyOEMInfW(WString sourceInf, WString sourceLocation, int sourceType, int copyStyle, char[] destination,
                                 int destinationChars, IntByReference required, Pointer destinationName);
    }

    private interface SourceFiles extends StdCallLibrary {
        SourceFiles INSTANCE = Native.load(NativeDisplays.systemDll("kernel32"), SourceFiles.class);
        Pointer CreateFileW(WString filename, int access, int sharing, Pointer security, int creation, int flags, Pointer template);
        int GetFileInformationByHandle(Pointer handle, Pointer info);
        int CloseHandle(Pointer handle);
    }
}
