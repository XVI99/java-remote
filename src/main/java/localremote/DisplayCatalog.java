package localremote;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded, private worker metadata. IDs identify outputs during a connection, not hardware serials. */
record DisplayCatalog(long epoch, long command, String active, List<DisplayCatalog.Source> sources) {
    static final int MAX_SOURCES = 16;
    static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }

    /** Optional DXGI identity. This is never exposed by the browser JSON. */
    record CaptureIdentity(long handle, String device) {
        boolean valid() { return handle != 0 && NativeDisplays.validCaptureDevice(device); }
    }

    record Source(String id, int x, int y, int width, int height, int dpiX, int dpiY, boolean primary,
                  CaptureIdentity captureIdentity) {
        Source(String id, int x, int y, int width, int height, int dpiX, int dpiY, boolean primary) {
            this(id,x,y,width,height,dpiX,dpiY,primary,null);
        }
        boolean valid() {
            return validId(id) && x >= -131072 && x <= 131072 && y >= -131072 && y <= 131072
                    && width >= 1 && width <= 32768 && height >= 1 && height <= 32768
                    && (long) width * height <= WorkerBridge.MAX_PIXELS
                    && dpiX >= 24 && dpiX <= 1200 && dpiY >= 24 && dpiY <= 1200
                    && (!DesktopCanvas.ID.equals(id) || !primary && captureIdentity == null)
                    && (captureIdentity == null || captureIdentity.valid());
        }
        Map<String, Object> json() {
            return Map.of("id", id, "x", x, "y", y, "width", width, "height", height,
                    "dpiX", dpiX, "dpiY", dpiY, "primary", primary);
        }
    }

    Source find(String id) {
        for (Source source : sources) if (source.id.equals(id)) return source;
        return null;
    }

    Source primary() {
        for (Source source : sources) if (source.primary) return source;
        return null;
    }

    static DisplayCatalog read(DataInputStream in) throws IOException {
        long epoch = in.readLong(), command = in.readLong();
        String active = in.readUTF();
        int count = in.readUnsignedByte();
        if (count > MAX_SOURCES || epoch < 1 || epoch > MAX_SAFE_INTEGER || command < 0
                || (count == 0 ? !active.isEmpty() : !validId(active))) throw new IOException("invalid display catalog");
        List<Source> sources = new ArrayList<>(count);
        Set<String> ids = new HashSet<>();
        int primaries = 0;
        for (int i = 0; i < count; i++) {
            String id = in.readUTF();
            int x = in.readInt(), y = in.readInt(), w = in.readInt(), h = in.readInt();
            int dpiX = in.readInt(), dpiY = in.readInt(), flags = in.readUnsignedByte();
            if ((flags & ~3) != 0) throw new IOException("invalid display source flags");
            CaptureIdentity identity = (flags & 2) == 0 ? null : new CaptureIdentity(in.readLong(), in.readUTF());
            Source source = new Source(id, x, y, w, h, dpiX, dpiY, (flags & 1) != 0, identity);
            if (!source.valid() || !ids.add(id)) throw new IOException("invalid display source");
            if (source.primary()) primaries++;
            sources.add(source);
        }
        if (count != 0 && (primaries != 1 || !ids.contains(active))) throw new IOException("missing primary or active output");
        return new DisplayCatalog(epoch, command, active, List.copyOf(sources));
    }

    void write(DataOutputStream out) throws IOException {
        out.writeByte(WorkerBridge.DISPLAY_CATALOG);
        out.writeLong(epoch);
        out.writeLong(command);
        out.writeUTF(active);
        out.writeByte(sources.size());
        for (Source source : sources) {
            out.writeUTF(source.id);
            out.writeInt(source.x); out.writeInt(source.y);
            out.writeInt(source.width); out.writeInt(source.height);
            out.writeInt(source.dpiX); out.writeInt(source.dpiY);
            var identity = source.captureIdentity;
            out.writeByte((source.primary ? 1 : 0) | (identity == null ? 0 : 2));
            if (identity != null) {
                out.writeLong(identity.handle());
                out.writeUTF(identity.device());
            }
        }
    }
}
