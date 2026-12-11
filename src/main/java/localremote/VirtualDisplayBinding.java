package localremote;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/** The session-local, revocable capture permission for one Windows software display. */
final class VirtualDisplayBinding implements AutoCloseable {
    private static final String TARGET_PREFIX = "vdd|";
    private static final String EVENT_PREFIX = "Local\\JavaRemote.VDD.";
    private static final int ERROR_ALREADY_EXISTS = 183, SYNCHRONIZE = 0x100000, WAIT_TIMEOUT = 258;
    private final Target target;
    private Pointer event;

    private VirtualDisplayBinding(Target target, Pointer event) {
        this.target = target;
        this.event = event;
    }

    static VirtualDisplayBinding open(String instanceId, String monitorPath) throws IOException {
        if (!NativeDisplays.supportsPlatform()) throw new IOException("超级屏需要 Windows x64。");
        String nonce = UUID.randomUUID().toString().replace("-", "");
        var target = parse(TARGET_PREFIX + nonce + "|" + instanceId.toUpperCase(Locale.ROOT) + "|" + monitorPath);
        var kernel = Kernel.INSTANCE;
        Pointer handle = kernel.CreateEventW(null, 1, 0, new WString(target.eventName()));
        if (handle == null) throw new IOException("无法创建超级屏捕获授权。");
        if (Native.getLastError() == ERROR_ALREADY_EXISTS) {
            kernel.CloseHandle(handle);
            throw new IOException("超级屏捕获授权标识已存在。");
        }
        return new VirtualDisplayBinding(target, handle);
    }

    synchronized Target target() throws IOException {
        if (event == null) throw new IOException("超级屏捕获授权已撤销。");
        return target;
    }

    @Override public synchronized void close() {
        if (event == null) return;
        try {
            Kernel.INSTANCE.SetEvent(event);
        } finally {
            Kernel.INSTANCE.CloseHandle(event);
            event = null;
        }
    }

    static boolean isVirtual(String selection) {
        return selection.startsWith(TARGET_PREFIX);
    }

    static Target parse(String selection) throws IOException {
        var parts = selection.split("\\|", -1);
        if (!isVirtual(selection) || parts.length != 4 || !parts[1].matches("[0-9a-f]{32}")
                || !parts[2].startsWith("SWD\\JAVAREMOTE\\") || parts[2].length() <= "SWD\\JAVAREMOTE\\".length()
                || parts[2].length() > 99 || !printable(parts[2]) || !parts[2].equals(parts[2].toUpperCase(Locale.ROOT))
                || !parts[3].startsWith("\\\\?\\DISPLAY#") || parts[3].length() >= 128 || !printable(parts[3])) {
            throw new IOException("超级屏捕获目标格式无效。");
        }
        return new Target(parts[1], parts[2], parts[3]);
    }

    private static boolean printable(String value) {
        return value.chars().allMatch(c -> c >= 33 && c <= 126);
    }

    record Target(String nonce, String instanceId, String monitorPath) {
        String selection() {
            return TARGET_PREFIX + nonce + "|" + instanceId + "|" + monitorPath;
        }

        String setting() {
            return "jrc-vdd:" + nonce + "|" + hex(instanceId) + "|" + hex(monitorPath);
        }

        private String eventName() {
            return EVENT_PREFIX + nonce + "." + hex(instanceId);
        }

        boolean isLive() {
            if (!NativeDisplays.supportsPlatform()) return false;
            var kernel = Kernel.INSTANCE;
            Pointer handle = kernel.OpenEventW(SYNCHRONIZE, 0, new WString(eventName()));
            if (handle == null) return false;
            try {
                return kernel.WaitForSingleObject(handle, 0) == WAIT_TIMEOUT;
            } finally {
                kernel.CloseHandle(handle);
            }
        }

        private static String hex(String value) {
            return HexFormat.of().formatHex(value.getBytes(StandardCharsets.US_ASCII));
        }
    }

    private interface Kernel extends StdCallLibrary {
        Kernel INSTANCE = Native.load(NativeDisplays.systemDll("kernel32"), Kernel.class);
        Pointer CreateEventW(Pointer attributes, int manualReset, int initialState, WString name);
        Pointer OpenEventW(int access, int inherit, WString name);
        int WaitForSingleObject(Pointer handle, int milliseconds);
        int SetEvent(Pointer handle);
        int CloseHandle(Pointer handle);
    }
}
