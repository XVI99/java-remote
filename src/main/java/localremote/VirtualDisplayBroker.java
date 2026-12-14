package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static localremote.VirtualDisplayChannel.WIN;

/** An elevated device owner for one portable JavaRemote controller. */
final class VirtualDisplayBroker implements AutoCloseable {
    static final String OPTION = "--manage-one-virtual-display";
    static final String STAGE_OPTION = "--stage-reviewed-virtual-display-driver";
    private static final int READY_TIMEOUT = 36_000, REMOVE_TIMEOUT = 12_000;
    private static final int DRIVER_TIMEOUT = 60_000;
    private final VirtualDisplayChannel channel;
    private final Pointer worker;
    private final VirtualDisplayBinding.Target target;
    private boolean closed;

    private VirtualDisplayBroker(VirtualDisplayChannel channel, Pointer worker, VirtualDisplayBinding.Target target) {
        this.channel = channel;
        this.worker = worker;
        this.target = target;
    }

    static VirtualDisplayBroker open() throws IOException { return open("wide"); }

    static VirtualDisplayBroker open(String preset) throws IOException {
        Win32DisplayTopology.Mode.superScreen(preset);
        if (!NativeDisplays.supportsPlatform()) throw new IOException("超级屏需要 Windows x64。");
        var packageState = VirtualDisplayPackage.detect();
        if (packageState != VirtualDisplayPackage.State.REVIEWED) throw new IOException(packageState.label);
        var deviceState = VirtualDisplayStatus.detect();
        if (deviceState != VirtualDisplayStatus.State.MISSING) throw new IOException(deviceState.label);
        InteractiveDesktopCheck.requireUnlockedDefault();
        var app = SunshineRecovery.AppImage.locate();
        app.requireMainProcess();
        var owner = SunshineRecovery.currentOwner();
        String token = UUID.randomUUID().toString().replace("-", "");
        var channel = VirtualDisplayChannel.attach(token, true);
        Pointer worker = null;
        boolean transferred = false;
        try {
            worker = elevate(app.launcher(), owner, token, null, preset);
            var result = channel.awaitReply(worker, READY_TIMEOUT);
            if (!result.ok()) throw new IOException(result.message());
            var target = VirtualDisplayBinding.parse(result.message());
            if (!target.isLive()) throw new IOException("超级屏助手返回的捕获授权已失效。");
            var broker = new VirtualDisplayBroker(channel, worker, target);
            transferred = true;
            return broker;
        } finally {
            if (!transferred) {
                channel.cancel();
                channel.close();
                if (worker != null) WIN.CloseHandle(worker);
            }
        }
    }

    static String importDriver(Path archive) throws IOException {
        if (!NativeDisplays.supportsPlatform()) throw new IOException("超级屏需要 Windows x64。");
        var current = VirtualDisplayPackage.inspect();
        if (current.state() == VirtualDisplayPackage.State.REVIEWED) return current.publishedInf();
        if (current.state() != VirtualDisplayPackage.State.MISSING) throw new IOException(current.state().label);
        var device = VirtualDisplayStatus.detect();
        if (device != VirtualDisplayStatus.State.MISSING) throw new IOException(device.label);
        InteractiveDesktopCheck.requireUnlockedDefault();
        var app = SunshineRecovery.AppImage.locate();
        app.requireMainProcess();
        var owner = SunshineRecovery.currentOwner();
        String token = UUID.randomUUID().toString().replace("-", "");
        Path source = Files.createTempDirectory("JavaRemote-vdd-stage-").toRealPath();
        try (var channel = VirtualDisplayChannel.attach(token, true)) {
            VirtualDisplayPackage.extractReviewedArchive(archive, source);
            Pointer worker = elevate(app.launcher(), owner, token, source, null);
            try {
                var result = channel.awaitReply(worker, DRIVER_TIMEOUT);
                if (!result.ok()) throw new IOException(result.message());
                var staged = VirtualDisplayPackage.inspect();
                if (staged.state() != VirtualDisplayPackage.State.REVIEWED || !result.message().equals(staged.publishedInf())) {
                    throw new IOException("导入后未能核对 Windows 驱动仓库中的审核版包。");
                }
                return staged.publishedInf();
            } finally {
                channel.cancel();
                WIN.CloseHandle(worker);
            }
        } finally {
            try { VirtualDisplayPackage.clearExtractedPackage(source); }
            catch (IOException locked) { /* An in-flight Windows staging operation can still hold the temporary files. */ }
        }
    }

    VirtualDisplayBinding.Target target() {
        return target;
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        channel.cancel();
        try {
            var exitCode = new IntByReference();
            if (WIN.WaitForSingleObject(worker, REMOVE_TIMEOUT) != 0
                    || WIN.GetExitCodeProcess(worker, exitCode) == 0 || exitCode.getValue() != 0) {
                throw new IOException("超级屏助手未确认设备回收和原显示布局。");
            }
        } finally {
            closed = true;
            channel.close();
            WIN.CloseHandle(worker);
        }
    }

    /** Called before the normal application initializes settings, networking or windows. */
    static int runHelper(String[] args) {
        if (!NativeDisplays.supportsPlatform() || args.length == 0) return 1;
        boolean staging = STAGE_OPTION.equals(args[0]);
        if (staging ? args.length != 5 : !OPTION.equals(args[0]) || !(args.length == 4 || args.length == 5 && "tablet".equals(args[4]))) return 1;
        try {
            var expected = new SunshineRecovery.Owner(Long.parseLong(args[1]), Long.parseLong(args[2]));
            Path launcher = SunshineRecovery.AppImage.locate().launcher();
            try (var owner = SunshineRecovery.open(expected)) {
                if (owner == null || owner.exited(0) || !runsLauncher(expected.pid(), launcher)) return 1;
                try (var channel = VirtualDisplayChannel.attach(args[3], false)) {
                    return staging ? stageDriver(owner, channel, Path.of(args[4])) : ownDisplay(owner, channel,
                            Win32DisplayTopology.Mode.superScreen(args.length == 5 ? args[4] : "wide"));
                }
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            return 1;
        }
    }

    private static int stageDriver(SunshineRecovery.WatchedProcess owner, VirtualDisplayChannel channel, Path source)
            throws IOException {
        try {
            InteractiveDesktopCheck.requireUnlockedDefault();
            String registered = VirtualDisplayPackage.stageReviewed(source, () -> channel.stopping(owner.handle()));
            channel.reply(true, registered);
            return 0;
        } catch (IOException failure) {
            channel.reply(false, failure.getMessage() == null ? "超级屏驱动导入失败。" : failure.getMessage());
            return 1;
        } catch (RuntimeException | LinkageError failure) {
            channel.reply(false, "Windows 未能完成超级屏驱动导入。");
            return 1;
        }
    }

    private static boolean runsLauncher(long pid, Path launcher) throws IOException {
        var executable = ProcessHandle.of(pid).flatMap(process -> process.info().command());
        return executable.isPresent() && Path.of(executable.get()).toRealPath().equals(launcher);
    }

    private static int ownDisplay(SunshineRecovery.WatchedProcess owner, VirtualDisplayChannel channel,
                                  Win32DisplayTopology.Mode mode) throws IOException {
        if (channel.stopping(owner.handle())) return 1;
        boolean announced = false;
        try {
            InteractiveDesktopCheck.requireUnlockedDefault();
            VirtualDisplaySession session = VirtualDisplaySession.open(mode);
            try (session) {
                if (!channel.stopping(owner.handle())) {
                    channel.reply(true, session.bindCapture().selection());
                    announced = true;
                    channel.awaitStop(owner.handle());
                }
            }
            session.verifyRemoval();
            return 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!announced) channel.reply(false, "超级屏助手已中断。");
            return 1;
        } catch (IOException failure) {
            if (!announced) channel.reply(false, failure.getMessage() == null ? "超级屏助手创建失败。" : failure.getMessage());
            return 1;
        } catch (RuntimeException | LinkageError failure) {
            if (!announced) channel.reply(false, "Windows 超级屏助手未能完成设备操作。");
            return 1;
        }
    }

    private static Pointer elevate(Path launcher, SunshineRecovery.Owner owner, String token, Path driverSource, String preset) throws IOException {
        int initialized = Ole.INSTANCE.CoInitializeEx(null, 6); // Apartment-threaded, disable OLE1 DDE.
        if (initialized < 0) throw new IOException("无法初始化 Windows 权限确认。");
        String command = (driverSource == null ? OPTION : STAGE_OPTION) + " " + owner.pid() + " " + owner.started() + " " + token;
        if (driverSource != null) command += " \"" + driverSource + "\"";
        else if ("tablet".equals(preset)) command += " tablet";
        try (var request = new Memory(112); var verb = wide("runas"); var file = wide(launcher.toString());
                var arguments = wide(command);
                var directory = wide(launcher.getParent().toString())) {
            request.clear();
            request.setInt(0, 112); // SHELLEXECUTEINFOW on x64.
            request.setInt(4, 0x40 | 0x100 | 0x400); // NOCLOSEPROCESS, NOASYNC, FLAG_NO_UI.
            request.setPointer(16, verb);
            request.setPointer(24, file);
            request.setPointer(32, arguments);
            request.setPointer(40, directory);
            if (Shell.INSTANCE.ShellExecuteExW(request) == 0) {
                int error = Native.getLastError();
                throw new IOException(error == 1223 ? "已取消 Windows 管理员权限确认。"
                        : "无法启动超级屏助手（Windows 错误 " + error + "）。");
            }
            Pointer worker = request.getPointer(104);
            if (worker == null) throw new IOException("Windows 未返回超级屏助手进程句柄。");
            return worker;
        } finally {
            Ole.INSTANCE.CoUninitialize();
        }
    }

    private static Memory wide(String value) {
        var result = new Memory((value.length() + 1L) * 2);
        result.setWideString(0, value);
        return result;
    }

    private interface Shell extends StdCallLibrary {
        Shell INSTANCE = Native.load(NativeDisplays.systemDll("shell32"), Shell.class);
        int ShellExecuteExW(Pointer info);
    }

    private interface Ole extends StdCallLibrary {
        Ole INSTANCE = Native.load(NativeDisplays.systemDll("ole32"), Ole.class);
        int CoInitializeEx(Pointer reserved, int concurrency);
        void CoUninitialize();
    }
}
