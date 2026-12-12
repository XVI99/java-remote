package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Point;
import java.awt.Rectangle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Generic Win32 desktop geometry, independent of PrivacyGuard's stricter layout checks. */
final class NativeDisplays {
    private static final int MONITORINFOEXW_BYTES = 104;
    private static final int MAX_ENUMERATED = 256;
    private static final int MONITOR_DEFAULTTONULL = 0, MDT_EFFECTIVE_DPI = 0;
    private static final Pointer PMV2 = Pointer.createConstant(-4L);
    private static final String DISPLAY_PREFIX = "\\\\.\\DISPLAY";
    private static final Pattern ORDINAL = Pattern.compile("[0-9]+");
    private static final Comparator<Display> ORDER = Comparator.comparing((Display display) -> !display.primary())
            .thenComparing(Display::id);

    private NativeDisplays() { }

    // The handle is part of topology identity, for local capture processes only.
    record Display(String id, String deviceName, long monitorHandle, int x, int y,
                   int width, int height, int dpiX, int dpiY, boolean primary) {
        Rectangle bounds() { return new Rectangle(x, y, width, height); }

        Point desktopPoint(int localX, int localY) throws IOException {
            if (localX < 0 || localY < 0 || localX >= width || localY >= height) {
                throw new IOException("Invalid move");
            }
            return new Point(Math.addExact(x, localX), Math.addExact(y, localY));
        }
    }

    static boolean supportsPlatform() {
        return Platform.isWindows() && Platform.isIntel() && Native.POINTER_SIZE == 8;
    }

    static Display primary(List<Display> displays) {
        for (Display display : displays) if (display.primary()) return display;
        return null;
    }

    static Display find(List<Display> displays, String id) {
        for (Display display : displays) if (display.id().equals(id)) return display;
        return null;
    }

    /** Absolute pixels only. Never infer the effective display geometry from an AWT transform. */
    static List<Display> read() throws IOException {
        requirePmV2();
        List<Enumerated> enumerated = new ArrayList<>();
        if (User32.INSTANCE.EnumDisplayMonitors(null, null, (monitor, dc, rect, ignored) -> {
            if (monitor == null || rect == null || enumerated.size() == MAX_ENUMERATED) return 0;
            enumerated.add(new Enumerated(Pointer.nativeValue(monitor), rect.getInt(0), rect.getInt(4),
                    rect.getInt(8), rect.getInt(12)));
            return 1;
        }, null) == 0) {
            throw new IOException("Cannot enumerate Windows displays");
        }
        List<Display> displays = new ArrayList<>(enumerated.size());
        try (Memory info = new Memory(MONITORINFOEXW_BYTES); Memory dpi = new Memory(8)) {
            for (Enumerated candidate : enumerated) {
                Pointer handle = new Pointer(candidate.handle());
                info.clear();
                info.setInt(0, MONITORINFOEXW_BYTES);
                if (User32.INSTANCE.GetMonitorInfoW(handle, info) == 0 || !candidate.matches(info)) {
                    throw new IOException("Windows display layout changed during enumeration");
                }
                long width = (long) candidate.right() - candidate.x();
                long height = (long) candidate.bottom() - candidate.y();
                if (width <= 0 || height <= 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
                    throw new IOException("Invalid Windows display bounds");
                }
                String name = deviceName(info, 40);
                if (name == null) throw new IOException("Invalid Windows display device name");
                dpi.clear();
                // An invisible mirror/pseudo monitor may not have a reported scale. Keep it in
                // the topology signature, but never present a source without a verified scale.
                if (Shcore.INSTANCE.GetDpiForMonitor(handle, MDT_EFFECTIVE_DPI, dpi, dpi.share(4)) != 0) dpi.clear();
                displays.add(new Display(idFor(name), name, candidate.handle(), candidate.x(), candidate.y(),
                        (int) width, (int) height, dpi.getInt(0), dpi.getInt(4), (info.getInt(36) & 1) != 0));
            }
        }
        return canonical(displays);
    }

    static List<Display> canonical(List<Display> displays) throws IOException {
        Set<Long> handles = new HashSet<>();
        Set<String> ids = new HashSet<>();
        int primaries = 0;
        for (Display display : displays) {
            if (display.monitorHandle() == 0 || !handles.add(display.monitorHandle()) || !ids.add(display.id())) {
                throw new IOException("Windows display identity is ambiguous");
            }
            if (display.primary()) primaries++;
        }
        if (primaries != 1) throw new IOException("Windows primary display is unavailable");
        return displays.stream().sorted(ORDER).toList();
    }

    private record Enumerated(long handle, int x, int y, int right, int bottom) {
        boolean matches(Pointer monitorInfo) {
            return monitorInfo.getInt(4) == x && monitorInfo.getInt(8) == y
                    && monitorInfo.getInt(12) == right && monitorInfo.getInt(16) == bottom;
        }
    }

    /** szDevice / DeviceName (CCHDEVICENAME WCHARs), used for a second exact check alongside HMONITOR. */
    static String deviceName(Pointer data, long offset) {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            char c = (char) data.getShort(offset + 2L * i);
            if (c == 0) return name.isEmpty() ? null : name.toString().toUpperCase(Locale.ROOT);
            name.append(c);
        }
        return null;
    }

    static boolean validCaptureDevice(String name) {
        if (name == null || !name.startsWith(DISPLAY_PREFIX) || name.length() > DISPLAY_PREFIX.length() + 8) return false;
        String ordinal=name.substring(DISPLAY_PREFIX.length());
        return !ordinal.isEmpty()&&ordinal.charAt(0)!='0'&&ORDINAL.matcher(ordinal).matches();
    }

    private static String idFor(String deviceName) {
        if (deviceName.startsWith(DISPLAY_PREFIX)) {
            String ordinal = deviceName.substring(DISPLAY_PREFIX.length());
            if (ORDINAL.matcher(ordinal).matches()) return "display-" + ordinal;
        }
        // Nonstandard GDI names still get an ASCII, bounded and deterministic session-local ID.
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(deviceName.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** Called from the input thread while holding the worker's fresh-layout/input lock. */
    static boolean moveCursor(Display display, Point target) throws IOException {
        requirePmV2();
        // Reconfirm the pixel still resolves to exactly this monitor; never use nearest/primary.
        if (!matchesPoint(display, target.x, target.y)) return false;
        if (User32.INSTANCE.SetCursorPos(target.x, target.y) == 0) {
            throw new IOException("Windows physical cursor move failed");
        }
        return true;
    }

    static boolean cursorOn(Display display) throws IOException {
        requirePmV2();
        try (Memory point = new Memory(8)) {
            return User32.INSTANCE.GetCursorPos(point) != 0
                    && matchesPoint(display, point.getInt(0), point.getInt(4));
        }
    }

    private static boolean matchesPoint(Display display, int x, int y) {
        if (x < display.x() || y < display.y() || x >= (long) display.x() + display.width()
                || y >= (long) display.y() + display.height()) return false;
        // POINT by value is exactly one eight-byte integer on the Windows x64 ABI.
        long point = ((long) y << 32) | Integer.toUnsignedLong(x);
        return Pointer.nativeValue(User32.INSTANCE.MonitorFromPoint(point, MONITOR_DEFAULTTONULL)) == display.monitorHandle();
    }

    static DpiScope enterPmV2() throws IOException {
        if (!supportsPlatform()) throw new IOException("Windows x64 desktop APIs required");
        User32 win = User32.INSTANCE;
        Pointer previous = win.SetThreadDpiAwarenessContext(PMV2);
        if (previous == null) throw new IOException("Cannot enter per-monitor DPI awareness v2");
        DpiScope scope = new DpiScope(previous);
        try {
            requirePmV2();
            return scope;
        } catch (IOException | RuntimeException | LinkageError failure) {
            try { scope.close(); }
            catch (IOException | RuntimeException | LinkageError cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static void requirePmV2() throws IOException {
        User32 win = User32.INSTANCE;
        if (win.AreDpiAwarenessContextsEqual(win.GetThreadDpiAwarenessContext(), PMV2) == 0) {
            throw new IOException("Per-monitor DPI awareness v2 is unverified");
        }
    }

    static final class DpiScope implements AutoCloseable {
        private final Pointer previous;
        private DpiScope(Pointer previous) { this.previous = previous; }
        @Override public void close() throws IOException {
            if (User32.INSTANCE.SetThreadDpiAwarenessContext(previous) == null) {
                throw new IOException("Cannot restore thread DPI awareness");
            }
        }
    }

    static String systemDll(String name) { return SystemDirectory.PATH + '\\' + name + ".dll"; }

    private static final class SystemDirectory {
        private static final String PATH = read();
        private static String read() {
            char[] buffer = new char[32768];
            int length = Kernel32.INSTANCE.GetSystemDirectoryW(buffer, buffer.length);
            if (length <= 0 || length >= buffer.length) throw new IllegalStateException("GetSystemDirectoryW failed");
            return new String(buffer, 0, length);
        }
    }

    private interface Kernel32 extends StdCallLibrary {
        Kernel32 INSTANCE = Native.load("kernel32", Kernel32.class); // Already loaded by Windows.
        int GetSystemDirectoryW(char[] buffer, int capacity);
    }

    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load(systemDll("user32"), User32.class);
        int EnumDisplayMonitors(Pointer dc, Pointer clip, MonitorEnum callback, Pointer param);
        int GetMonitorInfoW(Pointer hMonitor, Pointer info);
        Pointer SetThreadDpiAwarenessContext(Pointer context);
        Pointer GetThreadDpiAwarenessContext();
        int AreDpiAwarenessContextsEqual(Pointer left, Pointer right);
        Pointer MonitorFromPoint(long point, int flags);
        int SetCursorPos(int x, int y);
        int GetCursorPos(Pointer point);
    }

    private interface Shcore extends StdCallLibrary {
        Shcore INSTANCE = Native.load(systemDll("shcore"), Shcore.class);
        int GetDpiForMonitor(Pointer monitor, int type, Pointer x, Pointer y);
    }

    private interface MonitorEnum extends StdCallLibrary.StdCallCallback {
        int callback(Pointer monitor, Pointer dc, Pointer rect, Pointer param);
    }
}
