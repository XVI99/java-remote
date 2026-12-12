package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.lang.ref.Reference;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Holds the Windows software device handle that makes one JavaRemote VDD adapter present. */
final class WindowsSoftwareDisplay implements AutoCloseable {
    private static final String HARDWARE_ID = "MttVDD";
    private static final String DESCRIPTION = "JavaRemote Virtual Display";
    private static final int DRIVER_REQUIRED = 8, CREATE_INFO_BYTES = 72, MAX_DEVICE_ID_CHARS = 200;
    private final Api api;
    private final CreateCallback callback;
    private final String deviceInstanceId;
    private Pointer handle;

    private WindowsSoftwareDisplay(Api api, CreateCallback callback, Pointer handle, String deviceInstanceId) {
        this.api = api;
        this.callback = callback;
        this.handle = handle;
        this.deviceInstanceId = deviceInstanceId;
    }

    // The caller must first obtain local consent and verify the eligible staged driver package.
    static WindowsSoftwareDisplay open() throws IOException, InterruptedException {
        if (!NativeDisplays.supportsPlatform()) throw new IOException("超级屏需要 Windows x64。");
        return open(Api.INSTANCE, Duration.ofSeconds(8));
    }

    static WindowsSoftwareDisplay open(Api api, Duration timeout) throws IOException, InterruptedException {
        String instance = UUID.randomUUID().toString();
        var completion = new CompletableFuture<Creation>();
        CreateCallback callback = (handle, result, ignored, deviceId) -> {
            try {
                completion.complete(new Creation(handle, result, result == 0 ? copyDeviceId(deviceId) : null));
            } catch (RuntimeException failure) {
                completion.completeExceptionally(failure);
            }
        };
        var returnedHandle = new PointerByReference();
        try (var info = new Memory(CREATE_INFO_BYTES);
                var instanceId = wide(instance, 1);
                var hardwareIds = wide(HARDWARE_ID, 2); // MULTI_SZ, terminated by two null characters.
                var description = wide(DESCRIPTION, 1)) {
            info.clear();
            info.setInt(0, CREATE_INFO_BYTES);
            info.setPointer(8, instanceId);
            info.setPointer(16, hardwareIds);
            info.setInt(40, DRIVER_REQUIRED);
            info.setPointer(48, description);
            int result = api.SwDeviceCreate(new WString("JavaRemote"), new WString("HTREE\\ROOT\\0"), info,
                    0, null, callback, null, returnedHandle);
            if (result != 0) throw nativeFailure("无法创建超级屏设备", result);
        }
        Pointer handle = returnedHandle.getValue();
        if (handle == null) throw new IOException("Windows 未返回超级屏设备句柄。");
        boolean transferred = false;
        try {
            Creation created = completion.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (created.result() != 0) throw nativeFailure("Windows 未枚举超级屏设备", created.result());
            if (!handle.equals(created.handle()) || created.deviceId() == null) {
                throw new IOException("无法确认新超级屏的设备身份。");
            }
            var device = new WindowsSoftwareDisplay(api, callback, handle, created.deviceId());
            transferred = true;
            return device;
        } catch (TimeoutException failure) {
            throw new IOException("等待超级屏设备枚举超时。", failure);
        } catch (ExecutionException failure) {
            throw new IOException("无法读取超级屏设备身份。", failure.getCause());
        } finally {
            if (!transferred) closeHandle(api, callback, handle);
        }
    }

    String instanceId() {
        return deviceInstanceId;
    }

    @Override public synchronized void close() {
        if (handle == null) return;
        closeHandle(api, callback, handle);
        handle = null;
    }

    private static void closeHandle(Api api, CreateCallback callback, Pointer handle) {
        try {
            api.SwDeviceClose(handle);
        } finally {
            Reference.reachabilityFence(callback);
        }
    }

    private static Memory wide(String value, int terminators) {
        Memory result = new Memory((long) (value.length() + terminators) * 2);
        result.clear();
        result.setWideString(0, value);
        return result;
    }

    private static String copyDeviceId(Pointer id) {
        if (id == null) return null;
        StringBuilder value = new StringBuilder();
        for (int index = 0; index < MAX_DEVICE_ID_CHARS; index++) {
            char ch = (char) id.getShort(2L * index);
            if (ch == 0) return value.isEmpty() ? null : value.toString();
            if (Character.isISOControl(ch)) return null;
            value.append(ch);
        }
        return null;
    }

    private static IOException nativeFailure(String message, int hresult) {
        return new IOException(message + "（HRESULT 0x" + Integer.toHexString(hresult) + "）。");
    }

    private record Creation(Pointer handle, int result, String deviceId) { }

    interface CreateCallback extends StdCallLibrary.StdCallCallback {
        void invoke(Pointer handle, int result, Pointer context, Pointer deviceId);
    }

    interface Api extends StdCallLibrary {
        Api INSTANCE = Native.load(NativeDisplays.systemDll("cfgmgr32"), Api.class);
        int SwDeviceCreate(WString enumerator, WString parent, Pointer info, int propertyCount, Pointer properties,
                           CreateCallback callback, Pointer context, PointerByReference handle);
        void SwDeviceClose(Pointer handle);
    }
}
