package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Recovery for one explicitly approved instance in one unlocked Windows console session. */
final class SunshineRecovery {
    static final String RESUME_OPTION = "--resume-owned-sunshine";
    private static final String PREFIX = "jrc-recovery-";
    private static final String GRANT = "authorization.dpapi";
    private static final String PHYSICAL_SELECTION = "physical-selection.dpapi";
    private static final String WATCHING = "watching.json";
    private static final String TICKET = "restore-ticket.json";
    private static final String READY = "restored.json";
    private static final String TASK_XML = "task.xml";
    private static final Pattern TOKEN = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern SID = Pattern.compile("S-1-(?:[0-9]+-)+[0-9]+");
    private static final int MAX_RECORD = 16384;

    private final Path directory;
    private final Grant grant;

    private record Grant(int version, int session, String imageHash, String instanceId, String engineHash,
                         String configHash, Owner initialOwner, PhysicalFallback fallback) {}
    private record PhysicalFallback(String revision, String virtualReceipt, String physicalReceipt) {}
    private record PhysicalSelection(String current, String pending) {
        boolean permits(String receipt) { return current.equals(receipt) || !pending.isEmpty() && pending.equals(receipt); }
    }
    record Owner(long pid, long started) {}
    private record Request(String token, Owner target) {}
    record Resume(SunshineRecovery recovery, SunshineManagedProfile.Instance instance, String token) {}

    record AppImage(Path launcher, Path javaw, Path jar) {
        static AppImage locate() throws IOException {
            Path runtime = localDirectory(Path.of(System.getProperty("java.home")));
            Path root = runtime.getParent();
            if (root == null || !runtime.getFileName().toString().equalsIgnoreCase("runtime")) {
                throw new IOException("该操作需要从 giantsRemote 便携应用启动。");
            }
            Path launcher = root.resolve("giantsRemote.exe");
            Path javaw = runtime.resolve("bin/javaw.exe");
            Path jar = root.resolve("app/java-remote-desktop.jar");
            for (Path file : List.of(launcher, javaw, jar)) regularFile(file);
            return new AppImage(launcher, javaw, jar);
        }

        String fingerprint() throws IOException {
            StringBuilder result = new StringBuilder();
            for (Path file : List.of(launcher, jar, javaw, jar.resolveSibling("giantsRemote.cfg"),
                    jar.resolveSibling("jna-5.17.0.jar"))) {
                result.append(SunshineManagedProfile.digest(file));
            }
            return result.toString();
        }

        void requireMainProcess() throws IOException {
            String command = ProcessHandle.current().info().command().orElse("");
            if (command.isEmpty() || !Path.of(command).toRealPath().equals(launcher)) {
                throw new IOException("该操作只能由当前便携版 giantsRemote 主程序授权。");
            }
        }
    }

    private SunshineRecovery(Path directory, Grant grant) {
        this.directory = directory;
        this.grant = grant;
    }

    static SunshineRecovery arm(SunshineManagedProfile.Instance instance) throws IOException, InterruptedException {
        int session = InteractiveDesktopCheck.requireUnlockedDefault();
        AppImage image = AppImage.locate();
        image.requireMainProcess();
        instance.revalidate();
        PhysicalFallback fallback = null;
        if (instance.virtualDisplay()) {
            instance.requireLiveVirtualDisplay();
            String revision = UUID.randomUUID().toString();
            fallback = new PhysicalFallback(revision, instance.receiptSha(),
                    SunshineManagedProfile.planPhysicalFallback(instance,revision));
        }
        Grant grant = new Grant(fallback == null ? 3 : 2, session, image.fingerprint(), instance.id(), instance.executable().sha256(),
                instance.configSha(), currentOwner(), fallback);
        Path config = localDirectory(instance.root().resolve("config"));
        Path directory = Files.createDirectory(config.resolve(PREFIX + newToken()));
        SunshineRecovery recovery = new SunshineRecovery(directory, grant);
        boolean registered = false;
        boolean ready = false;
        try {
            var values = new java.util.LinkedHashMap<>(Map.of(
                    "version", grant.version(), "session", session, "image", grant.imageHash(),
                    "instance", grant.instanceId(), "engine", grant.engineHash(), "config", grant.configHash(),
                    "initial", ownerMap(grant.initialOwner())));
            if (fallback != null) values.put("physicalFallback", Map.of(
                    "revision", fallback.revision(), "before", fallback.virtualReceipt(), "after", fallback.physicalReceipt()));
            byte[] bytes = Json.stringify(values).getBytes(StandardCharsets.UTF_8);
            Files.write(recovery.file(GRANT), SunshineSecretStore.windows().protect(bytes, recovery.binding()),
                    StandardOpenOption.CREATE_NEW);
            if (recovery.supportsPhysicalSwitch()) {
                recovery.writePhysicalSelection(new PhysicalSelection(instance.receiptSha(), ""));
            }
            byte[] taskBytes = ("\ufeff" + recovery.taskXml(image, currentSid())).getBytes(StandardCharsets.UTF_16LE);
            Files.write(recovery.file(TASK_XML), taskBytes, StandardOpenOption.CREATE_NEW);
            scheduler("/create", "/tn", recovery.taskName(), "/xml", recovery.file(TASK_XML).toString());
            registered = true;
            scheduler("/run", "/tn", recovery.taskName());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < deadline) {
                if (recovery.active()) {
                    ready = true;
                    return recovery;
                }
                Thread.sleep(100);
            }
            throw new IOException("未收到 Windows 独立守护的确认。");
        } finally {
            if (!ready) {
                recovery.disarm();
                if (registered) recovery.removeTask();
                recovery.cleanFiles();
            }
        }
    }

    boolean active() {
        if (!armed()) return false;
        try (WatchedProcess process = open(owner(readJson(file(WATCHING))))) {
            return process != null && !process.exited(0);
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    boolean armed() { return Files.isRegularFile(file(GRANT), LinkOption.NOFOLLOW_LINKS); }

    void disarm() throws IOException {
        Files.deleteIfExists(file(GRANT));
    }

    boolean supportsPhysicalSwitch() { return grant.version() == 3; }

    void stagePhysicalSwitch(SunshineManagedProfile.Instance current,
                             SunshineManagedProfile.PhysicalDisplayChange change) throws IOException {
        requirePhysicalSelection(current);
        if (VirtualDisplayBinding.isVirtual(change.target()) || !isReceiptHash(change.receipt())
                || current.receiptSha().equals(change.receipt())) {
            throw new IOException("新的物理显示源恢复记录无效。");
        }
        writePhysicalSelection(new PhysicalSelection(current.receiptSha(), change.receipt()));
    }

    void finishPhysicalSwitch(SunshineManagedProfile.Instance current) throws IOException {
        requirePhysicalSelection(current);
        writePhysicalSelection(new PhysicalSelection(current.receiptSha(), ""));
    }

    private void requirePhysicalSelection(SunshineManagedProfile.Instance instance) throws IOException {
        AppImage image = AppImage.locate();
        image.requireMainProcess();
        requireScope(image);
        requireInstance(instance);
        if (!supportsPhysicalSwitch() || instance.virtualDisplay() || !readPhysicalSelection().permits(instance.receiptSha())
                || !active()) {
            throw new IOException("独立守护未授权当前物理显示源。");
        }
    }

    static Resume accept(String directory, String token) throws IOException, InterruptedException {
        if (!validToken(token)) throw new IOException("恢复请求无效。");
        SunshineRecovery recovery = load(Path.of(directory));
        AppImage image = AppImage.locate();
        image.requireMainProcess();
        recovery.requireScope(image);
        Owner current = currentOwner();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (recovery.active() && System.nanoTime() < deadline) {
            Request requested = recovery.request(TICKET);
            if (requested != null && requested.token().equals(token) && belongsToLaunch(image, requested.target(), current)) {
                var instance = SunshineManagedProfile.load(recovery.directory.getParent().getParent());
                return new Resume(recovery, recovery.selectInstance(instance, image), token);
            }
            Thread.sleep(100);
        }
        throw new IOException("未收到与本次启动匹配的恢复授权。");
    }

    static SunshineBackend.Snapshot restore(SunshineBackend backend, Resume resume) throws Exception {
        var recovery = resume.recovery();
        var instance = resume.instance();
        backend.configure(instance);
        var approval = new SunshineBackend.Approval(instance.id(), instance.executable().sha256(), true);
        if (!backend.verifyIntegration(approval).get(14, TimeUnit.SECONDS).integrationVerified()) {
            throw new IOException("恢复时未通过受控接口核验。");
        }
        recovery.requireScope(AppImage.locate());
        if (!recovery.active()) throw new IOException("恢复授权已撤销。");
        if (!backend.start(approval).get(14, TimeUnit.SECONDS).managedProcessAlive()) {
            throw new IOException("原受控实例未能重新启动。");
        }
        var status = awaitManagement(backend, recovery);
        if (recovery.supportsPhysicalSwitch()) recovery.finishPhysicalSwitch(instance);
        recovery.writeRequest(READY, new Request(resume.token(), currentOwner()));
        return status;
    }

    static SunshineBackend.Snapshot awaitManagement(SunshineBackend backend, SunshineRecovery recovery)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(13);
        while (System.nanoTime() < deadline && backend.status().managedProcessAlive() && recovery.armed()) {
            var snapshot = backend.probeManagement().get(5, TimeUnit.SECONDS);
            if (snapshot.managementReady()) return snapshot;
            Thread.sleep(200);
        }
        throw new IOException("原受控实例的本机管理接口未就绪。");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].equals("--watch")) return;
        SunshineRecovery recovery = load(Path.of(args[1]));
        try {
            recovery.watch();
        } finally {
            recovery.disarm();
            recovery.removeTask();
            recovery.cleanFiles();
        }
    }

    private void watch() throws Exception {
        AppImage image = AppImage.locate();
        requireScope(image);
        WatchedProcess owner = open(grant.initialOwner());
        if (owner == null) return;
        long lastRecovery = 0;
        try {
            writeJson(file(WATCHING), ownerMap(currentOwner()));
            while (armed()) {
                if (!owner.exited(400)) continue;
                owner.close();
                owner = null;
                // A launcher that becomes ready and immediately crashes repeatedly must get a manual restart.
                if (lastRecovery != 0 && System.nanoTime() - lastRecovery < TimeUnit.SECONDS.toNanos(45)) return;
                owner = restart(image);
                if (owner == null) return;
                lastRecovery = System.nanoTime();
            }
        } finally {
            if (owner != null) owner.close();
        }
    }

    private WatchedProcess restart(AppImage image) throws Exception {
        for (int delay : new int[]{1, 3, 7}) {
            if (!armed()) return null;
            TimeUnit.SECONDS.sleep(delay);
            if (!armed()) return null;
            requireScope(image);
            String token = newToken();
            Process child = new ProcessBuilder(image.launcher().toString(), RESUME_OPTION, directory.toString(), token)
                    .directory(image.launcher().getParent().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            boolean adopted = false;
            try (WatchedProcess observed = open(child.pid())) {
                if (observed == null) continue;
                Request expected = new Request(token, observed.identity());
                writeRequest(TICKET, expected);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
                while (armed() && !observed.exited(300) && System.nanoTime() < deadline) {
                    Request ready = request(READY);
                    if (ready != null && ready.token().equals(token) && belongsToLaunch(image, expected.target(), ready.target())) {
                        WatchedProcess replacement = open(ready.target());
                        if (replacement != null) {
                            adopted = true;
                            return replacement;
                        }
                    }
                }
            } finally {
                if (!adopted && armed() && child.isAlive()) {
                    // The Windows app-image launcher can start a second copy of its own executable to host the JVM.
                    child.toHandle().children().filter(process -> runsImage(process, image)).forEach(ProcessHandle::destroyForcibly);
                    child.destroyForcibly();
                    if (!child.waitFor(5, TimeUnit.SECONDS)) {
                        throw new IOException("未观察到超时的恢复进程退出。");
                    }
                }
            }
        }
        return null;
    }

    private static boolean belongsToLaunch(AppImage image, Owner launch, Owner candidate) throws IOException {
        if (launch.equals(candidate)) return true;
        try (WatchedProcess root = open(launch); WatchedProcess vm = open(candidate)) {
            if (root == null || vm == null) return false;
            return ProcessHandle.of(candidate.pid()).filter(process -> runsImage(process, image))
                    .flatMap(ProcessHandle::parent)
                    .filter(process -> process.pid() == launch.pid() && runsImage(process, image))
                    .isPresent();
        }
    }

    private static boolean runsImage(ProcessHandle process, AppImage image) {
        try {
            String command = process.info().command().orElse("");
            return !command.isEmpty() && Path.of(command).toRealPath().equals(image.launcher());
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    private void requireScope(AppImage image) throws IOException {
        if (!armed() || grant.session() != InteractiveDesktopCheck.requireUnlockedDefault()
                || !grant.imageHash().equals(image.fingerprint())) {
            throw new IOException("恢复授权与交互会话或当前应用版本不匹配。");
        }
    }

    private SunshineManagedProfile.Instance selectInstance(SunshineManagedProfile.Instance instance, AppImage image)
            throws IOException, InterruptedException {
        requireInstance(instance);
        if (supportsPhysicalSwitch()) {
            if (instance.virtualDisplay() || !readPhysicalSelection().permits(instance.receiptSha())) {
                throw new IOException("恢复授权与当前物理显示源不匹配。");
            }
            return selectPhysicalRecoverySource(instance, image);
        }
        var fallback = grant.fallback();
        if (fallback == null) {
            if (instance.virtualDisplay() || !grant.configHash().equals(instance.configSha()))
                throw new IOException("恢复授权与当前显示源不匹配。");
            return instance;
        }
        if (!instance.virtualDisplay() && fallback.physicalReceipt().equals(instance.receiptSha())) {
            SunshineManagedProfile.verifyDisplaySelection(instance,instance.displayTarget());
            return instance;
        }
        if (!instance.virtualDisplay() || !fallback.virtualReceipt().equals(instance.receiptSha())
                || !grant.configHash().equals(instance.configSha())) {
            throw new IOException("超级屏恢复授权与当前显示源不匹配。");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (true) {
            requireScope(image);
            try {
                SunshineManagedProfile.verifyRetiredVirtualDisplay(instance);
                break;
            } catch (IOException pending) {
                if (System.nanoTime() >= deadline) throw pending;
            }
            Thread.sleep(200);
        }
        requireScope(image);
        return SunshineManagedProfile.restorePhysicalFallback(instance,fallback.revision(),fallback.physicalReceipt());
    }

    private SunshineManagedProfile.Instance selectPhysicalRecoverySource(SunshineManagedProfile.Instance instance,
                                                                          AppImage image)
            throws IOException, InterruptedException {
        if (instance.displayTarget().isEmpty()) return instance;
        try {
            SunshineManagedProfile.verifyDisplaySelection(instance, instance.displayTarget());
            return instance;
        } catch (IOException unavailable) {
            if (!instance.combinedDisplays()) throw unavailable;
            long owner = currentOwner().pid();
            var loss = SunshineDisplaySwitch.observeCanvasLoss(instance, owner);
            if (loss == null) throw unavailable;
            Thread.sleep(SunshineDisplaySwitch.CANVAS_TOPOLOGY_STABLE_MS);
            requireScope(image);
            if (!loss.equals(SunshineDisplaySwitch.observeCanvasLoss(instance, owner))) {
                SunshineManagedProfile.verifyDisplaySelection(instance, instance.displayTarget());
                return instance;
            }
            var change = SunshineManagedProfile.planPhysicalDisplayChange(instance, loss.remaining());
            stagePhysicalSwitch(instance, change);
            return SunshineManagedProfile.changePhysicalDisplay(instance, change);
        }
    }

    private void requireInstance(SunshineManagedProfile.Instance instance) throws IOException {
        if (!directory.getParent().getParent().equals(instance.root()) || !grant.instanceId().equals(instance.id())
                || !grant.engineHash().equals(instance.executable().sha256())) {
            throw new IOException("恢复授权与当前受控实例不匹配。");
        }
    }

    private static SunshineRecovery load(Path path) throws IOException {
        Path directory = localDirectory(path);
        String name = directory.getFileName().toString();
        if (!name.startsWith(PREFIX) || !validToken(name.substring(PREFIX.length()))
                || !directory.getParent().getFileName().toString().equals("config")) {
            throw new IOException("恢复目录无效。");
        }
        byte[] blob = readRecord(directory.resolve(GRANT));
        byte[] plain = SunshineSecretStore.windows().unprotect(blob, "recovery-" + name);
        var data = Json.object(new String(plain, StandardCharsets.UTF_8));
        PhysicalFallback fallback = null;
        long version = number(data, "version");
        if (version == 2 && data.get("physicalFallback") instanceof Map<?,?> prior) {
            fallback = new PhysicalFallback(string(prior,"revision"),string(prior,"before"),string(prior,"after"));
        } else if (version != 1 && version != 3) {
            throw new IOException("恢复授权版本无效。");
        }
        return new SunshineRecovery(directory,
                new Grant((int)version, Math.toIntExact(number(data, "session")), string(data, "image"), string(data, "instance"),
                        string(data, "engine"), string(data, "config"), owner(data.get("initial")), fallback));
    }

    private Path file(String name) { return directory.resolve(name); }
    private String binding() { return "recovery-" + directory.getFileName(); }
    private String taskName() { return "JavaRemote-Recovery-" + directory.getFileName().toString().substring(PREFIX.length()); }

    private String taskXml(AppImage image, String sid) {
        String arguments = "-Dfile.encoding=UTF-8 -cp \"" + image.jar() + "\" "
                + SunshineRecovery.class.getName() + " --watch \"" + directory + "\"";
        return """
                <?xml version="1.0" encoding="UTF-16"?>
                <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
                  <Principals><Principal id="ConsoleUser"><UserId>%s</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
                  <Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><AllowStartOnDemand>true</AllowStartOnDemand><ExecutionTimeLimit>PT0S</ExecutionTimeLimit></Settings>
                  <Actions Context="ConsoleUser"><Exec><Command>%s</Command><Arguments>%s</Arguments><WorkingDirectory>%s</WorkingDirectory></Exec></Actions>
                </Task>
                """.formatted(sid, xml(image.javaw().toString()), xml(arguments), xml(image.launcher().getParent().toString()));
    }

    private static String xml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static Path localDirectory(Path path) throws IOException {
        Path expected = path.toAbsolutePath().normalize();
        if (expected.toString().startsWith("\\\\") || !Files.isDirectory(expected, LinkOption.NOFOLLOW_LINKS)
                || !expected.equals(expected.toRealPath())) throw new IOException("恢复需要本机的普通目录。");
        return expected;
    }

    private static void regularFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new IOException("恢复记录或便携应用文件无效。");
        }
    }

    private static String currentSid() throws IOException, InterruptedException {
        Process identity = new ProcessBuilder(systemCommand("whoami.exe"), "/user", "/fo", "csv", "/nh")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!identity.waitFor(5, TimeUnit.SECONDS) || identity.exitValue() != 0) throw new IOException("无法读取当前 Windows 账户标识。");
            var output = new String(identity.getInputStream().readNBytes(1024), StandardCharsets.US_ASCII);
            var found = SID.matcher(output);
            if (!found.find()) throw new IOException("当前 Windows 账户标识无效。");
            return found.group();
        } finally {
            if (identity.isAlive()) identity.destroyForcibly();
        }
    }

    private static String systemCommand(String name) {
        return Path.of(System.getenv("SystemRoot"), "System32", name).toString();
    }

    private static void scheduler(String... args) throws IOException, InterruptedException {
        var command = new String[args.length + 1];
        command[0] = systemCommand("schtasks.exe");
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("Windows 任务计划程序响应超时。");
            }
            if (process.exitValue() != 0) {
                String detail = new String(process.getInputStream().readNBytes(2048)).strip();
                throw new IOException("Windows 任务计划程序执行 " + args[0] + " 失败（代码 " + process.exitValue()
                        + "）" + (detail.isEmpty() ? "" : " · " + detail));
            }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void removeTask() {
        try { scheduler("/delete", "/tn", taskName(), "/f"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (IOException unavailable) { /* A task with no trigger and no authorization remains inert. */ }
    }

    private void cleanFiles() throws IOException {
        for (String name : List.of(WATCHING, TICKET, READY, TASK_XML, PHYSICAL_SELECTION)) Files.deleteIfExists(file(name));
        try (var abandoned = Files.newDirectoryStream(directory, "physical-selection-*.tmp")) {
            for (Path temporary : abandoned) {
                if (Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(temporary);
            }
        } catch (NoSuchFileException alreadyRemoved) {
            return; // The starting process and the failed watcher can both clean this directory.
        }
        Files.deleteIfExists(directory);
    }

    private static String newToken() { return UUID.randomUUID().toString().replace("-", ""); }
    private static boolean validToken(String token) { return TOKEN.matcher(token).matches(); }

    private static boolean isReceiptHash(String hash) { return hash != null && hash.matches("[0-9a-f]{64}"); }

    private PhysicalSelection readPhysicalSelection() throws IOException {
        var blob = readRecord(file(PHYSICAL_SELECTION));
        var plain = SunshineSecretStore.windows().unprotect(blob, binding() + "-physical");
        var data = Json.object(new String(plain, StandardCharsets.UTF_8));
        String current = string(data, "current");
        String pending = data.containsKey("pending") ? string(data, "pending") : "";
        if (!isReceiptHash(current) || (!pending.isEmpty() && !isReceiptHash(pending))) {
            throw new IOException("物理显示源恢复记录无效。");
        }
        return new PhysicalSelection(current, pending);
    }

    private void writePhysicalSelection(PhysicalSelection selection) throws IOException {
        var data = selection.pending().isEmpty() ? Map.of("current", selection.current())
                : Map.of("current", selection.current(), "pending", selection.pending());
        var plain = Json.stringify(data).getBytes(StandardCharsets.UTF_8);
        var bytes = ByteBuffer.wrap(SunshineSecretStore.windows().protect(plain, binding() + "-physical"));
        Path temporary = Files.createTempFile(directory, "physical-selection-", ".tmp");
        try {
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            // The separate immutable grant remains the revocation gate even if a switch races with teardown.
            Files.move(temporary, file(PHYSICAL_SELECTION), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static byte[] readRecord(Path path) throws IOException {
        regularFile(path);
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_RECORD + 1);
            if (bytes.length > MAX_RECORD) throw new IOException("恢复记录超限。");
            return bytes;
        }
    }

    private static Map<String, Object> readJson(Path path) throws IOException {
        return Json.object(new String(readRecord(path), StandardCharsets.UTF_8));
    }

    private static void writeJson(Path file, Map<String, ?> values) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), "record-", ".tmp");
        try {
            Files.writeString(temp, Json.stringify(values), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private Request request(String name) throws IOException {
        Path file = file(name);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        var data = readJson(file);
        return new Request(string(data, "token"), owner(data.get("owner")));
    }

    private void writeRequest(String name, Request request) throws IOException {
        writeJson(file(name), Map.of("token", request.token(), "owner", ownerMap(request.target())));
    }

    private static Map<String, Long> ownerMap(Owner owner) {
        return Map.of("pid", owner.pid(), "started", owner.started());
    }

    private static Owner owner(Object map) throws IOException {
        if (!(map instanceof Map<?, ?> data)) throw new IOException("恢复进程记录无效。");
        return new Owner(number(data, "pid"), number(data, "started"));
    }

    private static long number(Map<?, ?> data, String key) throws IOException {
        if (data.get(key) instanceof Long value && value > 0) return value;
        throw new IOException("恢复记录缺少数值字段。");
    }

    private static String string(Map<?, ?> data, String key) throws IOException {
        if (data.get(key) instanceof String value && !value.isEmpty()) return value;
        throw new IOException("恢复记录缺少字符串字段。");
    }

    static Owner currentOwner() throws IOException {
        try (WatchedProcess process = open(ProcessHandle.current().pid())) {
            if (process == null) throw new IOException("无法取得当前 giantsRemote 进程句柄。");
            return process.identity();
        }
    }

    static WatchedProcess open(Owner owner) throws IOException {
        WatchedProcess found = open(owner.pid());
        if (found == null || owner.equals(found.identity())) return found;
        found.close();
        return null;
    }

    static WatchedProcess open(long pid) throws IOException {
        if (pid < 1 || pid > 0xffff_ffffL) throw new IOException("Windows 进程标识无效。");
        Pointer handle = Kernel.API.OpenProcess(0x00101000, 0, (int) pid); // SYNCHRONIZE | QUERY_LIMITED_INFORMATION
        if (handle == null) return null;
        try (var times = new Memory(32)) {
            if (Kernel.API.GetProcessTimes(handle, times, times.share(8), times.share(16), times.share(24)) == 0) {
                Kernel.API.CloseHandle(handle);
                throw new IOException("无法取得 Windows 进程的创建时间。");
            }
            return new WatchedProcess(handle, new Owner(pid, times.getLong(0)));
        }
    }

    record WatchedProcess(Pointer handle, Owner identity) implements AutoCloseable {
        boolean exited(int timeoutMillis) throws IOException {
            return switch (Kernel.API.WaitForSingleObject(handle, timeoutMillis)) {
                case 0 -> true;
                case 258 -> false;
                default -> throw new IOException("Windows 进程监视失败。");
            };
        }

        @Override public void close() { Kernel.API.CloseHandle(handle); }
    }

    private interface Kernel extends StdCallLibrary {
        Kernel API = Native.load(NativeDisplays.systemDll("kernel32"), Kernel.class);
        Pointer OpenProcess(int access, int inherit, int pid);
        int GetProcessTimes(Pointer process, Pointer created, Pointer exited, Pointer kernel, Pointer user);
        int WaitForSingleObject(Pointer handle, int milliseconds);
        int CloseHandle(Pointer handle);
    }
}
