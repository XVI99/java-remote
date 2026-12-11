package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

/** Inspect the reviewed MttVDD device family through local, read-only PnP queries. */
final class VirtualDisplayStatus {
    private static final int DIGCF_PRESENT = 2, SPDRP_HARDWAREID = 1, REG_MULTI_SZ = 7;
    private static final int ERROR_INVALID_DATA = 13, ERROR_INSUFFICIENT_BUFFER = 122, ERROR_NO_MORE_ITEMS = 259;
    private static final int SPINT_ACTIVE = 1, SPINT_REMOVED = 4;
    private static final int DEVICE_INFO_BYTES = 32, HARDWARE_IDS_BYTES = 16384;
    private static final int DN_STARTED = 8, DN_HAS_PROBLEM = 0x400;
    private static final int DEVPROP_TYPE_STRING = 0x12;

    enum State {
        MISSING("未检测到 VDD 设备"), RUNNING("VDD 设备已运行"),
        DEVICE_ERROR("VDD 设备未启动或有错误"), MULTIPLE("检测到多个 VDD 设备"), UNKNOWN("VDD 状态未知");

        final String label;
        State(String label) { this.label = label; }
    }

    record Adapter(String instanceId, boolean mttVdd) { }

    private VirtualDisplayStatus() { }

    static State detect() {
        if (!NativeDisplays.supportsPlatform()) return State.UNKNOWN;
        try (var displayClass = new Memory(16); var device = new Memory(DEVICE_INFO_BYTES);
                var hardwareIds = new Memory(HARDWARE_IDS_BYTES)) {
            // GUID_DEVCLASS_DISPLAY: {4d36e968-e325-11ce-bfc1-08002be10318}.
            displayClass.setInt(0, 0x4d36e968);
            displayClass.setShort(4, (short) 0xe325);
            displayClass.setShort(6, (short) 0x11ce);
            byte[] tail = {(byte) 0xbf, (byte) 0xc1, 8, 0, 0x2b, (byte) 0xe1, 3, 0x18};
            displayClass.write(8, tail, 0, tail.length);
            SetupApi setup = SetupApi.INSTANCE;
            Pointer list = setup.SetupDiGetClassDevsW(displayClass, null, null, DIGCF_PRESENT);
            if (invalidList(list)) return State.UNKNOWN;
            try {
                State result = State.MISSING;
                for (int index = 0; index < 256; ++index) {
                    resetDeviceInfo(device);
                    if (!setup.SetupDiEnumDeviceInfo(list, index, device)) {
                        return Native.getLastError() == ERROR_NO_MORE_ITEMS ? result : State.UNKNOWN;
                    }
                    if (!hasVddHardwareId(setup, list, device, hardwareIds)) continue;
                    if (result != State.MISSING) return State.MULTIPLE;
                    result = deviceState(device.getInt(20)); // SP_DEVINFO_DATA.DevInst.
                }
                return State.UNKNOWN;
            } finally {
                setup.SetupDiDestroyDeviceInfoList(list);
            }
        } catch (RuntimeException | LinkageError failure) {
            return State.UNKNOWN;
        }
    }

    /** Resolve the PnP node that exposed this CCD adapter interface. */
    static Adapter adapter(String interfacePath) {
        if (!NativeDisplays.supportsPlatform()) return null;
        try (var deviceInterface = new Memory(DEVICE_INFO_BYTES); var device = new Memory(DEVICE_INFO_BYTES);
                var hardwareIds = new Memory(HARDWARE_IDS_BYTES)) {
            SetupApi setup = SetupApi.INSTANCE;
            Pointer list = setup.SetupDiCreateDeviceInfoList(null, null);
            if (invalidList(list)) return null;
            try {
                resetDeviceInfo(deviceInterface); // SP_DEVICE_INTERFACE_DATA has the same size on x64.
                if (!setup.SetupDiOpenDeviceInterfaceW(list, new WString(interfacePath), 0, deviceInterface)
                        || (deviceInterface.getInt(20) & (SPINT_ACTIVE | SPINT_REMOVED)) != SPINT_ACTIVE) return null;
                resetDeviceInfo(device);
                // SetupAPI fills SP_DEVINFO_DATA even though the omitted interface-detail buffer is too small.
                boolean receivedDetails = setup.SetupDiGetDeviceInterfaceDetailW(list, deviceInterface, null, 0,
                        new IntByReference(), device);
                if (receivedDetails || Native.getLastError() != ERROR_INSUFFICIENT_BUFFER) return null;
                char[] id = new char[200]; // MAX_DEVICE_ID_LEN, including the terminator.
                if (!setup.SetupDiGetDeviceInstanceIdW(list, device, id, id.length, null)) return null;
                String instance = Native.toString(id);
                if (instance.isBlank() || instance.length() >= id.length) return null;
                return new Adapter(instance, hasVddHardwareId(setup, list, device, hardwareIds));
            } finally {
                setup.SetupDiDestroyDeviceInfoList(list);
            }
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
    }

    static String activeDriverInf(String instanceId) {
        if (!NativeDisplays.supportsPlatform()) return null;
        try (var key = new Memory(20); var value = new Memory(520)) {
            var devNode = new IntByReference();
            var config = ConfigManager.INSTANCE;
            if (config.CM_Locate_DevNodeW(devNode, new WString(instanceId), 0) != 0
                    || deviceState(devNode.getValue()) != State.RUNNING) return null;
            // DEVPKEY_Device_DriverInfPath: {a8b865dd-2e3d-4094-ad97-e593a70c75d6}, PID 5.
            key.setInt(0, 0xa8b865dd);
            key.setShort(4, (short) 0x2e3d);
            key.setShort(6, (short) 0x4094);
            byte[] tail = {(byte) 0xad, (byte) 0x97, (byte) 0xe5, (byte) 0x93, (byte) 0xa7, 12, 0x75, (byte) 0xd6};
            key.write(8, tail, 0, tail.length);
            key.setInt(16, 5);
            var type = new IntByReference();
            var bytes = new IntByReference((int) value.size());
            if (config.CM_Get_DevNode_PropertyW(devNode.getValue(), key, type, value, bytes, 0) != 0) return null;
            int length = bytes.getValue();
            if (type.getValue() != DEVPROP_TYPE_STRING || length < 4 || length > value.size() || length % 2 != 0
                    || value.getShort(length - 2) != 0) return null;
            String inf = value.getWideString(0);
            return inf.length() * 2 + 2 == length ? inf : null;
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
    }

    private static void resetDeviceInfo(Memory info) {
        info.clear();
        info.setInt(0, DEVICE_INFO_BYTES);
    }

    private static boolean invalidList(Pointer list) {
        return list == null || Pointer.nativeValue(list) == -1L;
    }

    private static boolean hasVddHardwareId(SetupApi setup, Pointer list, Memory device, Memory hardwareIds) {
        var type = new IntByReference();
        var size = new IntByReference();
        if (!setup.SetupDiGetDeviceRegistryPropertyW(list, device, SPDRP_HARDWAREID, type,
                hardwareIds, (int) hardwareIds.size(), size)) {
            if (Native.getLastError() == ERROR_INVALID_DATA) return false;
            throw new IllegalStateException("Could not read the device hardware IDs");
        }
        int bytes = size.getValue();
        if (type.getValue() != REG_MULTI_SZ || bytes < 4 || bytes > hardwareIds.size() || bytes % 2 != 0
                || hardwareIds.getShort(bytes - 2) != 0 || hardwareIds.getShort(bytes - 4) != 0) {
            throw new IllegalStateException("Invalid device hardware IDs");
        }
        return containsHardwareId(hardwareIds, bytes);
    }

    private static boolean containsHardwareId(Memory ids, int bytes) {
        for (int offset = 0; offset < bytes - 2 && ids.getShort(offset) != 0;) {
            String id = ids.getWideString(offset);
            if (matchesHardwareId(id)) return true;
            offset += (id.length() + 1) * 2;
        }
        return false;
    }

    static boolean matchesHardwareId(String value) {
        return "Root\\MttVDD".equalsIgnoreCase(value) || "MttVDD".equalsIgnoreCase(value);
    }

    private static State deviceState(int deviceInstance) {
        var flags = new IntByReference();
        var problem = new IntByReference();
        if (ConfigManager.INSTANCE.CM_Get_DevNode_Status(flags, problem, deviceInstance, 0) != 0) return State.UNKNOWN;
        return (flags.getValue() & (DN_STARTED | DN_HAS_PROBLEM)) == DN_STARTED ? State.RUNNING : State.DEVICE_ERROR;
    }

    private interface SetupApi extends StdCallLibrary {
        SetupApi INSTANCE = Native.load(NativeDisplays.systemDll("setupapi"), SetupApi.class);
        Pointer SetupDiGetClassDevsW(Pointer classGuid, Pointer enumerator, Pointer parent, int flags);
        Pointer SetupDiCreateDeviceInfoList(Pointer classGuid, Pointer parent);
        boolean SetupDiOpenDeviceInterfaceW(Pointer devices, WString path, int flags, Pointer deviceInterface);
        boolean SetupDiGetDeviceInterfaceDetailW(Pointer devices, Pointer deviceInterface, Pointer details,
                                                 int length, IntByReference required, Pointer info);
        boolean SetupDiGetDeviceInstanceIdW(Pointer devices, Pointer info, char[] id, int length, IntByReference required);
        boolean SetupDiEnumDeviceInfo(Pointer devices, int index, Pointer info);
        boolean SetupDiGetDeviceRegistryPropertyW(Pointer devices, Pointer info, int property, IntByReference type,
                                                 Pointer buffer, int length, IntByReference required);
        boolean SetupDiDestroyDeviceInfoList(Pointer devices);
    }

    private interface ConfigManager extends StdCallLibrary {
        ConfigManager INSTANCE = Native.load(NativeDisplays.systemDll("cfgmgr32"), ConfigManager.class);
        int CM_Get_DevNode_Status(IntByReference flags, IntByReference problem, int instance, int options);
        int CM_Locate_DevNodeW(IntByReference instance, WString instanceId, int flags);
        int CM_Get_DevNode_PropertyW(int instance, Pointer key, IntByReference type, Pointer data,
                                   IntByReference bytes, int flags);
    }
}
