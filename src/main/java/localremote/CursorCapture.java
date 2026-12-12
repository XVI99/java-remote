package localremote;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.W32APIOptions;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the real Windows cursor via GetCursorInfo/GetIconInfo/DrawIconEx and composites it onto
 * a captured frame. Java's Robot screenshot never contains the pointer, so without this the
 * remote view has no cursor at all.
 *
 * <p>The shape is whatever the system currently shows (arrow, I-beam, hand, resize...). If the
 * cursor is hidden, or JNA/Win32 is unavailable, callers fall back to drawing an arrow.
 */
final class CursorCapture {
    private static final int CURSOR_SHOWING = 0x0001;
    private static final int DI_NORMAL = 0x0003;
    private static final int SM_CXCURSOR = 13;
    private static final int SM_CYCURSOR = 14;
    private static final int DIB_RGB_COLORS = 0;

    private static Boolean available;

    private CursorCapture() {
    }

    /** True when the platform looks usable; the real check happens per call. */
    static boolean isAvailable() {
        if (available == null) {
            boolean ok = false;
            try {
                ok = System.getProperty("os.name", "").toLowerCase().contains("windows")
                        && User32.INSTANCE != null && Gdi32.INSTANCE != null;
            } catch (Throwable ignored) {
                ok = false;
            }
            available = ok;
        }
        return available;
    }

    /**
     * Draws the current system cursor onto {@code image}, honouring the hotspot.
     *
     * @return true when a cursor was actually composited
     */
    static boolean draw(BufferedImage image, Rectangle bounds) {
        if (!isAvailable() || image == null || bounds == null) {
            return false;
        }
        CursorInfo info = new CursorInfo();
        info.cbSize = info.size();
        try {
            if (!User32.INSTANCE.GetCursorInfo(info) || (info.flags & CURSOR_SHOWING) == 0
                    || info.hCursor == null) {
                return false;
            }
            IconInfo icon = new IconInfo();
            if (!User32.INSTANCE.GetIconInfo(info.hCursor, icon)) {
                return false;
            }
            try {
                int width = User32.INSTANCE.GetSystemMetrics(SM_CXCURSOR);
                int height = User32.INSTANCE.GetSystemMetrics(SM_CYCURSOR);
                if (width <= 0 || width > 256 || height <= 0 || height > 256) {
                    width = 32;
                    height = 32;
                }
                int left = info.ptScreenPos.x - icon.xHotspot - bounds.x;
                int top = info.ptScreenPos.y - icon.yHotspot - bounds.y;
                if (left >= image.getWidth() || top >= image.getHeight()
                        || left + width <= 0 || top + height <= 0) {
                    return false;
                }
                return composite(image, info.hCursor, width, height, left, top);
            } finally {
                if (icon.hbmMask != null) {
                    Gdi32.INSTANCE.DeleteObject(icon.hbmMask);
                }
                if (icon.hbmColor != null) {
                    Gdi32.INSTANCE.DeleteObject(icon.hbmColor);
                }
            }
        } catch (Throwable ignored) {
            // Never let cursor decoration break capture.
            return false;
        }
    }

    private static boolean composite(BufferedImage image, Pointer cursorHandle,
                                     int width, int height, int left, int top) {
        BitmapInfoHeader header = new BitmapInfoHeader();
        header.biSize = header.size();
        header.biWidth = width;
        header.biHeight = -height; // Negative: top-down rows, matching image coordinates.
        header.biPlanes = 1;
        header.biBitCount = 32;
        header.biCompression = 0; // BI_RGB

        PointerByReference bitsRef = new PointerByReference();
        Pointer dib = Gdi32.INSTANCE.CreateDIBSection(null, header, DIB_RGB_COLORS, bitsRef,
                null, 0);
        if (dib == null) {
            return false;
        }
        Pointer memDc = null;
        Pointer old = null;
        try {
            Pointer bits = bitsRef.getValue();
            if (bits == null) {
                return false;
            }
            // Zero first: fully transparent, so untouched pixels stay invisible.
            bits.setMemory(0, (long) width * height * 4, (byte) 0);
            memDc = Gdi32.INSTANCE.CreateCompatibleDC(null);
            if (memDc == null) {
                return false;
            }
            old = Gdi32.INSTANCE.SelectObject(memDc, dib);
            if (!User32.INSTANCE.DrawIconEx(memDc, 0, 0, cursorHandle, width, height, 0, null,
                    DI_NORMAL)) {
                return false;
            }
            byte[] row = bits.getByteArray(0, width * height * 4);
            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();
            for (int y = 0; y < height; y++) {
                int targetY = top + y;
                if (targetY < 0 || targetY >= imageHeight) {
                    continue;
                }
                for (int x = 0; x < width; x++) {
                    int targetX = left + x;
                    if (targetX < 0 || targetX >= imageWidth) {
                        continue;
                    }
                    int offset = (y * width + x) * 4;
                    int alpha = row[offset + 3] & 0xff;
                    if (alpha == 0) {
                        continue;
                    }
                    int blue = row[offset] & 0xff;
                    int green = row[offset + 1] & 0xff;
                    int red = row[offset + 2] & 0xff;
                    int src = (red << 16) | (green << 8) | blue;
                    if (alpha == 0xff) {
                        image.setRGB(targetX, targetY, src);
                    } else {
                        int dst = image.getRGB(targetX, targetY) & 0x00ffffff;
                        int r = (((src >> 16) & 0xff) * alpha + ((dst >> 16) & 0xff) * (255 - alpha)) / 255;
                        int g = (((src >> 8) & 0xff) * alpha + ((dst >> 8) & 0xff) * (255 - alpha)) / 255;
                        int b = ((src & 0xff) * alpha + (dst & 0xff) * (255 - alpha)) / 255;
                        image.setRGB(targetX, targetY, (r << 16) | (g << 8) | b);
                    }
                }
            }
            return true;
        } finally {
            if (memDc != null) {
                if (old != null) {
                    Gdi32.INSTANCE.SelectObject(memDc, old);
                }
                Gdi32.INSTANCE.DeleteDC(memDc);
            }
            Gdi32.INSTANCE.DeleteObject(dib);
        }
    }

    public static class Point extends Structure {
        public int x;
        public int y;

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("x", "y");
        }
    }

    public static class CursorInfo extends Structure {
        public int cbSize;
        public int flags;
        public Pointer hCursor;
        public Point ptScreenPos;

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("cbSize", "flags", "hCursor", "ptScreenPos");
        }
    }

    public static class IconInfo extends Structure {
        public int fIcon;
        public int xHotspot;
        public int yHotspot;
        public Pointer hbmMask;
        public Pointer hbmColor;

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("fIcon", "xHotspot", "yHotspot", "hbmMask", "hbmColor");
        }
    }

    public static class BitmapInfoHeader extends Structure {
        public int biSize;
        public int biWidth;
        public int biHeight;
        public short biPlanes;
        public short biBitCount;
        public int biCompression;
        public int biSizeImage;
        public int biXPelsPerMeter;
        public int biYPelsPerMeter;
        public int biClrUsed;
        public int biClrImportant;

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("biSize", "biWidth", "biHeight", "biPlanes", "biBitCount",
                    "biCompression", "biSizeImage", "biXPelsPerMeter", "biYPelsPerMeter",
                    "biClrUsed", "biClrImportant");
        }
    }

    interface User32 extends Library {
        User32 INSTANCE = Native.load("user32", User32.class, W32APIOptions.DEFAULT_OPTIONS);

        boolean GetCursorInfo(CursorInfo info);

        boolean GetIconInfo(Pointer icon, IconInfo info);

        int GetSystemMetrics(int index);

        boolean DrawIconEx(Pointer dc, int x, int y, Pointer icon, int cx, int cy, int step,
                           Pointer flickerFreeBrush, int flags);
    }

    interface Gdi32 extends Library {
        Gdi32 INSTANCE = Native.load("gdi32", Gdi32.class, W32APIOptions.DEFAULT_OPTIONS);

        Pointer CreateDIBSection(Pointer dc, BitmapInfoHeader header, int usage,
                                 PointerByReference bits, Pointer section, int offset);

        Pointer CreateCompatibleDC(Pointer dc);

        Pointer SelectObject(Pointer dc, Pointer object);

        boolean DeleteObject(Pointer object);

        boolean DeleteDC(Pointer dc);
    }
}
