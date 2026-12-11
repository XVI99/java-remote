package localremote;

import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** An unscaled snapshot of a Windows extended desktop, expressed in physical pixels. */
record DesktopCanvas(NativeDisplays.Display viewport, List<NativeDisplays.Display> displays) {
    static final String ID = "desktop-all";

    static DesktopCanvas of(List<NativeDisplays.Display> displays) {
        if (displays.size() < 2 || displays.size() >= DisplayCatalog.MAX_SOURCES) return null;
        Rectangle bounds = new Rectangle(displays.get(0).bounds());
        for (int i = 1; i < displays.size(); ++i) {
            Rectangle next = displays.get(i).bounds();
            for (int j = 0; j < i; ++j) {
                if (next.intersects(displays.get(j).bounds())) return null;
            }
            bounds.add(next);
        }
        if (bounds.width <= 0 || bounds.height <= 0 || bounds.width > 32768 || bounds.height > 32768
                || (long) bounds.width * bounds.height > WorkerBridge.MAX_PIXELS) return null;
        var viewport = new NativeDisplays.Display(ID, "", 0, bounds.x, bounds.y, bounds.width, bounds.height, 96, 96, false);
        return new DesktopCanvas(viewport, List.copyOf(displays));
    }

    NativeDisplays.Display displayAt(Point desktopPoint) {
        for (var display : displays) {
            if (display.bounds().contains(desktopPoint)) return display;
        }
        return null;
    }

    BufferedImage compose(Map<String, BufferedImage> frames) throws IOException {
        for (var display : displays) {
            BufferedImage frame = frames.get(display.id());
            if (frame == null || frame.getWidth() != display.width() || frame.getHeight() != display.height()) {
                throw new IOException("Desktop canvas requires a complete set of display frames");
            }
        }
        var image = new BufferedImage(viewport.width(), viewport.height(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            for (var display : displays) {
                graphics.drawImage(frames.get(display.id()), display.x() - viewport.x(), display.y() - viewport.y(), null);
            }
            return image;
        } finally {
            graphics.dispose();
        }
    }
}
