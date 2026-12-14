package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Rectangle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Windows display paths, shared by source inspection and physical privacy verification. */
final class Win32DisplayTopology {
    private static final int MAX_OUTPUTS = 2, MAX_CONFIG_ENTRIES = 128;
    private static final int QDC_ONLY_ACTIVE_PATHS = 2, SM_CMONITORS = 80, SM_REMOTESESSION = 0x1000;
    private static final int PATH_BYTES = 72, MODE_BYTES = 64;
    private static final int SDC_USE_SUPPLIED_DISPLAY_CONFIG = 0x20, SDC_VALIDATE = 0x40, SDC_APPLY = 0x80;

    private Win32DisplayTopology() { }

    record Bounds(int x, int y, int width, int height) {
        Rectangle rectangle() { return new Rectangle(x, y, width, height); }

        Rectangle probeArea() {
            return new Rectangle(x + DxgiDesktopCapture.PROBE_X, y + DxgiDesktopCapture.PROBE_Y,
                    DxgiDesktopCapture.PROBE_WIDTH, DxgiDesktopCapture.PROBE_HEIGHT);
        }

        private boolean valid() {
            return width >= 320 && height >= 160 && (long) width * height <= 12_000_000L
                    && (long) x + width <= Integer.MAX_VALUE && (long) y + height <= Integer.MAX_VALUE;
        }
    }

    record Monitor(long handle, String gdiName, boolean primary, Bounds bounds) { }
    private record Enumerated(long handle, Bounds bounds) { }
    private record Endpoint(long adapter, int id) { }
    record Signal(long pixelRate, long hSync, long vSync, long active, long total, int standard, int scan) { }
    private record Path(Endpoint source, Endpoint target, String gdiName, String devicePath, Bounds bounds,
                        int technology, int baseTechnology, int rotation, int scaling, int pixelFormat, long refresh, int scan,
                        Signal signal) { }
    record Display(Monitor monitor, Path path) { }

    enum Kind { PHYSICAL, VIRTUAL, UNKNOWN }

    record Output(String targetPath, NativeDisplays.Display desktop, Kind kind, int rotation, long refresh, Signal signal,
                  VirtualDisplayStatus.Adapter adapter) { }

    record CurtainLayout(List<Monitor> covered, List<Display> paths, List<Output> identified) { }

    record Mode(int width, int height, int hz) {
        static final Mode QHD_60 = new Mode(2560, 1440, 60);

        static final Mode TABLET_60 = new Mode(1920, 1440, 60);

        static Mode superScreen(String preset) throws IOException {
            return switch (preset) {
                case "wide" -> QHD_60;
                case "tablet" -> TABLET_60;
                default -> throw new IOException("未知的超级屏模式。");
            };
        }

        boolean matches(Output output) {
            var signal = output.signal();
            return width == output.desktop().width() && height == output.desktop().height()
                    && rateMatches(output.refresh()) && signal != null && rateMatches(signal.vSync())
                    && Integer.toUnsignedLong((int) signal.active()) == width && signal.active() >>> 32 == height
                    && signal.scan() == 1; // DISPLAYCONFIG_SCANLINE_ORDERING_PROGRESSIVE.
        }

        boolean rateMatches(long frequency) {
            long denominator = frequency >>> 32;
            long numerator = Integer.toUnsignedLong((int) frequency);
            return denominator != 0 && (numerator == denominator * hz
                    || hz == 60 && numerator * 1001 == denominator * 60000);
        }
    }

    /** Read the exact active device paths. Installed drivers without active targets are absent. */
    static List<Output> inspect() throws IOException {
        return inspect(false, false);
    }

    static List<Output> inspectWithAdapters() throws IOException {
        return inspect(true, false);
    }

    /** The VDD owner can accept an empty desktop only after a successful console and topology check. */
    static List<Output> inspectForVirtualDisplay() throws IOException {
        int session = InteractiveDesktopCheck.requireUnlockedDefault();
        var available = inspect(true, true);
        if (session != InteractiveDesktopCheck.requireUnlockedDefault()) {
            throw new IOException("Windows 控制台会话已更换。");
        }
        return available;
    }

    private static List<Output> inspect(boolean resolveAdapters, boolean allowEmpty) throws IOException {
        try (var dpi = NativeDisplays.enterPmV2()) {
            Api win = InspectionApi.INSTANCE;
            require(win.GetSystemMetrics(SM_REMOTESESSION) == 0);
            if (allowEmpty && confirmNoActiveOutputs(win)) return List.of();
            List<NativeDisplays.Display> desktop = NativeDisplays.read();
            List<Path> paths = paths(win, MAX_CONFIG_ENTRIES);
            var outputs = outputs(win, paths, desktop, resolveAdapters);
            require(desktop.equals(NativeDisplays.read())
                    && Set.copyOf(paths).equals(Set.copyOf(paths(win, MAX_CONFIG_ENTRIES))));
            return List.copyOf(outputs);
        } catch (Unverified | RuntimeException | LinkageError failure) {
            throw new IOException("无法确认活动显示器及其设备身份，请检查当前 Windows 桌面布局。", failure);
        }
    }

    private static boolean emptyObservation(Api win) throws Unverified {
        if (win.GetSystemMetrics(SM_CMONITORS) != 0) return false;
        try (var observed = configuration(win, MAX_CONFIG_ENTRIES, true)) {
            return observed.pathCount == 0 && observed.modeCount == 0;
        }
    }

    static boolean confirmNoActiveOutputs(Api win) throws Unverified {
        return emptyObservation(win) && emptyObservation(win) && win.GetSystemMetrics(SM_CMONITORS) == 0;
    }

    private static List<Output> outputs(Api win, List<Path> paths, List<NativeDisplays.Display> desktop,
                                        boolean resolveAdapters) throws Unverified {
        require(paths.size() == desktop.size());
        Set<String> identities = new HashSet<>();
        Set<Endpoint> sources = new HashSet<>(), targets = new HashSet<>();
        var adapters = new HashMap<Long, VirtualDisplayStatus.Adapter>();
        List<Output> outputs = new ArrayList<>(desktop.size());
        for (var screen : desktop) {
            Path path = paths.stream().filter(candidate -> candidate.gdiName.equals(screen.deviceName()))
                    .findFirst().orElseThrow(Unverified::new);
            require(path.bounds.rectangle().equals(screen.bounds()) && identities.add(path.devicePath)
                    && sources.add(path.source) && targets.add(path.target));
            long adapter = path.target.adapter;
            if (resolveAdapters && !adapters.containsKey(adapter)) adapters.put(adapter, adapterIdentity(win, adapter));
            var identity = adapters.get(adapter);
            Kind kind = identity != null && identity.mttVdd() ? Kind.VIRTUAL : kind(path.technology, path.baseTechnology);
            outputs.add(new Output(path.devicePath, screen, kind, path.rotation, path.refresh, path.signal, identity));
        }
        return outputs;
    }

    private static VirtualDisplayStatus.Adapter adapterIdentity(Api win, long adapter) {
        // DISPLAYCONFIG_ADAPTER_NAME carries an adapter LUID in its header and 128 UTF-16 characters.
        try (var packet = cleared(276)) {
            deviceInfo(packet, 4, new Endpoint(adapter, 0));
            if (win.DisplayConfigGetDeviceInfo(packet) != 0) return null;
            return VirtualDisplayStatus.adapter(wide(packet, 20, 128));
        } catch (Unverified failure) {
            return null;
        }
    }

    static List<Display> read(Api win, int primaryWidth, int primaryHeight) throws Unverified {
        try {
            int monitors = win.GetSystemMetrics(SM_CMONITORS);
            require(monitors >= 1 && monitors <= MAX_OUTPUTS && win.GetSystemMetrics(SM_REMOTESESSION) == 0);
            List<Monitor> physical = monitors(win);
            require(physical.size() == monitors);
            return match(physical, paths(win, MAX_OUTPUTS), primaryWidth, primaryHeight);
        } catch (RuntimeException | LinkageError failure) {
            throw new Unverified();
        }
    }

    static CurtainLayout curtainLayout(Api win, int primaryWidth, int primaryHeight, VirtualDisplayBinding.Target virtual,
                                       boolean identifyPhysical)
            throws Unverified {
        try {
            if (virtual == null) {
                var physical = read(win, primaryWidth, primaryHeight);
                var covered = physical.stream().map(Display::monitor).toList();
                if (!identifyPhysical) return new CurtainLayout(covered, physical, List.of());
                var desktop = NativeDisplays.read();
                var paths = physical.stream().map(Display::path).toList();
                var identified = List.copyOf(outputs(win, paths, desktop, false));
                require(physical.equals(read(win, primaryWidth, primaryHeight)) && desktop.equals(NativeDisplays.read()));
                return new CurtainLayout(covered, physical, identified);
            }
            require(virtual.isLive() && win.GetSystemMetrics(SM_REMOTESESSION) == 0);
            var desktop = NativeDisplays.read();
            var paths = paths(win, MAX_OUTPUTS + 1);
            var identified = List.copyOf(outputs(win, paths, desktop, true));
            var physical = privacyPhysicalOutputs(identified, virtual);
            var primary = physical.stream().map(Output::desktop).filter(NativeDisplays.Display::primary)
                    .findFirst().orElseThrow(Unverified::new);
            require(primary.width() == primaryWidth && primary.height() == primaryHeight);
            var snapshot = new ArrayList<Display>(identified.size());
            var covered = new ArrayList<Monitor>(physical.size());
            for (var output : identified) {
                var path = paths.stream().filter(candidate -> candidate.devicePath.equals(output.targetPath))
                        .findFirst().orElseThrow(Unverified::new);
                var screen = output.desktop();
                var monitor = new Monitor(screen.monitorHandle(), screen.deviceName(), screen.primary(), path.bounds);
                snapshot.add(new Display(monitor, path));
                if (output.kind() == Kind.PHYSICAL) covered.add(monitor);
            }
            require(virtual.isLive() && desktop.equals(NativeDisplays.read())
                    && Set.copyOf(paths).equals(Set.copyOf(paths(win, MAX_OUTPUTS + 1))));
            return new CurtainLayout(List.copyOf(covered), List.copyOf(snapshot), identified);
        } catch (IOException | RuntimeException | LinkageError failure) {
            throw new Unverified();
        }
    }

    static List<Output> privacyPhysicalOutputs(List<Output> outputs, VirtualDisplayBinding.Target virtual)
            throws Unverified {
        require(outputs.size() >= 2 && outputs.size() <= MAX_OUTPUTS + 1);
        var physical = new ArrayList<Output>(MAX_OUTPUTS);
        var rectangles = new ArrayList<Rectangle>(outputs.size());
        var paths = new HashSet<String>();
        var handles = new HashSet<Long>();
        var sources = new HashSet<String>();
        boolean ownVirtual = false;
        for (var output : outputs) {
            var screen = output.desktop();
            var adapter = output.adapter();
            Bounds bounds = new Bounds(screen.x(), screen.y(), screen.width(), screen.height());
            require(adapter != null && output.rotation() == 1 && bounds.valid()
                    && screen.monitorHandle() != 0 && handles.add(screen.monitorHandle()) && sources.add(screen.deviceName())
                    && screen.dpiX() > 0 && screen.dpiY() > 0 && paths.add(output.targetPath()));
            Rectangle rectangle = bounds.rectangle();
            require(rectangles.stream().noneMatch(rectangle::intersects));
            rectangles.add(rectangle);
            if (output.kind() == Kind.PHYSICAL && !adapter.mttVdd()) {
                physical.add(output);
            } else {
                require(!ownVirtual && output.kind() == Kind.VIRTUAL && adapter.mttVdd()
                        && adapter.instanceId().equalsIgnoreCase(virtual.instanceId())
                        && output.targetPath().equals(virtual.monitorPath()) && !screen.primary());
                ownVirtual = true;
            }
        }
        require(ownVirtual && physical.stream().filter(output -> output.desktop().primary()).count() == 1);
        return List.copyOf(physical);
    }

    /** Binds a consent to the attached devices and modes. Monitor handles are checked inside the guard. */
    static String privacyTopologyProof(List<Output> outputs) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var output : outputs.stream().sorted(Comparator.comparing(Output::targetPath)).toList()) {
                var desktop = output.desktop();
                String adapter = output.adapter() == null ? "" : output.adapter().instanceId();
                String value = String.join("\0", output.targetPath(), output.kind().name(), adapter,
                        desktop.deviceName(), Integer.toString(desktop.x()), Integer.toString(desktop.y()),
                        Integer.toString(desktop.width()), Integer.toString(desktop.height()), Boolean.toString(desktop.primary()),
                        Integer.toString(desktop.dpiX()), Integer.toString(desktop.dpiY()), Integer.toString(output.rotation()),
                        Long.toString(output.refresh()), String.valueOf(output.signal()));
                digest.update(value.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static List<Monitor> monitors(Api win) throws Unverified {
        List<Enumerated> handles = new ArrayList<>(MAX_OUTPUTS);
        require(win.EnumDisplayMonitors(null, null, (handle, dc, rect, ignored) -> {
            if (handle == null || rect == null || handles.size() == MAX_OUTPUTS) return 0;
            try {
                handles.add(new Enumerated(Pointer.nativeValue(handle), fromRect(rect, 0)));
                return 1;
            } catch (Unverified | RuntimeException failure) {
                return 0;
            }
        }, null) != 0);
        List<Monitor> monitors = new ArrayList<>(handles.size());
        try (Memory info = cleared(104)) { // MONITORINFOEXW
            for (Enumerated monitor : handles) {
                info.clear();
                info.setInt(0, 104);
                require(win.GetMonitorInfoW(new Pointer(monitor.handle), info) != 0);
                Bounds bounds = fromRect(info, 4);
                require(bounds.equals(monitor.bounds));
                monitors.add(new Monitor(monitor.handle, wide(info, 40, 32), (info.getInt(36) & 1) != 0, bounds));
            }
        }
        return monitors;
    }

    private static List<Path> paths(Api win, int limit) throws Unverified {
        try (var configuration = configuration(win, limit)) {
            return decodePaths(win, configuration);
        }
    }

    record Configuration(Memory paths, int pathCount, Memory modes, int modeCount) implements AutoCloseable {
        @Override public void close() {
            modes.close();
            paths.close();
        }

        boolean sameBytes(Configuration that) {
            return pathCount == that.pathCount && modeCount == that.modeCount
                    && Arrays.equals(paths.getByteArray(0, pathCount * PATH_BYTES),
                    that.paths.getByteArray(0, pathCount * PATH_BYTES))
                    && Arrays.equals(modes.getByteArray(0, modeCount * MODE_BYTES),
                    that.modes.getByteArray(0, modeCount * MODE_BYTES));
        }
    }

    private static Configuration configuration(Api win, int limit) throws Unverified {
        return configuration(win, limit, false);
    }

    private static Configuration configuration(Api win, int limit, boolean allowEmpty) throws Unverified {
        // No QDC_VIRTUAL_MODE_AWARE here: the path indices are 32-bit source/target mode indices.
        try (Memory pathCount = cleared(4); Memory modeCount = cleared(4)) {
            require(win.GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, pathCount, modeCount) == 0);
            int minimum = allowEmpty ? 0 : 1;
            int expectedPaths = pathCount.getInt(0), expectedModes = modeCount.getInt(0);
            require(expectedPaths >= minimum && expectedPaths <= MAX_CONFIG_ENTRIES
                    && expectedModes >= minimum && expectedModes <= MAX_CONFIG_ENTRIES);
            // QueryDisplayConfig still receives non-null buffers when the sizing call reports zero.
            int pathCapacity = Math.max(1, expectedPaths), modeCapacity = Math.max(1, expectedModes);
            pathCount.setInt(0, pathCapacity);
            modeCount.setInt(0, modeCapacity);
            Memory paths = cleared((long) PATH_BYTES * pathCapacity), modes = null;
            boolean acquired = false;
            try {
                modes = cleared((long) MODE_BYTES * modeCapacity);
                require(win.QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, pathCount, paths, modeCount, modes, null) == 0);
                int count = pathCount.getInt(0), modeSize = modeCount.getInt(0);
                require(allowEmpty && count == 0 && modeSize == 0
                        || count > 0 && count <= limit && count <= pathCapacity && modeSize > 0 && modeSize <= modeCapacity);
                acquired = true;
                return new Configuration(paths, count, modes, modeSize);
            } finally {
                if (!acquired) {
                    if (modes != null) modes.close();
                    paths.close();
                }
            }
        }
    }

    private static List<Path> decodePaths(Api win, Configuration config) throws Unverified {
        var paths = config.paths;
        var modes = config.modes;
        List<Path> found = new ArrayList<>(config.pathCount);
        try (Memory sourceName = cleared(84); Memory targetName = cleared(420); Memory baseType = cleared(24)) {
            for (int i = 0; i < config.pathCount; i++) {
                long p = (long) i * PATH_BYTES;
                Endpoint source = new Endpoint(paths.getLong(p), paths.getInt(p + 8));
                Endpoint target = new Endpoint(paths.getLong(p + 20), paths.getInt(p + 28));
                int technology = paths.getInt(p + 36);
                int targetStatus = paths.getInt(p + 64);
                // Active/available, in-use, not forced or a head-mounted target.
                require((paths.getInt(p + 68) & 1) != 0 && paths.getInt(p + 60) != 0
                        && (paths.getInt(p + 16) & 1) != 0 && (targetStatus & 0x3d) == 1);
                long s = modeOffset(modes, config.modeCount, paths.getInt(p + 12), 1, source);
                long t = modeOffset(modes, config.modeCount, paths.getInt(p + 32), 2, target) + 16;
                Bounds bounds = new Bounds(modes.getInt(s + 28), modes.getInt(s + 32),
                        modes.getInt(s + 16), modes.getInt(s + 20));
                Signal signal = new Signal(modes.getLong(t), modes.getLong(t + 8), modes.getLong(t + 16),
                        modes.getLong(t + 24), modes.getLong(t + 32), modes.getInt(t + 40), modes.getInt(t + 44));
                deviceInfo(sourceName, 1, source); // DISPLAYCONFIG_SOURCE_DEVICE_NAME
                deviceInfo(targetName, 2, target); // DISPLAYCONFIG_TARGET_DEVICE_NAME
                deviceInfo(baseType, 6, target);   // DISPLAYCONFIG_TARGET_BASE_TYPE
                // The friendly-name flags do not indicate forced target availability; check targetStatus above.
                require(win.DisplayConfigGetDeviceInfo(sourceName) == 0 && win.DisplayConfigGetDeviceInfo(targetName) == 0
                        && targetName.getInt(24) == technology);
                int baseTechnology = win.DisplayConfigGetDeviceInfo(baseType) == 0 ? baseType.getInt(20) : -1;
                found.add(new Path(source, target, wide(sourceName, 20, 32), wide(targetName, 164, 128), bounds,
                        technology, baseTechnology, paths.getInt(p + 40), paths.getInt(p + 44), modes.getInt(s + 24),
                        paths.getLong(p + 48), paths.getInt(p + 56), signal));
            }
        }
        return found;
    }

    static Bounds setOwnedMode(List<Output> baseline, Output expected, Mode requested) throws IOException {
        try (var dpi = NativeDisplays.enterPmV2()) {
            InspectionApi win = InspectionApi.INSTANCE;
            require(win.GetSystemMetrics(SM_REMOTESESSION) == 0);
            var desktop = NativeDisplays.read();
            try (var original = configuration(win, MAX_CONFIG_ENTRIES)) {
                var paths = decodePaths(win, original);
                require(expected.adapter() != null && expected.adapter().mttVdd());
                var owned = VirtualDisplaySession.addedTarget(expected.adapter().instanceId(), baseline,
                        outputs(win, paths, desktop, true));
                require(owned != null && expected.targetPath().equals(owned.targetPath()));
                for (int index = 0; index < paths.size(); index++) {
                    Path path = paths.get(index);
                    if (!path.devicePath.equals(owned.targetPath())) continue;
                    Bounds bounds = placeMode(baseline, path.bounds, requested);
                    try (var proposal = proposeMode(original, index, bounds, requested)) {
                        commitMode(win::SetDisplayConfig, proposal, () -> {
                            try (var latest = configuration(win, MAX_CONFIG_ENTRIES)) {
                                require(latest.sameBytes(original) && desktop.equals(NativeDisplays.read())
                                        && expected.adapter().equals(adapterIdentity(win, path.target.adapter)));
                            }
                        });
                    }
                    return bounds;
                }
                throw new Unverified();
            }
        } catch (Unverified | RuntimeException | LinkageError failure) {
            throw new IOException("显示器布局或设备身份已变化，无法安全调整超级屏。", failure);
        }
    }

    static Bounds placeMode(List<Output> baseline, Bounds prior, Mode mode) throws Unverified {
        Bounds requested = new Bounds(prior.x, prior.y, mode.width, mode.height);
        require(requested.valid());
        if (baseline.isEmpty()) return requested;
        Rectangle area = requested.rectangle();
        if (baseline.stream().noneMatch(output -> output.desktop().bounds().intersects(area))
                && baseline.stream().anyMatch(output -> adjacent(output.desktop().bounds(), area))) return requested;
        // If a resize would overlap or disconnect the new screen, extend from the rightmost existing screen.
        var edge = baseline.stream().map(Output::desktop)
                .max(Comparator.comparingLong(output -> (long) output.x() + output.width())).orElseThrow();
        long right = (long) edge.x() + edge.width();
        require(right <= Integer.MAX_VALUE);
        Bounds extended = new Bounds((int) right, edge.y(), mode.width, mode.height);
        require(extended.valid());
        return extended;
    }

    private static boolean adjacent(Rectangle a, Rectangle b) {
        long aRight = (long) a.x + a.width, bRight = (long) b.x + b.width;
        long aBottom = (long) a.y + a.height, bBottom = (long) b.y + b.height;
        return ((aRight == b.x || bRight == a.x) && a.y < bBottom && b.y < aBottom)
                || ((aBottom == b.y || bBottom == a.y) && a.x < bRight && b.x < aRight);
    }

    static Configuration proposeMode(Configuration current, int selected, Bounds position, Mode mode) throws Unverified {
        require(selected >= 0 && selected < current.pathCount && current.modeCount >= 2 && position.valid()
                && position.width == mode.width && position.height == mode.height && mode.hz > 0);
        long pathOffset = (long) selected * PATH_BYTES;
        var source = current.paths;
        int newTarget = source.getInt(pathOffset + 32);
        int originalSource = source.getInt(pathOffset + 12);
        require(newTarget >= 0 && newTarget < current.modeCount && originalSource >= 0
                && originalSource < current.modeCount && newTarget != originalSource);
        require(current.modes.getInt((long) originalSource * MODE_BYTES) == 1
                && current.modes.getInt((long) newTarget * MODE_BYTES) == 2);
        for (int i = 0; i < current.pathCount; i++) {
            long p = (long) i * PATH_BYTES;
            int sourceIndex = source.getInt(p + 12), targetIndex = source.getInt(p + 32);
            require(sourceIndex >= 0 && sourceIndex < current.modeCount && sourceIndex != newTarget
                    && targetIndex >= 0 && targetIndex < current.modeCount && targetIndex != originalSource
                    && (i == selected || sourceIndex != originalSource && targetIndex != newTarget));
        }
        int modeCount = current.modeCount - 1;
        Memory paths = cleared((long) current.pathCount * PATH_BYTES), modes = null;
        try {
            modes = cleared((long) modeCount * MODE_BYTES);
            byte[] originalPaths = current.paths.getByteArray(0, current.pathCount * PATH_BYTES);
            paths.write(0, originalPaths, 0, originalPaths.length);
            byte[] before = current.modes.getByteArray(0, newTarget * MODE_BYTES);
            byte[] after = current.modes.getByteArray((long) (newTarget + 1) * MODE_BYTES,
                    (modeCount - newTarget) * MODE_BYTES);
            modes.write(0, before, 0, before.length);
            modes.write(before.length, after, 0, after.length);
            // Only the owned target's signal timing is unspecified. Preserve all other mode records.
            for (int i = 0; i < current.pathCount; i++) {
                long p = (long) i * PATH_BYTES;
                for (long indexOffset : new long[]{p + 12, p + 32}) {
                    int value = paths.getInt(indexOffset);
                    if (value > newTarget) paths.setInt(indexOffset, value - 1);
                }
            }
            long modeOffset = (long) paths.getInt(pathOffset + 12) * MODE_BYTES;
            modes.setInt(modeOffset + 16, mode.width);
            modes.setInt(modeOffset + 20, mode.height);
            modes.setInt(modeOffset + 28, position.x);
            modes.setInt(modeOffset + 32, position.y);
            paths.setInt(pathOffset + 32, -1); // DISPLAYCONFIG_PATH_MODE_IDX_INVALID.
            paths.setInt(pathOffset + 48, mode.hz);
            paths.setInt(pathOffset + 52, 1);
            paths.setInt(pathOffset + 56, 1); // Progressive.
            return new Configuration(paths, current.pathCount, modes, modeCount);
        } catch (RuntimeException | Error failure) {
            if (modes != null) modes.close();
            paths.close();
            throw failure;
        }
    }

    @FunctionalInterface
    interface ModeUpdate {
        int set(int pathCount, Pointer paths, int modeCount, Pointer modes, int flags);
    }

    @FunctionalInterface
    interface CurrentLayout {
        void verify() throws IOException, Unverified;
    }

    static void commitMode(ModeUpdate update, Configuration proposal, CurrentLayout layout) throws IOException, Unverified {
        int result = setMode(update, proposal, SDC_VALIDATE);
        if (result != 0) throw new IOException("Windows 不支持请求的超级屏模式（错误 " + result + "）。");
        layout.verify();
        result = setMode(update, proposal, SDC_APPLY);
        if (result != 0) throw new IOException("Windows 无法应用超级屏模式（错误 " + result + "）。");
    }

    /** Read-only compatibility probe of the currently active CCD configuration. */
    static void validateActiveConfiguration() throws IOException {
        try (var dpi = NativeDisplays.enterPmV2()) {
            var win = InspectionApi.INSTANCE;
            require(win.GetSystemMetrics(SM_REMOTESESSION) == 0);
            try (var current = configuration(win, MAX_CONFIG_ENTRIES)) {
                int result = setMode(win::SetDisplayConfig, current, SDC_VALIDATE);
                if (result != 0) throw new IOException("Windows 无法验证现有显示布局（错误 " + result + "）。");
                try (var after = configuration(win, MAX_CONFIG_ENTRIES)) {
                    require(current.sameBytes(after));
                }
            }
        } catch (Unverified failure) {
            throw new IOException("当前 Windows 显示布局已变化。", failure);
        }
    }

    private static int setMode(ModeUpdate update, Configuration config, int operation) {
        return update.set(config.pathCount, config.paths, config.modeCount, config.modes,
                SDC_USE_SUPPLIED_DISPLAY_CONFIG | operation);
    }

    /** Prove a bijection between distinct physical desktop rectangles, GDI sources and attached targets. */
    private static List<Display> match(List<Monitor> monitors, List<Path> paths, int width, int height) throws Unverified {
        int count = monitors.size();
        require(count > 0 && count <= MAX_OUTPUTS && count == paths.size());
        Set<Long> handles = new HashSet<>();
        Set<String> names = new HashSet<>(), devices = new HashSet<>();
        Set<Endpoint> sources = new HashSet<>(), targets = new HashSet<>();
        for (Path path : paths) {
            require(path.rotation == 1 && kind(path.technology, path.baseTechnology) == Kind.PHYSICAL && path.bounds.valid()
                    && !path.devicePath.isBlank() && devices.add(path.devicePath)
                    && sources.add(path.source) && targets.add(path.target));
        }
        List<Display> result = new ArrayList<>(count);
        int primaries = 0;
        for (Monitor monitor : monitors) {
            require(monitor.handle != 0 && handles.add(monitor.handle) && names.add(monitor.gdiName) && monitor.bounds.valid());
            if (monitor.primary) {
                primaries++;
                require(monitor.bounds.width == width && monitor.bounds.height == height);
            }
            Path match = null;
            for (Path path : paths) {
                if (path.gdiName.equals(monitor.gdiName)) {
                    require(match == null && path.bounds.equals(monitor.bounds));
                    match = path;
                }
            }
            require(match != null);
            for (Display previous : result) {
                require(!monitor.bounds.rectangle().intersects(previous.monitor.bounds.rectangle()));
            }
            result.add(new Display(monitor, match));
        }
        require(primaries == 1);
        // CCD and HMONITOR enumeration order is not part of the physical layout.
        result.sort(Comparator.comparing((Display d) -> !d.monitor.primary).thenComparing(d -> d.monitor.gdiName));
        return List.copyOf(result);
    }

    private static boolean physicalConnector(int technology) {
        // Known wired/internal connectors only, including DisplayPort USB tunneling (not indirect displays).
        return (technology >= 0 && technology <= 14 && technology != 7) || technology == 18 || technology == 0x80000000;
    }

    private static Kind kind(int technology, int baseTechnology) {
        if (technology == 17 || baseTechnology == 17) return Kind.VIRTUAL;
        return physicalConnector(technology) && physicalConnector(baseTechnology) ? Kind.PHYSICAL : Kind.UNKNOWN;
    }

    private static long modeOffset(Memory modes, int count, int index, int type, Endpoint endpoint) throws Unverified {
        require(index >= 0 && index < count);
        long offset = (long) MODE_BYTES * index;
        require(modes.getInt(offset) == type && modes.getInt(offset + 4) == endpoint.id
                && modes.getLong(offset + 8) == endpoint.adapter);
        return offset;
    }

    private static Bounds fromRect(Pointer rect, long offset) throws Unverified {
        int x = rect.getInt(offset), y = rect.getInt(offset + 4);
        long width = (long) rect.getInt(offset + 8) - x, height = (long) rect.getInt(offset + 12) - y;
        require(width > 0 && height > 0 && width <= Integer.MAX_VALUE && height <= Integer.MAX_VALUE);
        return new Bounds(x, y, (int) width, (int) height);
    }

    private static void deviceInfo(Memory packet, int type, Endpoint endpoint) {
        packet.clear();
        packet.setInt(0, type);
        packet.setInt(4, (int) packet.size());
        packet.setLong(8, endpoint.adapter);
        packet.setInt(16, endpoint.id);
    }

    private static String wide(Memory value, long offset, int maxChars) throws Unverified {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < maxChars; i++) {
            char c = (char) value.getShort(offset + 2L * i);
            if (c == 0) {
                String name = text.toString();
                require(!name.isBlank());
                return name.toUpperCase(Locale.ROOT);
            }
            text.append(c);
        }
        throw new Unverified();
    }

    static boolean syntheticLayoutCheck() {
        Bounds main = new Bounds(0, 0, 2560, 1440), left = new Bounds(-2560, 0, 2560, 1600);
        Monitor a = new Monitor(11, "DISPLAY1", true, main), b = new Monitor(12, "DISPLAY2", false, left);
        Path pa = syntheticPath(a, 1, 101, 5, 1), pb = syntheticPath(b, 2, 102, 11, 1);
        try {
            List<Display> pair = match(List.of(a, b), List.of(pa, pb), 2560, 1440);
            if (!pair.equals(match(List.of(b, a), List.of(pb, pa), 2560, 1440))
                    || !pair.get(0).monitor.bounds.rectangle().equals(new Rectangle(0, 0, 2560, 1440))
                    || !pair.get(1).monitor.bounds.rectangle().equals(new Rectangle(-2560, 0, 2560, 1600))
                    || !pair.get(1).monitor.bounds.probeArea().equals(new Rectangle(-2536, 24, 128, 80))
                    || match(List.of(a), List.of(pa), 2560, 1440).size() != 1) return false;
            Monitor top = new Monitor(12, "DISPLAY2", false, new Bounds(0, -1600, 2560, 1600));
            if (!match(List.of(a, top), List.of(pa, syntheticPath(top, 2, 102, 11, 1)), 2560, 1440)
                    .get(1).monitor.bounds.probeArea().equals(new Rectangle(24, -1576, 128, 80))) return false;
            Monitor overlap = new Monitor(12, "DISPLAY2", false, new Bounds(-2559, 0, 2560, 1600));
            Monitor wrongPrimary = new Monitor(11, "DISPLAY1", true, new Bounds(0, 0, 2048, 1152));
            return kind(5, 15) == Kind.UNKNOWN && kind(5, 17) == Kind.VIRTUAL
                    && kind(11, 0x80000000) == Kind.PHYSICAL && kind(5, -1) == Kind.UNKNOWN
                    && rejects(List.of(wrongPrimary), List.of(syntheticPath(wrongPrimary, 1, 101, 5, 1)))
                    && rejects(List.of(a, b), List.of(pa))
                    && rejects(List.of(a, b), List.of(pa, syntheticPath(b, 1, 102, 11, 1))) // cloned source
                    && rejects(List.of(a, b), List.of(pa, syntheticPath(b, 2, 101, 11, 1))) // duplicate target
                    && rejects(List.of(a, b), List.of(pa, syntheticPath(b, 2, 102, 17, 1))) // virtual connector
                    && rejects(List.of(a, b), List.of(pa, syntheticPath(b, 2, 102, 11, 2))) // rotation
                    && rejects(List.of(a, b), List.of(pa, syntheticPath(top, 2, 102, 11, 1))) // inconsistent bounds
                    && rejects(List.of(a, overlap), List.of(pa, syntheticPath(overlap, 2, 102, 11, 1)));
        } catch (Unverified failure) {
            return false;
        }
    }

    private static Path syntheticPath(Monitor monitor, int source, int target, int connector, int rotation) {
        return new Path(new Endpoint(1, source), new Endpoint(1, target), monitor.gdiName, "MONITOR#" + target,
                monitor.bounds, connector, connector, rotation, 1, 4, 0, 0, null);
    }

    private static boolean rejects(List<Monitor> monitors, List<Path> paths) {
        try {
            match(monitors, paths, 2560, 1440);
            return false;
        } catch (Unverified expected) {
            return true;
        }
    }

    private static Memory cleared(long bytes) { Memory data = new Memory(bytes); data.clear(); return data; }

    private static void require(boolean condition) throws Unverified {
        if (!condition) throw new Unverified();
    }

    static final class Unverified extends Exception {
        @java.io.Serial private static final long serialVersionUID = 1L;
        private Unverified() { super(null, null, false, false); }
    }

    interface Api {
        int GetSystemMetrics(int index);
        int EnumDisplayMonitors(Pointer dc, Pointer clip, MonitorEnum callback, Pointer param);
        int GetMonitorInfoW(Pointer monitor, Pointer info);
        int GetDisplayConfigBufferSizes(int flags, Pointer paths, Pointer modes);
        int QueryDisplayConfig(int flags, Pointer pathCount, Pointer paths, Pointer modeCount, Pointer modes, Pointer topology);
        int DisplayConfigGetDeviceInfo(Pointer packet);
    }

    interface MonitorEnum extends StdCallLibrary.StdCallCallback {
        int callback(Pointer monitor, Pointer dc, Pointer rect, Pointer param);
    }

    private interface InspectionApi extends StdCallLibrary, Api {
        InspectionApi INSTANCE = Native.load(NativeDisplays.systemDll("user32"), InspectionApi.class);
        int SetDisplayConfig(int pathCount, Pointer paths, int modeCount, Pointer modes, int flags);
    }
}
