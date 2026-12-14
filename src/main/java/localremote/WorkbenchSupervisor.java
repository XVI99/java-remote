package localremote;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** Lives only for the current foreground launch. Closing the prompt stops recovery. */
final class WorkbenchSupervisor {
    // The wrapped event loop returns this on a clean exit. Forced termination may return zero.
    static final int CLEAN_EXIT = 0x4a52;
    static final int UPDATED_EXIT = 0x4a53;
    static final long WINDOW_MS = 120_000;
    private static final int[] DELAYS = {3, 6, 12};
    private static final String ALREADY_RUNNING = "giantsRemote 工作台已在运行。\n"
            + "如需切换版本，请右键单击系统托盘中的 giantsRemote 图标，选择「退出」后再打开。旧版请在关闭工作台时选择「退出应用」。";

    static void launch(Path client) throws IOException {
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.isBlank() || !Path.of(local).isAbsolute())
            throw new IOException("无法读取本机用户数据目录。");
        Path root = Path.of(local, "JavaRemote").normalize();
        var builder = new ProcessBuilder(client.toString()).directory(client.getParent().toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("JRC_WORKBENCH_SUPERVISED", "1");
        var updated = new AtomicBoolean();
        try (var lease = claim(root)) {
            // Older packages predate the lease. Check once, before starting our first client.
            try (var processes = ProcessHandle.allProcesses()) {
                if (processes.anyMatch(process -> runningWorkbench(root, client, process)))
                    throw new IOException(ALREADY_RUNNING);
            }
            supervise(() -> {
                int status=builder.start().waitFor();
                if(status!=UPDATED_EXIT)return status;
                updated.set(true);
                return CLEAN_EXIT;
            }, WorkbenchSupervisor::countdown,
                    () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        if(updated.get()){
            // Wait for the old client to exit and drop the workbench lock first.
            try(var updates=DeviceUpdates.load()){
                if(updates==null)throw new IOException("无法验证新版启动文件。");
                var exe=updates.verifiedRestart();
                new ProcessBuilder(exe.toString()).directory(exe.getParent().toFile()).start();
            }
        }
    }

    // Keep the file across launches. Closing the channel releases the OS lock, including after a crash.
    static FileChannel claim(Path root) throws IOException {
        Files.createDirectories(root);
        var channel = FileChannel.open(root.resolve("workbench.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean acquired = false;
        try {
            try { acquired = channel.tryLock() != null; }
            catch (OverlappingFileLockException alreadyOwned) { /* Same JVM. */ }
            if (!acquired) throw new IOException(ALREADY_RUNNING);
            return channel;
        } finally {
            if (!acquired) channel.close();
        }
    }

    private static boolean runningWorkbench(Path root, Path client, ProcessHandle process) {
        var info = process.info();
        try {
            Path candidate = info.command().map(Path::of).orElse(null);
            if (candidate == null || !matchesClient(root, client, candidate)) return false;
            try (var family = Stream.concat(process.parent().stream(), process.children())) {
                return isMainClient(candidate, info.arguments().orElse(null),
                        family.flatMap(relative -> relative.info().command().stream()).map(Path::of))
                        && process.isAlive();
            }
        } catch (InvalidPathException ignored) {
            return false;
        }
    }

    static boolean matchesClient(Path root, Path client, Path candidate) {
        if (!candidate.isAbsolute() || (!candidate.endsWith("JavaRemoteClient.exe") && !candidate.endsWith("giantsRemoteClient.exe"))) return false;
        if (candidate.equals(client.normalize())) return true;
        Path packages = root.resolve("packages");
        if (!candidate.startsWith(packages)) return false;
        Path relative = packages.relativize(candidate);
        return relative.getNameCount() == 3 && relative.getName(0).toString().matches("[a-fA-F0-9]{64}")
                && (relative.endsWith("Client/JavaRemoteClient.exe") || relative.endsWith("Client/giantsRemoteClient.exe"));
    }

    static boolean isMainClient(Path candidate, String[] arguments, Stream<Path> family) {
        if (arguments != null) return arguments.length == 0;
        // Windows can omit arguments. Only the workbench has an adjacent Java launcher as
        // its parent or local-access child. Stream workers have the Qt client as their parent.
        Path app = candidate.getParent().getParent();
        return family.anyMatch(path -> path.equals(app.resolve("giantsRemote.exe"))
                || path.equals(app.resolve("giantsRemote/giantsRemote.exe"))
                || path.equals(app.resolve("JavaRemote.exe"))
                || path.equals(app.resolve("JavaRemote/JavaRemote.exe")));
    }

    interface Run { int startAndWait() throws IOException, InterruptedException; }
    static void supervise(Run run, IntPredicate restart, LongSupplier clock) throws IOException, InterruptedException {
        var recent = new ArrayDeque<Long>();
        while (run.startAndWait() != CLEAN_EXIT) {
            long now = clock.getAsLong();
            while (!recent.isEmpty() && now - recent.peekFirst() >= WINDOW_MS) recent.removeFirst();
            if (recent.size() >= DELAYS.length)
                throw new IOException("工作台连续异常退出，已停止自动重启。请检查运行环境后重新打开应用。");
            if (!restart.test(DELAYS[recent.size()])) return;
            recent.addLast(clock.getAsLong());
        }
    }

    private static boolean countdown(int seconds) {
        var retry = new AtomicBoolean();
        try {
            SwingUtilities.invokeAndWait(() -> {
                String cancel = "退出应用";
                var pane = new JOptionPane(message(seconds), JOptionPane.WARNING_MESSAGE,
                        JOptionPane.DEFAULT_OPTION, null, new Object[]{cancel}, cancel);
                var dialog = pane.createDialog("giantsRemote");
                var timer = new Timer(1000, null);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                timer.addActionListener(event -> {
                    if (!dialog.isShowing()) return;
                    long remaining = deadline - System.nanoTime();
                    if (remaining > 0) pane.setMessage(message((remaining + 999_999_999L) / 1_000_000_000L));
                    else { retry.set(true); dialog.dispose(); }
                });
                timer.start();
                try { dialog.setVisible(true); }
                finally { timer.stop(); dialog.dispose(); }
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.lang.reflect.InvocationTargetException unavailable) {
            return false;
        }
        return retry.get();
    }

    private static String message(long seconds) {
        return "工作台异常退出，将在 " + seconds + " 秒后重新打开。";
    }
}
