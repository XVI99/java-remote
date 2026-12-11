package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.AWTError;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagLayout;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.AffineTransform;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JWindow;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import localremote.WindowsScreenCapture.ProbeMatch;
import localremote.WindowsScreenCapture.ProbeSample;

/** Interactive local feasibility check. There is no unattended mode or remote entry point. */
public final class PrivacyProbe {
    private static final int TILE_WIDTH = 208, TILE_HEIGHT = 120;
    private static final int WDA_EXCLUDEFROMCAPTURE = 0x11;
    private static final long LIMIT = TimeUnit.SECONDS.toNanos(8);
    private static final long SETTLE = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long MIN_VISIBLE = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final int[] PATTERN = {0xdd3030, 0x2ba664, 0x315dc4, 0xf1ba33};
    private static final int[] COVER = {0x6c279b, 0x944eba, 0x1c225e, 0x533375};
    private static final List<ProbeSample> SAMPLES = List.of(tile(0), tile(1), tile(2), tile(3));
    private static final String RETRY = "请关闭并重新打开自检后再试。";
    private static final String LAYOUT_CHANGED = "窗口移动、失焦或显示布局发生变化。";
    private static final String WIN32_UNAVAILABLE = "无法调用 Windows/JNA。请确认在本机桌面使用完整的 Java 17 和应用包。";

    private enum Phase { READY, TESTING, CONFIRM, DONE, CLOSED }
    private record Display(String id, Rectangle bounds, AffineTransform scale) { }
    private record Layout(Rectangle window, Rectangle area, Display primary, List<Display> displays) { }

    // EDT-owned. Only the two small GDI samples and paint/composition synchronization run off-EDT.
    private final JFrame window = new JFrame("防窥自检（仅本机）");
    private final Tiles pattern = new Tiles(false);
    private final JTextArea status = new JTextArea(4, 30);
    private final JButton start = new JButton("开始自检");
    private final JButton yes = new JButton("在本机看到了");
    private final JButton no = new JButton("没看到 / 不确定");
    private final ExecutorService sampler = Executors.newSingleThreadExecutor(action -> {
        Thread thread = new Thread(action, "privacy-probe-gdi");
        thread.setDaemon(true);
        return thread;
    });
    private final Timer watch = new Timer(50, event -> tick());
    private Phase phase = Phase.READY;
    private Layout layout;
    private long deadline;
    private JWindow cover;
    private Tiles coverTiles;
    private Future<?> sampleTask;
    private ProbeMatch coveredMatch;

    public static void main(String[] args) {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("防窥自检需要本机 Windows 交互桌面。");
            return;
        }
        SwingUtilities.invokeLater(() -> new PrivacyProbe().window.setVisible(true));
    }

    private PrivacyProbe() {
        window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        window.setResizable(false);
        WindowAdapter lifecycle = new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) { close(); }
            @Override public void windowClosed(WindowEvent event) { close(); }
            @Override public void windowLostFocus(WindowEvent event) { cancelForChange(); }
            @Override public void windowDeactivated(WindowEvent event) { cancelForChange(); }
            @Override public void windowIconified(WindowEvent event) { cancelForChange(); }
        };
        window.addWindowListener(lifecycle);
        window.addWindowFocusListener(lifecycle);
        ComponentAdapter layoutListener = new ComponentAdapter() {
            @Override public void componentMoved(ComponentEvent event) { cancelForChange(); }
            @Override public void componentResized(ComponentEvent event) { cancelForChange(); }
            @Override public void componentHidden(ComponentEvent event) { cancelForChange(); }
        };
        window.addComponentListener(layoutListener);
        pattern.addComponentListener(layoutListener);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        content.add(new JLabel("<html><b>本机可行性检查，不是防窥功能。</b><br>"
                + "仅检查下方合成色块，不保存或传输画面。<br>"
                + "请在显示器前用鼠标左键点击开始，并保持窗口不动。<br>"
                + "留意短暂出现的「防窥自检遮罩」。Esc 或关闭可取消。</html>"), BorderLayout.NORTH);
        JPanel center = new JPanel(new GridBagLayout());
        center.add(pattern);
        content.add(center, BorderLayout.CENTER);

        status.setEditable(false);
        status.setFocusable(false);
        status.setOpaque(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        status.setText("等待手动开始。请让色块完整显示在主显示器上。");
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(status, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        JButton close = new JButton("关闭");
        start.setFocusable(false);
        yes.setEnabled(false);
        no.setEnabled(false);
        for (JButton button : List.of(start, yes, no, close)) buttons.add(button);
        footer.add(buttons, BorderLayout.SOUTH);
        content.add(footer, BorderLayout.SOUTH);

        // No action binding, default button, shortcut, or command-line path can start a test.
        start.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                if (start.isEnabled() && SwingUtilities.isLeftMouseButton(event)
                        && event.getClickCount() == 1 && start.contains(event.getPoint())) begin();
            }
        });
        yes.addActionListener(event -> confirm(true));
        no.addActionListener(event -> confirm(false));
        close.addActionListener(event -> close());
        window.getRootPane().registerKeyboardAction(event -> {
            if (phase == Phase.TESTING) finish("无结论：已按 Esc 取消。" + RETRY);
            else if (phase == Phase.CONFIRM) confirm(false);
            else close();
        }, KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        window.setContentPane(content);
        window.pack();
        window.setLocationRelativeTo(null);
    }

    private void begin() {
        if (phase != Phase.READY || !window.isFocused()) return;
        start.setEnabled(false);
        phase = Phase.TESTING;
        deadline = System.nanoTime() + LIMIT;
        try {
            if (!Platform.isWindows()) throw new IOException("此检查需要 Windows 10 2004 或更高版本。");
            layout = currentLayout();
            status.setText("正在验证下方的合成色块。请保持窗口不动。");
            watch.start();
            sample(false);
        } catch (IOException failure) {
            finish("无结论：" + failure.getMessage());
        } catch (RuntimeException | LinkageError | AWTError failure) {
            finish("无结论：" + WIN32_UNAVAILABLE);
        }
    }

    private Layout currentLayout() throws IOException {
        if (!window.isShowing() || !window.isFocused() || !pattern.isShowing()) {
            throw new IOException(LAYOUT_CHANGED);
        }
        GraphicsEnvironment graphics = GraphicsEnvironment.getLocalGraphicsEnvironment();
        Display primary = describe(graphics.getDefaultScreenDevice().getDefaultConfiguration());
        Display own = describe(pattern.getGraphicsConfiguration());
        Rectangle area = onScreen(pattern);
        if (!primary.equals(own) || !primary.scale.isIdentity() || primary.bounds.x != 0
                || primary.bounds.y != 0 || area.width != TILE_WIDTH || area.height != TILE_HEIGHT
                || !primary.bounds.contains(area)) {
            throw new IOException("请让色块完整位于主显示器，并用 -Dsun.java2d.uiScale=1.0 重开自检。");
        }
        List<Display> displays = new ArrayList<>();
        for (GraphicsDevice device : graphics.getScreenDevices()) {
            displays.add(describe(device.getDefaultConfiguration()));
        }
        displays.sort(Comparator.comparing(Display::id));
        return new Layout(window.getBounds(), area, primary, List.copyOf(displays));
    }

    private static Rectangle onScreen(JComponent component) {
        return new Rectangle(component.getLocationOnScreen(), component.getSize());
    }

    private static Display describe(GraphicsConfiguration configuration) {
        return new Display(configuration.getDevice().getIDstring(), configuration.getBounds(),
                configuration.getDefaultTransform());
    }

    private void cancelForChange() {
        if (phase == Phase.TESTING) finish("无结论：" + LAYOUT_CHANGED + RETRY);
    }

    private boolean expired() {
        if (System.nanoTime() - deadline < 0) return false;
        finish("无结论：自检超时，测试遮罩已移除。" + RETRY);
        return true;
    }

    private boolean stillTesting() {
        if (phase != Phase.TESTING || expired()) return false;
        try {
            if (!layout.equals(currentLayout()) || (cover != null && (!cover.isShowing()
                    || !cover.isAlwaysOnTop() || !layout.area.equals(cover.getBounds())
                    || !layout.area.equals(onScreen(coverTiles))))) {
                cancelForChange();
                return false;
            }
            return true;
        } catch (IOException | RuntimeException | AWTError failure) {
            cancelForChange();
            return false;
        }
    }

    private void tick() {
        if (!stillTesting() || cover == null || !coverTiles.painted) return;
        long visibleFor = System.nanoTime() - coverTiles.firstPaint;
        if (sampleTask == null && coveredMatch == null && visibleFor >= SETTLE) {
            try {
                checkCover(false);
                if (!expired()) sample(true);
            } catch (IOException | RuntimeException | LinkageError | AWTError failure) {
                failCover(failure);
            }
        } else if (coveredMatch != null && visibleFor >= MIN_VISIBLE) {
            endTest(Phase.CONFIRM);
            status.setText("刚才您是否在本机显示器上亲眼看到了标有「防窥自检遮罩」的小窗？"
                    + "请不要依据截图作答。");
            yes.setEnabled(true);
            no.setEnabled(true);
        }
    }

    private void sample(boolean covered) {
        Layout at = layout;
        long cutoff = deadline;
        sampleTask = sampler.submit(() -> {
            ProbeMatch match;
            try {
                if (covered) {
                    // Ensure the labeled cover was painted and had a composition opportunity.
                    Toolkit.getDefaultToolkit().sync();
                    int result = Dwm.INSTANCE.DwmFlush();
                    if (result < 0) throw new IOException("DwmFlush 失败 (0x"
                            + Integer.toHexString(result) + ")；请在本机启用桌面合成后重试。");
                }
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - cutoff >= 0) return;
                match = WindowsScreenCapture.matchProbeRegion(at.primary.bounds, at.area, SAMPLES);
            } catch (IOException failure) {
                SwingUtilities.invokeLater(() -> sampleFailed("GDI 采样失败：" + failure.getMessage()
                        + "。请检查主显示器和桌面缩放设置。"));
                return;
            } catch (RuntimeException | LinkageError | AWTError failure) {
                SwingUtilities.invokeLater(() -> sampleFailed(WIN32_UNAVAILABLE));
                return;
            }
            SwingUtilities.invokeLater(() -> sampled(covered, match));
        });
    }

    private void sampleFailed(String reason) {
        if (phase == Phase.TESTING && !expired()) finish("无结论：" + reason);
    }

    private void sampled(boolean covered, ProbeMatch match) {
        if (!stillTesting()) return;
        sampleTask = null;
        if (match == ProbeMatch.UNRECOGNIZED || (!covered && match != ProbeMatch.PATTERN)) {
            finish("无结论：采样未匹配预期色块。请移开挡住窗口的内容，并检查显示缩放。" + RETRY);
            return;
        }
        try {
            if (covered) {
                checkCover(false);
                if (!expired()) coveredMatch = match;
            } else {
                showCover();
            }
        } catch (IOException | RuntimeException | LinkageError | AWTError failure) {
            failCover(failure);
        }
    }

    private void showCover() throws IOException {
        cover = new JWindow(window, pattern.getGraphicsConfiguration());
        cover.setFocusableWindowState(false);
        cover.setAutoRequestFocus(false);
        cover.setAlwaysOnTop(true);
        if (!cover.isAlwaysOnTop()) throw new IOException("当前桌面不支持置顶测试窗。");
        coverTiles = new Tiles(true);
        cover.setContentPane(coverTiles);
        cover.pack(); // Realize our own top-level HWND, but do not display it yet.
        cover.setBounds(layout.area);
        checkCover(true);
        if (expired()) return;
        if (!layout.equals(currentLayout())) {
            cancelForChange();
            return;
        }
        cover.setVisible(true);
    }

    // Called only on the EDT, only with our own cover peer. No affinity change to the test frame.
    private void checkCover(boolean applyAffinity) throws IOException {
        Pointer hwnd = Native.getWindowPointer(cover);
        if (Pointer.nativeValue(hwnd) == 0) throw new IOException("测试窗没有有效的 HWND。");
        WindowApi api = WindowApi.INSTANCE;
        try (Memory client = new Memory(16); Memory origin = new Memory(8);
             Memory affinity = new Memory(Integer.BYTES)) {
            origin.clear();
            affinity.setInt(0, -1);
            if (!api.GetClientRect(hwnd, client)) throw windowsError("GetClientRect");
            if (!api.ClientToScreen(hwnd, origin)) throw windowsError("ClientToScreen");
            Rectangle nativeArea = new Rectangle(origin.getInt(0), origin.getInt(4),
                    client.getInt(8), client.getInt(12));
            if (!layout.area.equals(nativeArea)) throw new IOException("Win32 客户区与合成色块未对齐；请检查显示缩放。");
            if (applyAffinity) {
                if (!api.SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE)) {
                    throw windowsError("SetWindowDisplayAffinity");
                }
                // Read back around the actual covered sample, after DWM has a visible surface.
                // The hidden-window step only arms the affinity and never takes that sample.
                return;
            }
            if (!api.GetWindowDisplayAffinity(hwnd, affinity)) throw windowsError("GetWindowDisplayAffinity");
            int actual = affinity.getInt(0);
            if (actual != WDA_EXCLUDEFROMCAPTURE) {
                throw new IOException("回读为 0x" + Integer.toHexString(actual)
                        + "，应为 0x11。请确认使用 Windows 10 2004 或更高版本和本机桌面合成。");
            }
        }
    }

    private static IOException windowsError(String operation) {
        return new IOException(operation + " 失败（Win32 " + Native.getLastError()
                + "）。请确认使用 Windows 10 2004 或更高版本和本机桌面合成。");
    }

    private void failCover(Throwable failure) {
        finish("失败：无法验证测试遮罩。" + (failure instanceof IOException
                ? failure.getMessage() : WIN32_UNAVAILABLE));
    }

    private void confirm(boolean sawCover) {
        if (phase != Phase.CONFIRM) return;
        yes.setEnabled(false);
        no.setEnabled(false);
        if (coveredMatch == ProbeMatch.COVER) {
            finish("FAIL：本次 GDI 取样匹配到了测试遮罩，排除未生效。"
                    + (sawCover ? "本机显示已确认。" : "本机显示未确认。"));
        } else if (!sawCover) {
            finish("无结论：未确认本机显示过遮罩，不能判为通过。" + RETRY);
        } else {
            finish("PASS（仅本次 GDI 检查）：已确认本机显示过遮罩，GDI 取样仍匹配下方色块。"
                    + "这不是防窥保护，不代表其它采集方式或内容受到保护。");
        }
    }

    private void finish(String result) {
        endTest(Phase.DONE);
        status.setText(result);
    }

    private void endTest(Phase next) {
        phase = next;
        watch.stop();
        JWindow old = cover;
        cover = null;
        coverTiles = null;
        try {
            if (old != null) old.dispose(); // Hides the cover and destroys its HWND/affinity.
        } finally {
            if (sampleTask != null) sampleTask.cancel(true);
            sampleTask = null;
            sampler.shutdownNow();
        }
    }

    private void close() {
        if (phase == Phase.CLOSED) return;
        try { endTest(Phase.CLOSED); }
        finally { window.dispose(); }
    }

    private static ProbeSample tile(int i) {
        return new ProbeSample((1 + 2 * (i % 2)) * TILE_WIDTH / 4, (1 + 2 * (i / 2)) * TILE_HEIGHT / 4,
                PATTERN[i], COVER[i]);
    }

    private static final class Tiles extends JPanel {
        @java.io.Serial private static final long serialVersionUID = 1L;
        private final boolean isCover;
        private boolean painted;
        private long firstPaint;

        Tiles(boolean isCover) {
            this.isCover = isCover;
            setPreferredSize(new Dimension(TILE_WIDTH, TILE_HEIGHT));
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            int[] rgb = isCover ? COVER : PATTERN;
            for (int i = 0; i < rgb.length; i++) {
                graphics.setColor(new Color(rgb[i]));
                graphics.fillRect(i % 2 * TILE_WIDTH / 2, i / 2 * TILE_HEIGHT / 2, TILE_WIDTH / 2, TILE_HEIGHT / 2);
            }
            if (isCover) {
                String label = "防窥自检遮罩";
                graphics.setFont(getFont().deriveFont(Font.BOLD, 16f));
                graphics.setColor(Color.BLACK);
                graphics.fillRect(0, TILE_HEIGHT / 2 - 17, TILE_WIDTH, 34);
                graphics.setColor(Color.WHITE);
                graphics.drawString(label, (TILE_WIDTH - graphics.getFontMetrics().stringWidth(label)) / 2, TILE_HEIGHT / 2 + 6);
            }
            if (!painted) {
                firstPaint = System.nanoTime();
                painted = true;
            }
        }
    }

    private interface WindowApi extends StdCallLibrary {
        WindowApi INSTANCE = Native.load("user32", WindowApi.class);
        boolean GetClientRect(Pointer hwnd, Pointer rect);
        boolean ClientToScreen(Pointer hwnd, Pointer point);
        boolean SetWindowDisplayAffinity(Pointer hwnd, int affinity);
        boolean GetWindowDisplayAffinity(Pointer hwnd, Pointer affinity);
    }

    private interface Dwm extends StdCallLibrary {
        Dwm INSTANCE = Native.load("dwmapi", Dwm.class);
        int DwmFlush();
    }
}
