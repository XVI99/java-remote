package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;

import java.awt.Color;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;

/** Tests capture affinity on small synthetic windows owned by the disposable host. */
final class CanvasPrivacyFixture implements AutoCloseable {
    private final List<Marker> markers = new ArrayList<>();
    private int phase;

    private record Marker(JWindow backing, JWindow cover) { }

    void start(List<Win32DisplayTopology.Output> outputs,boolean fullCurtains){
        for (var output : outputs) {
            Rectangle screen = output.desktop().bounds();
            GraphicsConfiguration config = Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                    .map(device -> device.getDefaultConfiguration()).filter(candidate -> screen.equals(candidate.getBounds()))
                    .findFirst().orElseThrow(() -> new AssertionError("Synthetic window does not match the display"));
            Rectangle area=fullCurtains?new Rectangle(screen.x+288,screen.y+128,160,64)
                    :new Rectangle(screen.x+65,screen.y+68,160,64);
            if(!screen.contains(area))throw new AssertionError("The screen is too small for the synthetic sample");
            JWindow backing = marker(config, area, fullCurtains?235:32);
            JWindow cover = fullCurtains?null:marker(config, area, 235);
            markers.add(new Marker(backing, cover));
            backing.setVisible(true);
            if(cover!=null)cover.setVisible(true);
        }
    }

    void advance(Path root) throws Exception {
        if (phase == 0 && Files.isRegularFile(root.resolve("privacy-exclude.request"))) {
            SwingUtilities.invokeAndWait(() -> {
                for (var marker : markers) {
                    gray(marker.backing, 96);
                    if(marker.cover==null)continue;
                    Pointer hwnd = Native.getWindowPointer(marker.cover);
                    var user = User32.INSTANCE;
                    try (var observed = new Memory(4)) {
                        if (!user.SetWindowDisplayAffinity(hwnd, 0x11) || !user.GetWindowDisplayAffinity(hwnd, observed)
                                || observed.getInt(0) != 0x11) throw new IllegalStateException("Local cover affinity did not verify");
                    }
                }
            });
            phase = 1;
        } else if (phase == 1 && Files.isRegularFile(root.resolve("privacy-restore.request"))) {
            SwingUtilities.invokeAndWait(() -> {
                for (var marker : markers) {
                    if(marker.cover!=null)marker.cover.dispose();
                    gray(marker.backing, 164);
                }
            });
            phase = 2;
        }
    }

    private static JWindow marker(GraphicsConfiguration config, Rectangle bounds, int initial) {
        JWindow window = new JWindow(config);
        window.setFocusableWindowState(false);
        window.setAutoRequestFocus(false);
        window.setAlwaysOnTop(true);
        window.setContentPane(new JPanel());
        window.setBounds(bounds);
        gray(window, initial);
        return window;
    }

    private static void gray(JWindow window, int value) {
        window.getContentPane().setBackground(new Color(value, value, value));
        window.getContentPane().repaint();
    }

    @Override public void close() throws Exception {
        if (markers.isEmpty()) return;
        SwingUtilities.invokeAndWait(() -> {
            for (var marker : markers) {
                if(marker.cover!=null)marker.cover.dispose();
                marker.backing.dispose();
            }
        });
    }

    private interface User32 extends StdCallLibrary {
        User32 INSTANCE = Native.load("user32", User32.class);
        boolean SetWindowDisplayAffinity(Pointer window, int affinity);
        boolean GetWindowDisplayAffinity(Pointer window, Pointer affinity);
    }
}
