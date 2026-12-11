package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;

/** Read-only, fail-closed local-console/Default-desktop check. Never switches desktop or session. */
final class InteractiveDesktopCheck {
    private InteractiveDesktopCheck() { }

    static int requireUnlockedDefault() throws IOException {
        if (!NativeDisplays.supportsPlatform()) throw new IOException("Interactive Windows console required");
        try (Memory session = new Memory(4)) {
            Kernel32 kernel = Kernel32.INSTANCE;
            if (kernel.ProcessIdToSessionId(kernel.GetCurrentProcessId(), session) == 0) fail();
            int own = session.getInt(0);
            if (own == 0 || own != kernel.WTSGetActiveConsoleSessionId()) fail();
            // WTSActive (0), local console protocol (0); RDP/reconnected remote sessions are not approved.
            if (query(own, 8, 4) != 0 || query(own, 16, 2) != 0) fail();
            User32 user = User32.INSTANCE;
            if (!"WinSta0".equalsIgnoreCase(name(user.GetProcessWindowStation()))
                    || !"Default".equalsIgnoreCase(name(user.GetThreadDesktop(kernel.GetCurrentThreadId())))) fail();
            Pointer desktop = user.OpenInputDesktop(0, 0, 1); // DESKTOP_READOBJECTS only.
            if (desktop == null) fail();
            try {
                if (!"Default".equalsIgnoreCase(name(desktop))) fail();
                // Recheck console identity after opening the input desktop (no cross-session fallback).
                if (own != kernel.WTSGetActiveConsoleSessionId()) fail();
            } finally {
                if (user.CloseDesktop(desktop) == 0) fail();
            }
            return own;
        } catch (RuntimeException | LinkageError unavailable) {
            throw new IOException("Interactive desktop verification unavailable", unavailable);
        }
    }

    private static int query(int session, int info, int bytes) throws IOException {
        try (Memory result = new Memory(Native.POINTER_SIZE); Memory length = new Memory(4)) {
            result.clear();length.clear();
            if (Wtsapi32.INSTANCE.WTSQuerySessionInformationW(null, session, info, result, length) == 0) fail();
            Pointer data = result.getPointer(0);
            try {
                if (data == null || length.getInt(0) != bytes) fail();
                return bytes == 2 ? Short.toUnsignedInt(data.getShort(0)) : data.getInt(0);
            } finally { if (data != null) Wtsapi32.INSTANCE.WTSFreeMemory(data); }
        }
    }

    private static String name(Pointer object) throws IOException {
        if (object == null) { fail();return ""; }
        try (Memory text = new Memory(512); Memory needed = new Memory(4)) {
            text.clear();needed.clear();
            if (User32.INSTANCE.GetUserObjectInformationW(object, 2, text, (int) text.size(), needed) == 0
                    || needed.getInt(0) < 2 || needed.getInt(0) > text.size() || (needed.getInt(0) & 1) != 0) fail();
            int chars = needed.getInt(0) / 2;
            if (text.getShort((chars - 1L) * 2) != 0) fail();
            StringBuilder value = new StringBuilder();
            for (int i = 0; i < chars - 1; i++) {
                char c = (char) text.getShort(i * 2L);
                if (c == 0) fail();
                value.append(c);
            }
            return value.toString();
        }
    }

    private static void fail() throws IOException { throw new IOException("Unlocked default local console unavailable"); }

    private interface Kernel32 extends StdCallLibrary {
        Kernel32 INSTANCE = Native.load(NativeDisplays.systemDll("kernel32"), Kernel32.class);
        int GetCurrentProcessId();
        int GetCurrentThreadId();
        int ProcessIdToSessionId(int process, Pointer session);
        int WTSGetActiveConsoleSessionId();
    }
    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load(NativeDisplays.systemDll("user32"), User32.class);
        Pointer GetProcessWindowStation();
        Pointer GetThreadDesktop(int thread);
        Pointer OpenInputDesktop(int flags, int inherit, int access);
        int CloseDesktop(Pointer desktop);
        int GetUserObjectInformationW(Pointer object, int index, Pointer buffer, int bytes, Pointer needed);
    }
    private interface Wtsapi32 extends StdCallLibrary {
        Wtsapi32 INSTANCE = Native.load(NativeDisplays.systemDll("wtsapi32"), Wtsapi32.class);
        int WTSQuerySessionInformationW(Pointer server, int session, int info, Pointer buffer, Pointer bytes);
        void WTSFreeMemory(Pointer memory);
    }
}
