package localremote;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** DXGI 1.2 duplication of one exact physical output, plus the output-bound synthetic privacy sampler. */
final class DxgiDesktopCapture implements AutoCloseable {
    private static final String FACTORY1_IID = "770aae78-f26f-4dba-a829-253c83d1b387";
    private static final String OUTPUT1_IID = "00cddea8-939b-4b83-a340-a685226666cc";
    private static final String TEXTURE2D_IID = "6f15aaf2-d208-4e89-9ab4-489535d34f9c";
    private static final int NOT_FOUND = 0x887a0002, MORE_DATA = 0x887a0003, WAIT_TIMEOUT = 0x887a0027;
    private static final int NO_INTERFACE = 0x80004002, MAX_DXGI_ENTRIES = 64;
    private static final int BGRA8_UNORM = 87, ROTATION_IDENTITY = 1;
    private static final int MONOCHROME = 1, COLOR = 2, MASKED_COLOR = 4;
    private static final int RGB = 0x00ffffff, MAX_POINTER_BYTES = 16 * 1024 * 1024;
    private static final int D3D11_SDK_VERSION = 7, D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    private static final int D3D11_USAGE_STAGING = 3, D3D11_CPU_ACCESS_READ = 0x20000, D3D11_MAP_READ = 1;

    // Inherited COM slots, counting IUnknown from zero (Windows x64 ABI).
    private static final int QUERY_INTERFACE = 0, ADD_REF = 1, RELEASE = 2;
    private static final int ENUM_ADAPTERS1 = 12, ENUM_OUTPUTS = 7, GET_OUTPUT_DESC = 7, DUPLICATE_OUTPUT = 22;
    private static final int GET_DUPLICATION_DESC = 7, ACQUIRE_FRAME = 8, GET_POINTER_SHAPE = 11, RELEASE_FRAME = 14;
    private static final int CREATE_TEXTURE2D = 5, GET_TEXTURE2D_DESC = 10, MAP = 14, UNMAP = 15, COPY_RESOURCE = 47;

    private final Thread owner = Thread.currentThread();
    private final int width, height;
    private Pointer device, context, duplication, staging;
    private long lastMouseUpdate;
    private int mouseX, mouseY;
    private boolean separatePointer;
    private Shape shape;

    private DxgiDesktopCapture(int width, int height) {
        this.width = width;
        this.height = height;
    }

    /** Metadata only: no D3D device, duplication, or desktop pixel acquisition. */
    static List<NativeDisplays.Display> availableDisplays(List<NativeDisplays.Display> displays) throws IOException {
        requirePlatform();
        NativeDisplays.requirePmV2();
        Map<Long, NativeDisplays.Display> byHandle = new HashMap<>();
        for (NativeDisplays.Display display : displays) byHandle.put(display.monitorHandle(), display);
        Set<Long> matched = new HashSet<>(), ambiguous = new HashSet<>(), supported = new HashSet<>();
        try (Memory output1Id = guid(OUTPUT1_IID)) {
            forEachOutput((adapter, output, desc) -> {
                long handle = Pointer.nativeValue(desc.getPointer(88));
                NativeDisplays.Display display = byHandle.get(handle);
                if (display == null || !matchesOutput(display, desc)) return;
                if (!matched.add(handle)) ambiguous.add(handle);
                if (desc.getInt(84) != ROTATION_IDENTITY) return;
                try (ComRef output1 = new ComRef()) {
                    int result = hr(output, QUERY_INTERFACE, output1Id, output1.out);
                    if (result == NO_INTERFACE) return;
                    check("IDXGIOutput.QueryInterface(IDXGIOutput1)", result);
                    output1.require("IDXGIOutput.QueryInterface(IDXGIOutput1)");
                    supported.add(handle);
                }
            });
        } catch (RuntimeException | LinkageError failure) {
            throw new IOException("DXGI display enumeration failed", failure);
        }
        return displays.stream().filter(display -> supported.contains(display.monitorHandle())
                && !ambiguous.contains(display.monitorHandle())).toList();
    }

    static DxgiDesktopCapture open(NativeDisplays.Display display) throws IOException {
        NativeDisplays.requirePmV2();
        if (display == null || display.monitorHandle() == 0) throw new IOException("DXGI open: missing exact output");
        return open(display.bounds(), display.monitorHandle(), display.deviceName(), false);
    }

    /** PMv2 caller only. No streaming, cursor readback or full-size staging texture for this output. */
    static Probe openForProbe(Rectangle bounds, long expectedMonitor) throws IOException {
        if (expectedMonitor == 0) throw new IOException("DXGI probe: missing expected HMONITOR");
        return new Probe(open(bounds, expectedMonitor, null, true));
    }

    static final class Probe implements AutoCloseable {
        private final DxgiDesktopCapture capture;
        private Probe(DxgiDesktopCapture capture) { this.capture = capture; }
        boolean matchesSyntheticProbe(ProbePattern pattern, long afterQpc, long deadline) throws IOException {
            return capture.matchesSyntheticProbe(pattern, afterQpc, deadline);
        }
        @Override public void close() { capture.close(); }
    }

    private static DxgiDesktopCapture open(Rectangle bounds, long expectedMonitor, String expectedName, boolean probe)
            throws IOException {
        Rectangle rect = bounds == null ? null : new Rectangle(bounds);
        if (rect == null || rect.width <= 0 || rect.height <= 0
                || (long) rect.width * rect.height > Integer.MAX_VALUE / 4
                || (long) rect.x + rect.width > Integer.MAX_VALUE
                || (long) rect.y + rect.height > Integer.MAX_VALUE) {
            throw new IOException(probe ? "DXGI probe: invalid bounds" : "DXGI open: invalid output bounds");
        }
        DxgiDesktopCapture capture = new DxgiDesktopCapture(rect.width, rect.height);
        try {
            requirePlatform();
            capture.initialize(rect, expectedMonitor, expectedName, probe);
            return capture;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                capture.close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof RuntimeException || failure instanceof LinkageError) {
                throw new IOException("DXGI open: native binding failed", failure);
            }
            throw failure;
        }
    }

    private static void requirePlatform() throws IOException {
        if (!NativeDisplays.supportsPlatform()) throw new IOException("DXGI open: Windows x64 required");
    }

    private void initialize(Rectangle bounds, long expectedMonitor, String expectedName, boolean probe) throws IOException {
        try (Memory rect = new Memory(16); Memory monitorInfo = cleared(probe ? 40 : 104);
                ComRef matchedAdapter = new ComRef(); ComRef matchedOutput = new ComRef()) {
            rect.setInt(0, bounds.x);
            rect.setInt(4, bounds.y);
            rect.setInt(8, bounds.x + width);
            rect.setInt(12, bounds.y + height);
            Pointer monitor = User32.INSTANCE.MonitorFromRect(rect, 0); // MONITOR_DEFAULTTONULL
            monitorInfo.setInt(0, (int) monitorInfo.size());
            if (Pointer.nativeValue(monitor) != expectedMonitor || User32.INSTANCE.GetMonitorInfoW(monitor, monitorInfo) == 0
                    || !sameRect(rect, monitorInfo, 4)
                    || (!probe && !expectedName.equals(NativeDisplays.deviceName(monitorInfo, 40)))) {
                throw new IOException(probe ? "DXGI probe: bounds and HMONITOR must identify the same active output"
                        : "DXGI open: bounds, device and HMONITOR do not identify the same active output");
            }
            forEachOutput((adapter, output, desc) -> {
                if (desc.getInt(80) == 0 || !monitor.equals(desc.getPointer(88)) || !sameRect(rect, desc, 64)
                        || (!probe && !expectedName.equals(NativeDisplays.deviceName(desc, 0)))) return;
                if (desc.getInt(84) != ROTATION_IDENTITY) throw new IOException("DXGI output rotation unsupported");
                if (matchedOutput.out.getPointer(0) != null) throw new IOException("DXGI output is ambiguous");
                hr(adapter, ADD_REF);
                matchedAdapter.out.setPointer(0, adapter);
                hr(output, ADD_REF);
                matchedOutput.out.setPointer(0, output);
            });
            createDuplication(matchedAdapter.require("DXGI matching adapter"),
                    matchedOutput.require("DXGI matching output"), probe);
        }
    }

    private static boolean matchesOutput(NativeDisplays.Display display, Pointer desc) {
        // DXGI_OUTPUT_DESC: WCHAR[32], RECT, BOOL, rotation, HMONITOR (Windows x64).
        return desc.getInt(80) != 0 && Pointer.nativeValue(desc.getPointer(88)) == display.monitorHandle()
                && desc.getInt(64) == display.x() && desc.getInt(68) == display.y()
                && desc.getInt(72) == (long) display.x() + display.width()
                && desc.getInt(76) == (long) display.y() + display.height()
                && display.deviceName().equals(NativeDisplays.deviceName(desc, 0));
    }

    @FunctionalInterface
    private interface OutputVisitor {
        void visit(Pointer adapter, Pointer output, Pointer desc) throws IOException;
    }

    private static void forEachOutput(OutputVisitor visitor) throws IOException {
        try (Memory factoryId = guid(FACTORY1_IID); ComRef factory = new ComRef(); Memory desc = cleared(96)) {
            check("CreateDXGIFactory1", Dxgi.INSTANCE.CreateDXGIFactory1(factoryId, factory.out));
            Pointer f = factory.require("CreateDXGIFactory1");
            for (int a = 0; ; a++) {
                if (a >= MAX_DXGI_ENTRIES) throw new IOException("DXGI: cannot verify adapter list");
                try (ComRef adapter = new ComRef()) {
                    int result = hr(f, ENUM_ADAPTERS1, a, adapter.out);
                    if (result == NOT_FOUND) break;
                    check("IDXGIFactory1.EnumAdapters1", result);
                    Pointer adapterPtr = adapter.require("IDXGIFactory1.EnumAdapters1");
                    for (int o = 0; ; o++) {
                        if (o >= MAX_DXGI_ENTRIES) throw new IOException("DXGI: cannot verify output list");
                        try (ComRef output = new ComRef()) {
                            result = hr(adapterPtr, ENUM_OUTPUTS, o, output.out);
                            if (result == NOT_FOUND) break;
                            check("IDXGIAdapter.EnumOutputs", result);
                            Pointer outputPtr = output.require("IDXGIAdapter.EnumOutputs");
                            desc.clear();
                            check("IDXGIOutput.GetDesc", hr(outputPtr, GET_OUTPUT_DESC, desc));
                            visitor.visit(adapterPtr, outputPtr, desc);
                        }
                    }
                }
            }
        }
    }

    private void createDuplication(Pointer adapter, Pointer output, boolean probe) throws IOException {
        try (Memory output1Id = guid(OUTPUT1_IID); ComRef output1 = new ComRef();
                ComRef dev = new ComRef(); ComRef ctx = new ComRef(); ComRef dup = new ComRef();
                ComRef stage = new ComRef(); Memory dupDesc = cleared(36); Memory texDesc = cleared(44)) {
            check("IDXGIOutput.QueryInterface(IDXGIOutput1)", hr(output, QUERY_INTERFACE, output1Id, output1.out));
            Pointer out = output1.require("IDXGIOutput.QueryInterface(IDXGIOutput1)");
            // A non-null adapter requires D3D_DRIVER_TYPE_UNKNOWN (0); never use WARP or another adapter.
            check("D3D11CreateDevice", D3d11.INSTANCE.D3D11CreateDevice(adapter, 0, null,
                    D3D11_CREATE_DEVICE_BGRA_SUPPORT, null, 0, D3D11_SDK_VERSION, dev.out, null, ctx.out));
            Pointer d = dev.require("D3D11CreateDevice (device)");
            ctx.require("D3D11CreateDevice (context)");
            check("IDXGIOutput1.DuplicateOutput", hr(out, DUPLICATE_OUTPUT, d, dup.out));
            invokeVoid(dup.require("IDXGIOutput1.DuplicateOutput"), GET_DUPLICATION_DESC, dupDesc);
            // DXGI_OUTDUPL_DESC contains DXGI_MODE_DESC (28 bytes), rotation and BOOL.
            if (dupDesc.getInt(0) != width || dupDesc.getInt(4) != height
                    || dupDesc.getInt(16) != BGRA8_UNORM || dupDesc.getInt(28) != ROTATION_IDENTITY) {
                throw new IOException("DXGI duplication: physical size, BGRA format or rotation unsupported");
            }
            if (!probe) {
                // D3D11_TEXTURE2D_DESC: one non-MSAA subresource; CPU-readable staging, no binds.
                texDesc.setInt(0, width);
                texDesc.setInt(4, height);
                texDesc.setInt(8, 1);  // MipLevels
                texDesc.setInt(12, 1); // ArraySize
                texDesc.setInt(16, BGRA8_UNORM);
                texDesc.setInt(20, 1); // SampleDesc.Count
                texDesc.setInt(28, D3D11_USAGE_STAGING);
                texDesc.setInt(36, D3D11_CPU_ACCESS_READ);
                check("ID3D11Device.CreateTexture2D(staging)", hr(d, CREATE_TEXTURE2D, texDesc, null, stage.out));
                stage.require("ID3D11Device.CreateTexture2D(staging)");
            }
            device = dev.take();
            context = ctx.take();
            duplication = dup.take();
            staging = stage.take();
        }
    }

    /** Polls without blocking for an update; null means exactly DXGI_ERROR_WAIT_TIMEOUT. */
    @SuppressWarnings("try") // The frame lease exists for its ReleaseFrame cleanup.
    BufferedImage grab() throws IOException {
        requireOwner();
        if (duplication == null) throw new IOException("DXGI grab: capture closed");
        try (Memory info = cleared(48); ComRef resource = new ComRef()) {
            int result = hr(duplication, ACQUIRE_FRAME, 0, info, resource.out);
            if (result == WAIT_TIMEOUT) return null;
            check("IDXGIOutputDuplication.AcquireNextFrame", result);
            try (FrameLease frame = () -> check("IDXGIOutputDuplication.ReleaseFrame", hr(duplication, RELEASE_FRAME))) {
                if (info.getInt(24) != 0) { // DXGI_OUTDUPL_FRAME_INFO.ProtectedContentMaskedOut
                    throw new IOException("DXGI frame: protected content masked; declining capture");
                }
                updatePointer(info);
                BufferedImage image = readTexture(resource.require("IDXGIOutputDuplication.AcquireNextFrame"));
                // If not separate it may already be in the pixels; if not yet supplied, wait for its shape.
                if (separatePointer && shape != null) compose(image, shape, mouseX, mouseY);
                return image;
            }
        } catch (RuntimeException | LinkageError failure) {
            throw new IOException("DXGI grab: native binding failed", failure);
        }
    }

    private BufferedImage readTexture(Pointer resource) throws IOException {
        try (Memory textureId = guid(TEXTURE2D_IID); ComRef texture = new ComRef();
                Memory desc = cleared(44); Memory mapped = cleared(16)) {
            check("IDXGIResource.QueryInterface(ID3D11Texture2D)", hr(resource, QUERY_INTERFACE, textureId, texture.out));
            Pointer src = texture.require("IDXGIResource.QueryInterface(ID3D11Texture2D)");
            invokeVoid(src, GET_TEXTURE2D_DESC, desc);
            if (desc.getInt(0) != width || desc.getInt(4) != height
                    || desc.getInt(8) != 1 || desc.getInt(12) != 1 || desc.getInt(16) != BGRA8_UNORM
                    || desc.getInt(20) != 1 || desc.getInt(24) != 0) {
                throw new IOException("DXGI frame: unexpected source texture dimensions or format");
            }
            invokeVoid(context, COPY_RESOURCE, staging, src);
            check("ID3D11DeviceContext.Map", hr(context, MAP, staging, 0, D3D11_MAP_READ, 0, mapped));
            try {
                Pointer data = mapped.getPointer(0); // D3D11_MAPPED_SUBRESOURCE: pointer, RowPitch, DepthPitch.
                if (data == null) throw new IOException("D3D11 Map: no pixel data");
                int pitch = mapped.getInt(8);
                int size = rowSpan(width, height, pitch);
                return copyRows(data.getByteBuffer(0, size), width, height, pitch);
            } finally {
                invokeVoid(context, UNMAP, staging, 0);
            }
        }
    }

    // PrivacyGuard's only sampler: fixed physical area, four fixed points and known colors.
    static final int PROBE_X = 24, PROBE_Y = 24, PROBE_WIDTH = 128, PROBE_HEIGHT = 80;
    private static final int COPY_SUBRESOURCE_REGION = 46, PROBE_TOLERANCE = 2, PROBE_POLL_MS = 40;

    enum ProbePattern {
        BASE(0), COVER(1), EXCLUDED(2), FULL(3);

        private static final int[] COLORS = {0xdd3030, 0x2ba664, 0x315dc4, 0xf1ba33};
        private final int offset;

        ProbePattern(int offset) { this.offset = offset; }
        int rgb(int tile) { return COLORS[(tile + offset) & 3]; }
    }

    /** Waits for a matching desktop present strictly after the supplied QPC marker. No cursor or image readback. */
    @SuppressWarnings("try")
    private boolean matchesSyntheticProbe(ProbePattern pattern, long afterQpc, long deadlineNanos) throws IOException {
        requireOwner();
        if (duplication == null || pattern == null || afterQpc <= 0
                || width <= PROBE_X + PROBE_WIDTH || height <= PROBE_Y + PROBE_HEIGHT) {
            throw new IOException("DXGI privacy probe: invalid source or phase");
        }
        try (ComRef probe = new ComRef(); Memory texDesc = cleared(44); Memory info = cleared(48)) {
            texDesc.setInt(0, 2);
            texDesc.setInt(4, 2);
            texDesc.setInt(8, 1);
            texDesc.setInt(12, 1);
            texDesc.setInt(16, BGRA8_UNORM);
            texDesc.setInt(20, 1);
            texDesc.setInt(28, D3D11_USAGE_STAGING);
            texDesc.setInt(36, D3D11_CPU_ACCESS_READ);
            check("DXGI privacy probe staging", hr(device, CREATE_TEXTURE2D, texDesc, null, probe.out));
            Pointer target = probe.require("DXGI privacy probe staging");
            while (!Thread.currentThread().isInterrupted()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) return false;
                int wait = (int) Math.min(PROBE_POLL_MS, remaining / 1_000_000L);
                info.clear();
                boolean match = false;
                try (ComRef resource = new ComRef()) {
                    int result = hr(duplication, ACQUIRE_FRAME, wait, info, resource.out);
                    if (result == WAIT_TIMEOUT) continue;
                    check("DXGI privacy probe AcquireNextFrame", result);
                    try (FrameLease frame = () -> check("DXGI privacy probe ReleaseFrame", hr(duplication, RELEASE_FRAME))) {
                        if (info.getInt(24) != 0) throw new IOException("DXGI privacy probe: protected content masked");
                        // LastPresentTime is QPC; zero means a pointer-only update.
                        if (info.getLong(0) > afterQpc && System.nanoTime() - deadlineNanos < 0) {
                            match = readProbeSamples(resource.require("DXGI privacy probe resource"), target, pattern);
                        }
                    }
                }
                if (match && System.nanoTime() - deadlineNanos < 0) return true;
            }
            return false;
        } catch (RuntimeException | LinkageError failure) {
            throw new IOException("DXGI privacy probe: native binding failed", failure);
        }
    }

    private boolean readProbeSamples(Pointer resource, Pointer target, ProbePattern pattern) throws IOException {
        try (Memory textureId = guid(TEXTURE2D_IID); ComRef texture = new ComRef(); Memory desc = cleared(44);
                Memory mapped = cleared(16); Memory box = cleared(24)) {
            check("DXGI privacy probe texture", hr(resource, QUERY_INTERFACE, textureId, texture.out));
            Pointer src = texture.require("DXGI privacy probe texture");
            invokeVoid(src, GET_TEXTURE2D_DESC, desc);
            if (desc.getInt(0) != width || desc.getInt(4) != height
                    || desc.getInt(8) != 1 || desc.getInt(12) != 1 || desc.getInt(16) != BGRA8_UNORM
                    || desc.getInt(20) != 1 || desc.getInt(24) != 0) {
                throw new IOException("DXGI privacy probe: unexpected source texture");
            }
            // D3D11_BOX; copy just four one-pixel boxes to a 2x2 staging texture, never copy the desktop.
            box.setInt(20, 1);
            for (int i = 0; i < 4; i++) {
                int x = PROBE_X + (1 + 2 * (i % 2)) * PROBE_WIDTH / 4;
                int y = PROBE_Y + (1 + 2 * (i / 2)) * PROBE_HEIGHT / 4;
                box.setInt(0, x);
                box.setInt(4, y);
                box.setInt(12, x + 1);
                box.setInt(16, y + 1);
                invokeVoid(context, COPY_SUBRESOURCE_REGION, target, 0, i % 2, i / 2, 0, src, 0, box);
            }
            check("DXGI privacy probe Map", hr(context, MAP, target, 0, D3D11_MAP_READ, 0, mapped));
            try {
                return probePixelsMatch(mapped.getPointer(0), mapped.getInt(8), pattern);
            } finally {
                invokeVoid(context, UNMAP, target, 0);
            }
        }
    }

    private static boolean probePixelsMatch(Pointer data, int pitch, ProbePattern pattern) throws IOException {
        if (data == null) throw new IOException("DXGI privacy probe: no mapped data");
        rowSpan(2, 2, pitch);
        boolean match = true;
        for (int i = 0; i < 4; i++) {
            int actual = data.getInt((long) (i / 2) * pitch + (i % 2) * Integer.BYTES);
            int expected = pattern.rgb(i);
            for (int shift = 0; shift <= 16; shift += 8) {
                match &= Math.abs(((actual >>> shift) & 255) - ((expected >>> shift) & 255)) <= PROBE_TOLERANCE;
            }
        }
        return match;
    }

    /** Tests this matcher with a padded, synthetic 2x2 memory buffer; never invokes a graphics API. */
    static boolean syntheticProbeCheck() throws IOException {
        try (Memory pixels = cleared(24)) {
            ProbePattern pattern = ProbePattern.EXCLUDED;
            for (int i = 0; i < 4; i++) {
                pixels.setInt((i / 2) * 12L + (i % 2) * 4, 0xa5000000 | (pattern.rgb(i) + 2));
            }
            if (!probePixelsMatch(pixels, 12, pattern)) return false;
            for (ProbePattern other : ProbePattern.values()) {
                if (other != pattern && probePixelsMatch(pixels, 12, other)) return false;
            }
            pixels.setInt(16, pattern.rgb(3) + 3);
            if (probePixelsMatch(pixels, 12, pattern)) return false;
            try {
                probePixelsMatch(pixels, 7, pattern);
                return false;
            } catch (IOException expected) {
                return true;
            }
        }
    }

    private void updatePointer(Memory info) throws IOException {
        long timestamp = info.getLong(8); // LastMouseUpdateTime, zero on a desktop-only update.
        if (timestamp != 0) {
            if (timestamp < lastMouseUpdate) return;
            lastMouseUpdate = timestamp;
            mouseX = info.getInt(28); // Output-local top-left, not the hotspot.
            mouseY = info.getInt(32);
            separatePointer = info.getInt(36) != 0;
        }
        int bytes = info.getInt(44); // PointerShapeBufferSize, normally nonzero only on a shape update.
        if (bytes != 0) shape = readShape(bytes);
    }

    private Shape readShape(int capacity) throws IOException {
        if (capacity <= 0 || capacity > MAX_POINTER_BYTES) {
            throw new IOException("DXGI pointer: unsupported shape buffer size");
        }
        try (Memory needed = cleared(4); Memory desc = cleared(24)) {
            for (int attempt = 0; ; attempt++) {
                try (Memory data = new Memory(capacity)) {
                    needed.clear();
                    desc.clear();
                    int result = hr(duplication, GET_POINTER_SHAPE, capacity, data, needed, desc);
                    int size = needed.getInt(0);
                    if (result == MORE_DATA && size > capacity && size <= MAX_POINTER_BYTES && attempt == 0) {
                        capacity = size;
                        continue;
                    }
                    check("IDXGIOutputDuplication.GetFramePointerShape", result);
                    if (size <= 0 || size > capacity) throw new IOException("DXGI pointer: invalid shape data size");
                    // DXGI_OUTDUPL_POINTER_SHAPE_INFO: Type, Width, Height, Pitch, HotSpot (unused).
                    return Shape.decode(desc.getInt(0), desc.getInt(4), desc.getInt(8), desc.getInt(12),
                            data.getByteArray(0, size));
                }
            }
        }
    }

    private static int rowSpan(int width, int height, int pitch) throws IOException {
        long rowBytes = (long) width * 4;
        long bytes = ((long) height - 1) * pitch + rowBytes;
        if (width <= 0 || height <= 0 || pitch < rowBytes || (pitch & 3) != 0 || bytes > Integer.MAX_VALUE) {
            throw new IOException("D3D11 Map: invalid BGRA row pitch");
        }
        return (int) bytes;
    }

    private static BufferedImage copyRows(ByteBuffer data, int width, int height, int pitch) throws IOException {
        if (data.remaining() < rowSpan(width, height, pitch)) throw new IOException("DXGI frame: truncated rows");
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] dest = pixels(image);
        IntBuffer src = data.slice().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        int stride = pitch / 4;
        if (stride == width) src.get(dest);
        else for (int y = 0; y < height; y++) src.get(y * stride, dest, y * width, width);
        return image; // TYPE_INT_RGB ignores the unused high byte of each word.
    }

    private static int[] pixels(BufferedImage image) {
        return ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
    }

    private static void compose(BufferedImage image, Shape shape, int left, int top) {
        int width = image.getWidth(), height = image.getHeight();
        int x1 = (int) Math.min(width, (long) left + shape.width);
        int y1 = (int) Math.min(height, (long) top + shape.height);
        int x0 = Math.max(0, left), y0 = Math.max(0, top);
        if (x1 <= x0 || y1 <= y0) return;
        int[] dest = pixels(image);
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                int i = y * width + x;
                dest[i] = shape.over(dest[i], x - left, y - top);
            }
        }
    }

    private record Shape(int type, int width, int height, int pitch, ByteBuffer data) {
        static Shape decode(int type, int width, int rows, int pitch, byte[] bytes) throws IOException {
            boolean mono = type == MONOCHROME;
            if (!mono && type != COLOR && type != MASKED_COLOR) throw new IOException("DXGI pointer: unsupported shape type");
            if (mono && (rows & 1) != 0) throw new IOException("DXGI pointer: uneven monochrome mask height");
            long rowBytes = mono ? (width + 7L) / 8 : 4L * width;
            if (width <= 0 || rows <= 0 || pitch < rowBytes || ((long) rows - 1) * pitch + rowBytes > bytes.length) {
                throw new IOException("DXGI pointer: invalid shape dimensions or pitch");
            }
            ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (type == MASKED_COLOR) {
                for (int y = 0; y < rows; y++) {
                    for (int x = 0; x < width; x++) {
                        byte a = bytes[y * pitch + 4 * x + 3];
                        if (a != 0 && a != (byte) 0xff) throw new IOException("DXGI pointer: invalid masked color alpha");
                    }
                }
            }
            return new Shape(type, width, mono ? rows / 2 : rows, pitch, data);
        }

        int over(int dst, int x, int y) {
            int row = y * pitch;
            if (type == MONOCHROME) {
                int bit = 0x80 >>> (x & 7), i = row + (x >>> 3);
                int and = (data.get(i) & bit) != 0 ? RGB : 0;
                int xor = (data.get(i + height * pitch) & bit) != 0 ? RGB : 0;
                return (dst & and) ^ xor;
            }
            int src = data.getInt(row + x * 4);
            int a = src >>> 24;
            if (type == MASKED_COLOR) return (a == 0 ? src : dst ^ src) & RGB;
            if (a == 0) return dst;
            if (a == 255) return src & RGB;
            return (blend(src >>> 16, dst >>> 16, a) << 16)
                    | (blend(src >>> 8, dst >>> 8, a) << 8) | blend(src, dst, a);
        }
    }

    private static int blend(int src, int dst, int alpha) {
        return ((src & 0xff) * alpha + (dst & 0xff) * (255 - alpha) + 127) / 255;
    }

    /** Exercises padded BGRA rows and clipped color/AND-XOR/masked color shapes in Java memory only. */
    static boolean syntheticPixelCheck() {
        try {
            ByteBuffer data = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN);
            data.asIntBuffer().put(new int[]{0xff204060, 0x01010203, 0xaa0f0f0f, 0x00112233, 0x99887766,
                    0x99112233, 0xa0445566, 0x00778899, 0xc0123456});
            BufferedImage image = copyRows(data, 4, 2, 20);
            if (image.getType() != BufferedImage.TYPE_INT_RGB || !Arrays.equals(image.getRGB(0, 0, 4, 2, null, 0, 4),
                    new int[]{0xff204060, 0xff010203, 0xff0f0f0f, 0xff112233, 0xff112233, 0xff445566, 0xff778899, 0xff123456})) {
                return false;
            }
            byte[] color = { (byte) 0xff, (byte) 0xc0, 0, (byte) 0x80, (byte) 0xff, (byte) 0xff, 0, 0,
                    (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff };
            compose(image, Shape.decode(COLOR, 3, 1, 12, color), 0, 0);
            if (image.getRGB(2, 0) != 0xffffffff) return false;
            compose(image, Shape.decode(MONOCHROME, 5, 2, 2, new byte[]{0x18, 0x7f, 0x28}), -1, 1);
            byte[] masked = {(byte) 0xef, (byte) 0xcd, (byte) 0xab, 0, 0x10, (byte) 0xa0, 3, (byte) 0xff, 1, 2, 3, 0};
            compose(image, Shape.decode(MASKED_COLOR, 3, 1, 12, masked), 2, 0);
            return Arrays.equals(image.getRGB(0, 0, 4, 2, null, 0, 4),
                    new int[]{0xff1080b0, 0xff010203, 0xffabcdef, 0xff128223, 0xff000000, 0xffffffff, 0xff778899, 0xffedcba9});
        } catch (IOException invalid) {
            return false;
        }
    }

    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("DXGI capture belongs to its opening thread");
    }

    @Override public void close() {
        requireOwner();
        Pointer s = staging, d = duplication, c = context, dev = device;
        staging = duplication = context = device = null;
        shape = null;
        try { release(s); }
        finally {
            try { release(d); }
            finally {
                try { release(c); }
                finally { release(dev); }
            }
        }
    }

    private static boolean sameRect(Pointer expected, Pointer actual, int offset) {
        for (int i = 0; i < 16; i += 4) if (expected.getInt(i) != actual.getInt(offset + i)) return false;
        return true;
    }

    private static Memory cleared(int size) {
        Memory mem = new Memory(size);
        mem.clear();
        return mem;
    }

    private static Memory guid(String value) {
        UUID uuid = UUID.fromString(value);
        long msb = uuid.getMostSignificantBits(), lsb = uuid.getLeastSignificantBits();
        Memory guid = new Memory(16);
        guid.setInt(0, (int) (msb >>> 32));
        guid.setShort(4, (short) (msb >>> 16));
        guid.setShort(6, (short) msb);
        for (int i = 0; i < 8; i++) guid.setByte(8 + i, (byte) (lsb >>> (56 - 8 * i)));
        return guid;
    }

    private static Function method(Pointer ref, int slot) {
        Pointer table = ref.getPointer(0);
        Pointer address = table == null ? null : table.getPointer((long) slot * Native.POINTER_SIZE);
        if (address == null) throw new IllegalStateException("DXGI COM method is missing");
        return Function.getFunction(address, Function.ALT_CONVENTION);
    }

    private static Object[] withThis(Pointer ref, Object[] args) {
        Object[] call = new Object[args.length + 1];
        call[0] = ref;
        System.arraycopy(args, 0, call, 1, args.length);
        return call;
    }

    private static int hr(Pointer ref, int slot, Object... args) {
        return method(ref, slot).invokeInt(withThis(ref, args));
    }

    private static void invokeVoid(Pointer ref, int slot, Object... args) {
        method(ref, slot).invokeVoid(withThis(ref, args));
    }

    private static void check(String stage, int result) throws IOException {
        if (result < 0) throw new IOException(String.format(Locale.ROOT, "%s failed (HRESULT 0x%08X)", stage, result));
    }

    private static void release(Pointer ref) {
        if (ref != null) hr(ref, RELEASE);
    }

    private static final class ComRef implements AutoCloseable {
        final Memory out = cleared(Native.POINTER_SIZE);

        Pointer require(String stage) throws IOException {
            Pointer ref = out.getPointer(0);
            if (ref == null) throw new IOException(stage + ": no COM interface returned");
            return ref;
        }

        Pointer take() {
            Pointer ref = out.getPointer(0);
            out.setPointer(0, null);
            return ref;
        }

        @Override public void close() {
            try { release(out.getPointer(0)); }
            finally { out.close(); }
        }
    }

    private interface FrameLease extends AutoCloseable {
        @Override void close() throws IOException;
    }

    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load(NativeDisplays.systemDll("user32"), User32.class);
        Pointer MonitorFromRect(Pointer rect, int flags);
        int GetMonitorInfoW(Pointer monitor, Pointer info);
    }

    private interface Dxgi extends StdCallLibrary {
        Dxgi INSTANCE = Native.load(NativeDisplays.systemDll("dxgi"), Dxgi.class);
        int CreateDXGIFactory1(Pointer iid, Pointer factory);
    }

    private interface D3d11 extends StdCallLibrary {
        D3d11 INSTANCE = Native.load(NativeDisplays.systemDll("d3d11"), D3d11.class);
        int D3D11CreateDevice(Pointer adapter, int driverType, Pointer software, int flags, Pointer featureLevels,
                int levelCount, int sdkVersion, Pointer device, Pointer featureLevel, Pointer immediateContext);
    }
}
