package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.util.List;

/** Alternate Windows pixel path: bypass Robot's per-frame Toolkit.sync and screen grab. */
final class WindowsScreenCapture implements AutoCloseable {
    private static final int SRCCOPY = 0x00cc0020;
    private static final int CAPTUREBLT = 0x40000000;
    private static final int SM_CXSCREEN = 0;
    private static final int SM_CYSCREEN = 1;
    private Surface target;

    static WindowsScreenCapture open() {
        return Platform.isWindows() ? new WindowsScreenCapture() : null;
    }

    BufferedImage grab(Rectangle bounds) throws IOException {
        requirePrimaryBounds(bounds);
        Pointer screen = displayDc();
        try {
            if (target == null || target.width != bounds.width || target.height != bounds.height) {
                close();
                target = new Surface(screen, bounds.width, bounds.height);
            }
            target.copyDisplay(screen, 0, 0);
            return target.toImage();
        } finally {
            User32.INSTANCE.ReleaseDC(null, screen);
        }
    }

    enum ProbeMatch { PATTERN, COVER, UNRECOGNIZED }
    record ProbeSample(int x, int y, int patternRgb, int coverRgb) { }

    /** Checks only preset sample colors in the probe's own small, primary-display pattern area. */
    static ProbeMatch matchProbeRegion(Rectangle primary, Rectangle area, List<ProbeSample> samples)
            throws IOException {
        if (area.width <= 0 || area.width > 256 || area.height <= 0 || area.height > 144
                || area.equals(primary) || !primary.contains(area) || samples.size() < 2 || samples.size() > 8) {
            throw new IOException("Invalid synthetic probe area");
        }
        boolean distinctSignatures = false;
        for (ProbeSample sample : samples) {
            if (sample.x < 0 || sample.x >= area.width || sample.y < 0 || sample.y >= area.height
                    || (sample.patternRgb & 0xff000000) != 0 || (sample.coverRgb & 0xff000000) != 0) {
                throw new IOException("Invalid synthetic probe sample");
            }
            distinctSignatures |= sample.patternRgb != sample.coverRgb;
        }
        if (!distinctSignatures) throw new IOException("Identical synthetic probe signatures");
        requirePrimaryBounds(primary);
        Pointer screen = displayDc();
        try (Surface probe = new Surface(screen, area.width, area.height)) {
            try {
                probe.copyDisplay(screen, area.x, area.y);
                return probe.matchSamples(samples);
            } finally {
                // No BufferedImage/Java pixel array, even when unrelated content occludes the area.
                probe.pixels.clear((long) area.width * area.height * Integer.BYTES);
            }
        } finally {
            User32.INSTANCE.ReleaseDC(null, screen);
        }
    }

    private static void requirePrimaryBounds(Rectangle bounds) throws IOException {
        // AWT still owns input mapping. Never use a differently scaled or offset desktop.
        if (bounds.x != 0 || bounds.y != 0 || !CaptureWorker.validDimensions(bounds.width, bounds.height)
                || bounds.width != User32.INSTANCE.GetSystemMetrics(SM_CXSCREEN)
                || bounds.height != User32.INSTANCE.GetSystemMetrics(SM_CYSCREEN)) {
            throw new IOException("Native and AWT primary display bounds differ");
        }
    }

    private static Pointer displayDc() throws IOException {
        Pointer screen = User32.INSTANCE.GetDC(null);
        if (screen == null) throw new IOException("Windows display DC unavailable");
        return screen;
    }

    @Override public void close() {
        Surface old = target;
        target = null;
        if (old != null) old.close();
    }

    private static final class Surface implements AutoCloseable {
        final int width, height;
        private Pointer dc, bitmap, previous, pixels;

        Surface(Pointer compatibleWith, int width, int height) throws IOException {
            this.width = width;
            this.height = height;
            try (Memory header = new Memory(40)) {
                // BITMAPINFOHEADER, 32-bit BGRX, BI_RGB. Top-down matches canvas order.
                header.clear();
                header.setInt(0, 40);
                header.setInt(4, width);
                header.setInt(8, -height);
                header.setShort(12, (short) 1);
                header.setShort(14, (short) 32);
                dc = Gdi32.INSTANCE.CreateCompatibleDC(compatibleWith);
                if (dc == null) throw new IOException("Could not create capture memory DC");
                PointerByReference bits = new PointerByReference();
                bitmap = Gdi32.INSTANCE.CreateDIBSection(compatibleWith, header, 0, bits, null, 0);
                pixels = bits.getValue();
                if (bitmap == null || pixels == null) throw new IOException("Could not create capture bitmap");
                Pointer selected = Gdi32.INSTANCE.SelectObject(dc, bitmap);
                long result = Pointer.nativeValue(selected);
                if (result == 0 || result == -1 || (Native.POINTER_SIZE == 4 && result == 0xffffffffL)) {
                    throw new IOException("Could not select capture bitmap");
                }
                previous = selected;
            } catch (IOException | RuntimeException | LinkageError failure) {
                close();
                throw failure;
            }
        }

        void copyDisplay(Pointer source, int x, int y) throws IOException {
            copyFrom(source, x, y, SRCCOPY | CAPTUREBLT);
        }

        void copyFrom(Pointer source, int x, int y, int operation) throws IOException {
            if (!Gdi32.INSTANCE.BitBlt(dc, 0, 0, width, height, source, x, y, operation)
                    || !Gdi32.INSTANCE.GdiFlush()) {
                throw new IOException("Windows frame copy failed");
            }
        }

        ProbeMatch matchSamples(List<ProbeSample> samples) {
            boolean pattern = true;
            boolean cover = true;
            for (ProbeSample sample : samples) {
                int rgb = pixels.getInt(((long) sample.y * width + sample.x) * Integer.BYTES) & 0xffffff;
                pattern &= rgb == sample.patternRgb;
                cover &= rgb == sample.coverRgb;
                if (!pattern && !cover) return ProbeMatch.UNRECOGNIZED;
            }
            return pattern ? ProbeMatch.PATTERN : ProbeMatch.COVER;
        }

        BufferedImage toImage() {
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            int[] data = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
            pixels.read(0, data, 0, data.length);
            return image;
        }

        @Override public void close() {
            if (dc != null) {
                if (previous != null) Gdi32.INSTANCE.SelectObject(dc, previous);
                Gdi32.INSTANCE.DeleteDC(dc);
                dc = null;
            }
            if (bitmap != null) {
                Gdi32.INSTANCE.DeleteObject(bitmap);
                bitmap = null;
            }
            previous = pixels = null;
        }
    }

    /** Tests DIB layout and actual GDI copy using two memory DCs; does not acquire a screen DC. */
    static boolean syntheticPixelCheck() throws IOException {
        try (Surface source = new Surface(null, 3, 2); Surface dest = new Surface(null, 3, 2)) {
            int[] fixture = {0x00ff0000, 0x0000ff00, 0x000000ff, 0x00ffffff, 0x00123456, 0x00000000};
            source.pixels.write(0, fixture, 0, fixture.length);
            dest.copyFrom(source.dc, 0, 0, SRCCOPY);
            BufferedImage image = dest.toImage();
            try {
                for (int i = 0; i < fixture.length; i++) {
                    if ((image.getRGB(i % 3, i / 3) & 0xffffff) != fixture[i]) return false;
                }
            } finally { image.flush(); }
            try (Surface area = new Surface(null, 2, 1)) {
                List<ProbeSample> samples = List.of(new ProbeSample(0, 0, fixture[4], fixture[1]),
                        new ProbeSample(1, 0, fixture[5], fixture[2]));
                area.copyFrom(source.dc, 1, 1, SRCCOPY);
                if (area.matchSamples(samples) != ProbeMatch.PATTERN) return false;
                area.copyFrom(source.dc, 1, 0, SRCCOPY);
                if (area.matchSamples(samples) != ProbeMatch.COVER) return false;
                area.copyFrom(source.dc, 0, 0, SRCCOPY);
                return area.matchSamples(samples) == ProbeMatch.UNRECOGNIZED;
            }
        }
    }

    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load("user32", User32.class);
        Pointer GetDC(Pointer window);
        int ReleaseDC(Pointer window, Pointer dc);
        int GetSystemMetrics(int index);
    }

    private interface Gdi32 extends StdCallLibrary {
        Gdi32 INSTANCE = Native.load("gdi32", Gdi32.class);
        Pointer CreateCompatibleDC(Pointer dc);
        Pointer CreateDIBSection(Pointer dc, Pointer info, int usage, PointerByReference bits,
                                 Pointer section, int offset);
        Pointer SelectObject(Pointer dc, Pointer object);
        boolean DeleteObject(Pointer object);
        boolean DeleteDC(Pointer dc);
        boolean BitBlt(Pointer dest, int x, int y, int width, int height, Pointer src, int fromX, int fromY, int operation);
        boolean GdiFlush();
    }
}
