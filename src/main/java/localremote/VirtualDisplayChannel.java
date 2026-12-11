package localremote;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** One reply and one cancellation signal, shared only inside the current Windows logon session. */
final class VirtualDisplayChannel implements AutoCloseable {
    private static final int CAPACITY = 1024, HEADER = 8;
    private static final int PAGE_READWRITE = 4, MAP_WRITE = 2, MAP_READ = 4;
    private static final int SYNCHRONIZE = 0x100000, EVENT_MODIFY_STATE = 2;
    static final int WAIT_TIMEOUT = 258;
    static final Kernel WIN = Native.load(NativeDisplays.systemDll("kernel32"), Kernel.class);

    private Pointer cancel, ready, mapping, view;

    record Reply(boolean ok, String message) { }

    static VirtualDisplayChannel attach(String token, boolean controller) throws IOException {
        if (!token.matches("[a-f0-9]{32}")) throw new IOException("超级屏助手标识无效。");
        var channel = new VirtualDisplayChannel();
        boolean attached = false;
        try {
            String name = "Local\\JavaRemote.VddControl." + token;
            channel.cancel = event(name + ".cancel", SYNCHRONIZE, controller);
            channel.ready = event(name + ".ready", EVENT_MODIFY_STATE, controller);
            var mappingName = new WString(name + ".reply");
            channel.mapping = controller
                    ? newObject(WIN.CreateFileMappingW(Pointer.createConstant(-1L), null, PAGE_READWRITE, 0, CAPACITY,
                            mappingName))
                    : WIN.OpenFileMappingW(MAP_WRITE, 0, mappingName);
            if (channel.mapping == null) throw new IOException("无法连接超级屏助手的结果通道（Windows 错误 "
                    + Native.getLastError() + "）。");
            channel.view = WIN.MapViewOfFile(channel.mapping, controller ? MAP_READ : MAP_WRITE, 0, 0, CAPACITY);
            if (channel.view == null) throw new IOException("无法读取超级屏助手的结果。");
            attached = true;
            return channel;
        } finally {
            if (!attached) channel.close();
        }
    }

    Reply awaitReply(Pointer worker, int timeoutMillis) throws IOException {
        int state = waitFor(ready, worker, timeoutMillis);
        if (state == WAIT_TIMEOUT) throw new IOException("等待 Windows 超级屏助手处理超时。");
        if (state != 0) throw new IOException("超级屏助手退出，未能返回结果。");
        int type = view.getInt(0);
        int size = view.getInt(4);
        if ((type != 1 && type != 2) || size <= 0 || size > CAPACITY - HEADER)
            throw new IOException("超级屏助手返回的结果无效。");
        return new Reply(type == 1, new String(view.getByteArray(HEADER, size), StandardCharsets.UTF_8));
    }

    void reply(boolean ok, String message) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > CAPACITY - HEADER)
            throw new IOException("超级屏助手结果超出长度限制。");
        view.write(HEADER, bytes, 0, bytes.length);
        view.setInt(4, bytes.length);
        view.setInt(0, ok ? 1 : 2);
        if (WIN.SetEvent(ready) == 0) throw new IOException("无法发送超级屏助手的结果。");
    }

    boolean stopping(Pointer owner) throws IOException {
        return waitFor(cancel, owner, 0) != WAIT_TIMEOUT;
    }

    void awaitStop(Pointer owner) throws IOException {
        waitFor(cancel, owner, -1);
    }

    void cancel() {
        if (cancel != null) WIN.SetEvent(cancel);
    }

    @Override public void close() {
        if (view != null) WIN.UnmapViewOfFile(view);
        if (mapping != null) WIN.CloseHandle(mapping);
        if (ready != null) WIN.CloseHandle(ready);
        if (cancel != null) WIN.CloseHandle(cancel);
        view = mapping = ready = cancel = null;
    }

    private static Pointer event(String name, int helperAccess, boolean controller) throws IOException {
        var wide = new WString(name);
        Pointer event = controller ? newObject(WIN.CreateEventW(null, 1, 0, wide)) : WIN.OpenEventW(helperAccess, 0, wide);
        if (event == null) throw new IOException("无法连接超级屏助手的 Windows 事件。");
        return event;
    }

    private static Pointer newObject(Pointer handle) throws IOException {
        if (handle != null && Native.getLastError() == 183) {
            WIN.CloseHandle(handle);
            throw new IOException("超级屏助手的 Windows 通道已存在。");
        }
        return handle;
    }

    static int waitFor(Pointer first, Pointer second, int timeoutMillis) throws IOException {
        int result = WIN.WaitForMultipleObjects(2, new Pointer[]{first, second}, 0, timeoutMillis);
        if (result != 0 && result != 1 && result != WAIT_TIMEOUT) throw new IOException("等待超级屏助手失败。");
        return result;
    }

    interface Kernel extends StdCallLibrary {
        Pointer CreateFileMappingW(Pointer file, Pointer security, int protect, int sizeHigh, int sizeLow, WString name);
        Pointer OpenFileMappingW(int access, int inherit, WString name);
        Pointer MapViewOfFile(Pointer mapping, int access, int offsetHigh, int offsetLow, long size);
        int UnmapViewOfFile(Pointer address);
        Pointer CreateEventW(Pointer attributes, int manualReset, int initialState, WString name);
        Pointer OpenEventW(int access, int inherit, WString name);
        int SetEvent(Pointer event);
        int WaitForSingleObject(Pointer handle, int timeout);
        int WaitForMultipleObjects(int count, Pointer[] handles, int waitAll, int timeout);
        int GetExitCodeProcess(Pointer process, IntByReference code);
        int CloseHandle(Pointer handle);
    }
}
