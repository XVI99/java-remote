package localremote;

import com.sun.jna.CallbackReference;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Rectangle;
import java.io.BufferedInputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import localremote.DxgiDesktopCapture.ProbePattern;
import localremote.Win32DisplayTopology.CurtainLayout;
import localremote.Win32DisplayTopology.Monitor;

/** One-shot Windows child process. Owns only its per-display popup HWNDs and its thread hotkey. */
public final class PrivacyGuard {
    private static final int MODIFIERS = 0x4000 | 0x1 | 0x2 | 0x4; // NOREPEAT, ALT, CONTROL, SHIFT
    private static final int VK_F9 = 0x78, HOTKEY_ID = 1, WM_HOTKEY = 0x0312;
    private static final String EXIT_LABEL = "Ctrl+Alt+Shift+F9  -  Restore display";
    // Leave time for independent process teardown inside the three-second lease ceiling.
    private static final long LEASE = ms(2750), EXIT_GRACE = ms(200), CLEANUP_GRACE = ms(90);
    // One shared budget for all outputs and phases; retain headroom for the 200 ms hard exit.
    private static final long START_LIMIT = ms(8200), HOTKEY_START_LIMIT = ms(1800), STALL_LIMIT = ms(1750);
    private static final long TICK = ms(10), VERIFY_PERIOD = ms(200), CAPTURE_LIMIT = ms(1200);
    private static final int WDA_NONE = 0, WDA_EXCLUDEFROMCAPTURE = 0x11;
    private static final int PM_REMOVE = 1, MSG_BYTES = 48; // x64 MSG, WPARAM at byte 16.
    private static final int WM_PAINT = 0x000f, WM_ERASEBKGND = 0x0014, WM_NCHITTEST = 0x0084;
    private static final int WM_MOUSEACTIVATE = 0x0021, WM_SETCURSOR = 0x0020, WM_CLOSE = 0x0010;
    private static final int WM_QUERYENDSESSION = 0x0011, WM_ENDSESSION = 0x0016, SW_HIDE = 0;
    private static final int WM_DISPLAYCHANGE = 0x007e, WM_DPICHANGED = 0x02e0, WM_WTSSESSION_CHANGE = 0x02b1;
    private static final int WS_POPUP = 0x80000000, WS_VISIBLE = 0x10000000, WS_CHILD = 0x40000000;
    private static final int WS_CAPTION = 0x00c00000, WS_THICKFRAME = 0x00040000;
    private static final int WS_EX_TOPMOST = 0x8, WS_EX_TRANSPARENT = 0x20, WS_EX_TOOLWINDOW = 0x80;
    private static final int WS_EX_LAYERED = 0x80000, WS_EX_NOACTIVATE = 0x08000000;
    private static final int WINDOW_EX_STYLE = WS_EX_TOPMOST | WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW
            | WS_EX_LAYERED | WS_EX_NOACTIVATE;
    private static final int SWP_NOACTIVATE = 0x10, SWP_SHOWWINDOW = 0x40, SWP_NOOWNERZORDER = 0x200;
    private static final int LWA_ALPHA = 2, DWMWA_EXTENDED_FRAME_BOUNDS = 9, DWMWA_CLOAKED = 14;
    private static final Pointer PMV2 = Pointer.createConstant(-4L); // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2

    enum End { OFF, LOCAL_EXIT, TIMEOUT, MONITOR, DISPLAY_UNSUPPORTED, TOPOLOGY_CHANGED, HOTKEY, UNSUPPORTED, CAPTURE_CHECK, FAILED }
    enum Command { START, PING, STOP, EOF, INVALID }
    enum Phase { WAITING, STARTING, ACTIVE, ENDED }
    record State(Phase phase, long startedAt, long lastPing, End end, long endedAt) { }

    /** No native calls, waits or I/O while holding the state lock. All timestamps are monotonic. */
    static final class Session {
        volatile State state = new State(Phase.WAITING, 0, 0, null, 0);
        volatile boolean hotkeyReady, uiDone;
        volatile long hotkeyPulse, uiPulse;

        synchronized void command(Command command, long now) {
            expire(now); // A late PING cannot revive this process.
            State s = state;
            if (s.phase == Phase.ENDED) return;
            switch (command) {
                case START -> {
                    if (s.phase != Phase.WAITING) end(End.FAILED, now);
                    else state = new State(Phase.STARTING, now, now, null, 0);
                }
                case PING -> {
                    if (s.phase != Phase.WAITING) state = new State(s.phase, s.startedAt, now, null, 0);
                }
                case STOP, EOF -> end(End.OFF, now);
                case INVALID -> end(End.FAILED, now);
            }
        }

        synchronized void expire(long now) {
            State s = state;
            if (s.phase == Phase.STARTING || s.phase == Phase.ACTIVE) {
                if (now - s.lastPing >= LEASE) end(End.TIMEOUT, now);
                else if (s.phase == Phase.STARTING && now - s.startedAt >= START_LIMIT) end(End.CAPTURE_CHECK, now);
            }
        }

        synchronized void activate(long now) {
            expire(now);
            State s = state;
            if (s.phase == Phase.STARTING && hotkeyReady) {
                state = new State(Phase.ACTIVE, s.startedAt, s.lastPing, null, 0);
            }
        }

        synchronized void end(End code, long now) {
            State s = state;
            if (s.phase != Phase.ENDED) state = new State(Phase.ENDED, s.startedAt, s.lastPing, code, now);
        }

        void end(End code) { end(code, System.nanoTime()); }

        void requireLive() throws GuardFault {
            expire(System.nanoTime());
            State s = state;
            require(s.phase == Phase.STARTING || s.phase == Phase.ACTIVE, s.end == null ? End.FAILED : s.end);
        }
    }

    private PrivacyGuard() { }

    /** Physical layout fixtures only; no Win32, HWND or DXGI calls. */
    static boolean syntheticLayoutCheck() { return Win32DisplayTopology.syntheticLayoutCheck(); }

    public static void main(String[] args) {
        Session session = new Session();
        daemon("privacy-watchdog", () -> watchdog(session)).start();
        try {
            if (args.length < 2 || args.length > 4) throw new NumberFormatException();
            int width = Integer.parseInt(args[0]), height = Integer.parseInt(args[1]);
            var virtual = args.length == 4 ? VirtualDisplayBinding.parse(args[2]) : null;
            String proof = args.length >= 3 ? args[args.length - 1] : "";
            if (args.length >= 3 && !proof.matches("[a-f0-9]{64}")) throw new IOException("Invalid authorized layout");
            daemon("privacy-parent-pipe", () -> readPipe(session)).start();
            daemon("privacy-hotkey", () -> hotkey(session)).start();
            daemon("privacy-window", () -> cover(session, width, height, virtual, proof)).start();
        } catch (IOException | RuntimeException failure) {
            session.end(End.FAILED);
        }
        writeProtocol(session); // Main is the only stdout writer; it is never the hard-exit watchdog.
    }

    private static void readPipe(Session session) {
        try (InputStream input = new BufferedInputStream(System.in)) {
            while (session.state.phase != Phase.ENDED) session.command(readCommand(input), System.nanoTime());
        } catch (IOException | RuntimeException failure) {
            session.end(End.FAILED);
        }
    }

    static Command readCommand(InputStream input) throws IOException {
        byte[] text = new byte[5];
        int length = 0;
        while (true) {
            int c = input.read();
            if (c < 0) return Command.EOF;
            if (c == '\n') break;
            if (length == text.length || c < 'A' || c > 'Z') return Command.INVALID;
            text[length++] = (byte) c;
        }
        return switch (new String(text, 0, length, StandardCharsets.US_ASCII)) {
            case "START" -> Command.START;
            case "PING" -> Command.PING;
            case "STOP" -> Command.STOP;
            default -> Command.INVALID;
        };
    }

    private static void watchdog(Session session) {
        while (true) {
            long now = System.nanoTime();
            session.expire(now);
            State s = session.state;
            if (s.phase == Phase.ENDED) {
                // Even a hung WindowProc, driver, EDT or blocked parent stdout cannot keep a cover up.
                if (now - s.endedAt >= EXIT_GRACE) Runtime.getRuntime().halt(1);
            } else if (s.phase == Phase.STARTING || s.phase == Phase.ACTIVE) {
                if (!session.hotkeyReady && now - s.startedAt >= HOTKEY_START_LIMIT) session.end(End.HOTKEY);
                else if ((session.hotkeyReady && now - session.hotkeyPulse >= STALL_LIMIT)
                        || (session.uiPulse != 0 && now - session.uiPulse >= STALL_LIMIT)) session.end(End.FAILED);
            }
            pause();
        }
    }

    private static void writeProtocol(Session session) {
        boolean sentActive = false;
        try (OutputStream output = new FileOutputStream(FileDescriptor.out)) {
            while (true) {
                session.expire(System.nanoTime());
                State s = session.state;
                if (s.phase == Phase.ENDED) {
                    waitForCoverCleanup(session);
                    writeLine(output, "END " + s.end.name() + "\n");
                    break;
                }
                if (s.phase == Phase.ACTIVE && !sentActive && session.state.phase == Phase.ACTIVE) {
                    writeLine(output, "ACTIVE\n");
                    sentActive = true;
                }
                pause();
            }
        } catch (IOException | RuntimeException failure) {
            session.end(End.FAILED);
            waitForCoverCleanup(session);
        } finally {
            End end = session.state.end;
            Runtime.getRuntime().halt(end == End.OFF || end == End.LOCAL_EXIT ? 0 : 1);
        }
    }

    private static void waitForCoverCleanup(Session session) {
        while (!session.uiDone && session.uiPulse != 0
                && System.nanoTime() - session.state.endedAt < CLEANUP_GRACE) pause();
    }

    private static void writeLine(OutputStream output, String text) throws IOException {
        output.write(text.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static void awaitStart(Session session) throws GuardFault {
        while (session.state.phase == Phase.WAITING) pause();
        session.requireLive();
    }

    private static void hotkey(Session session) {
        boolean registered = false;
        try {
            awaitStart(session);
            require(Platform.isWindows() && Platform.isIntel() && Native.POINTER_SIZE == 8, End.UNSUPPORTED);
            require(supportedWindows(), End.UNSUPPORTED);
            defaultInputDesktop();
            User32 win = User32.INSTANCE;
            try (Memory msg = cleared(MSG_BYTES)) {
                win.PeekMessageW(msg, null, 0, 0, 0); // Force creation of this thread's queue.
                session.requireLive();
                require(win.RegisterHotKey(null, HOTKEY_ID, MODIFIERS, VK_F9) != 0, End.HOTKEY);
                registered = true;
                session.hotkeyPulse = System.nanoTime();
                session.hotkeyReady = true;
                while (session.state.phase != Phase.ENDED) {
                    session.hotkeyPulse = System.nanoTime();
                    for (int i = 0; i < 64 && win.PeekMessageW(msg, null, 0, 0, PM_REMOVE) != 0; i++) {
                        if (msg.getInt(8) == WM_HOTKEY && msg.getLong(16) == HOTKEY_ID) {
                            session.end(End.LOCAL_EXIT);
                            return;
                        }
                        if (msg.getInt(8) == 0x0012) throw new GuardFault(End.FAILED); // WM_QUIT
                        win.DispatchMessageW(msg);
                    }
                    pause();
                }
            }
        } catch (GuardFault failure) {
            session.end(failure.code);
        } catch (RuntimeException | LinkageError failure) {
            session.end(registered ? End.FAILED : End.HOTKEY);
        } finally {
            if (registered) User32.INSTANCE.UnregisterHotKey(null, HOTKEY_ID);
        }
    }

    private static void cover(Session session, int width, int height, VirtualDisplayBinding.Target virtual, String proof) {
        try {
            awaitStart(session);
            while (!session.hotkeyReady) {
                session.requireLive();
                pause();
            }
            session.requireLive();
            session.uiPulse = System.nanoTime();
            try (Overlay overlay = new Overlay(session, width, height, virtual, proof)) {
                overlay.run();
            }
        } catch (GuardFault failure) {
            session.end(failure.code);
        } catch (RuntimeException | LinkageError failure) {
            session.end(End.FAILED);
        } finally {
            session.uiDone = true;
        }
    }

    private static final class Overlay implements AutoCloseable {
        private final Session session;
        private final int primaryWidth, primaryHeight;
        private final VirtualDisplayBinding.Target virtual;
        private final String proof;
        private final User32 win = User32.INSTANCE;
        private final WString className = new WString("JavaRemotePrivacyGuard");
        private final WndProc callback = this::windowProc; // Strongly held through DestroyWindow.
        private final ExecutorService sampler = Executors.newSingleThreadExecutor(r -> daemon("privacy-dxgi-probe", () -> {
            try { r.run(); }
            finally { releaseProbe(); }
        }));
        private final Pointer module = Kernel32.INSTANCE.GetModuleHandleW(null);
        private final List<WindowSlot> slots = new ArrayList<>(2);
        private boolean classRegistered;
        private Pointer notificationWindow;
        private CurtainLayout layout;
        private long nextVerify;
        // One duplication at a time, owned exclusively by the sampler thread.
        private DxgiDesktopCapture.Probe capture;

        Overlay(Session session, int width, int height, VirtualDisplayBinding.Target virtual, String proof) {
            this.session = session;
            primaryWidth = width;
            primaryHeight = height;
            this.virtual = virtual;
            this.proof = proof;
        }

        void run() throws GuardFault {
            try {
                require(enterPmV2(win), End.DISPLAY_UNSUPPORTED);
                layout = currentLayout(End.DISPLAY_UNSUPPORTED);
                if (!proof.isEmpty()) {
                    require(proof.equals(Win32DisplayTopology.privacyTopologyProof(layout.identified())), End.TOPOLOGY_CHANGED);
                }
                nextVerify = System.nanoTime() + VERIFY_PERIOD;
                for (Monitor monitor : layout.covered()) slots.add(new WindowSlot(monitor));
                createWindows();

                // Prove exclusion at the small size on every output before showing any full cover.
                for (WindowSlot slot : slots) {
                    openProbe(slot);
                    slot.calibrate();
                    awaitCapture(() -> { releaseProbe(); return true; });
                }
                for (WindowSlot slot : slots) slot.promote();
                awaitCapture(PrivacyGuard::dwmFlush);

                // Prove exclusion again, this time with all full covers installed at the same time.
                for (WindowSlot slot : slots) {
                    openProbe(slot);
                    verifyFullCovers();
                    sample(ProbePattern.FULL, slot.repaintPanel(ProbePattern.FULL));
                    verifyFullCovers();
                    slot.removePanel();
                    awaitCapture(() -> { releaseProbe(); return true; });
                }
                awaitCapture(PrivacyGuard::dwmFlush);
                sampler.shutdown();
                step(false); // Process any pending desktop, layout or DPI messages before committing.
                checkLayout();
                verifyFullCovers();
                session.activate(System.nanoTime());

                while (true) {
                    step(true);
                    pause();
                }
            } catch (GuardFault failure) {
                session.end(failure.code); // Begin the hard-exit clock before any native cleanup.
                throw failure;
            } catch (RuntimeException | LinkageError failure) {
                session.end(End.FAILED);
                throw failure;
            }
        }

        private void step(boolean active) throws GuardFault {
            session.requireLive();
            session.uiPulse = System.nanoTime();
            try (Memory msg = cleared(MSG_BYTES)) {
                for (int i = 0; i < 64 && win.PeekMessageW(msg, null, 0, 0, PM_REMOVE) != 0; i++) {
                    require(msg.getInt(8) != 0x0012, End.FAILED);
                    win.DispatchMessageW(msg);
                }
            }
            session.requireLive();
            long now = System.nanoTime();
            if (now - nextVerify >= 0) {
                checkLayout();
                if (active) verifyFullCovers();
                nextVerify = now + VERIFY_PERIOD;
            }
        }

        private CurtainLayout currentLayout(End failure) throws GuardFault {
            defaultInputDesktop(); // Session/lock errors retain their own classification.
            try {
                require(win.AreDpiAwarenessContextsEqual(win.GetThreadDpiAwarenessContext(), PMV2) != 0
                        && sessionValue(16, 2, failure) == 0, failure); // WTSClientProtocolType: console only.
                return Win32DisplayTopology.curtainLayout(win, primaryWidth, primaryHeight, virtual, !proof.isEmpty());
            } catch (Win32DisplayTopology.Unverified | RuntimeException | LinkageError unverified) {
                throw new GuardFault(failure);
            }
        }

        private void checkLayout() throws GuardFault {
            session.requireLive();
            require(layout.equals(currentLayout(End.TOPOLOGY_CHANGED)), End.TOPOLOGY_CHANGED);
            for (WindowSlot slot : slots) slot.checkDpi(End.TOPOLOGY_CHANGED);
        }

        private void verifyFullCovers() throws GuardFault {
            for (WindowSlot slot : slots) {
                require(slot.fullPaints != 0, End.UNSUPPORTED);
                verifyCover(slot.cover, slot.bounds, WDA_EXCLUDEFROMCAPTURE);
            }
        }

        private void openProbe(WindowSlot slot) throws GuardFault {
            checkLayout();
            awaitCapture(() -> {
                if (capture != null || !enterPmV2(win)) return false;
                capture = DxgiDesktopCapture.openForProbe(slot.bounds, slot.monitor.handle());
                return true;
            });
        }

        private void releaseProbe() {
            DxgiDesktopCapture.Probe probe = capture;
            capture = null;
            if (probe != null) probe.close();
        }

        private void sample(ProbePattern pattern, long presentedAfter) throws GuardFault {
            awaitCapture(deadline -> dwmFlush() && capture.matchesSyntheticProbe(pattern, presentedAfter, deadline));
        }

        private void awaitCapture(CaptureAction action) throws GuardFault {
            awaitCapture(deadline -> action.run());
        }

        private void awaitCapture(ProbeAction action) throws GuardFault {
            session.requireLive();
            long now = System.nanoTime(), remaining = START_LIMIT - (now - session.state.startedAt);
            require(remaining > 0, End.CAPTURE_CHECK);
            long deadline = now + Math.min(CAPTURE_LIMIT, remaining);
            Future<Boolean> result = sampler.submit(() -> action.run(deadline));
            try {
                while (!result.isDone() && System.nanoTime() - deadline < 0) {
                    step(false);
                    if (!result.isDone()) pause();
                }
                session.requireLive();
                if (result.isDone() && result.get() && System.nanoTime() - deadline < 0) return;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failure) {
                // A native or DXGI error is a failed check, not a reason to switch capture sources.
            } finally {
                if (!result.isDone()) result.cancel(true);
            }
            checkLayout(); // Classify simultaneous desktop/monitor loss before a capture failure.
            throw new GuardFault(End.CAPTURE_CHECK);
        }

        private void createWindows() throws GuardFault {
            require(module != null, End.UNSUPPORTED);
            try (Memory info = cleared(80); Memory name = cleared((className.length() + 1) * 2L)) {
                name.setWideString(0, className.toString());
                info.setInt(0, 80); // WNDCLASSEXW, x64
                info.setInt(4, 3); // CS_VREDRAW | CS_HREDRAW
                info.setPointer(8, CallbackReference.getFunctionPointer(callback));
                info.setPointer(24, module);
                info.setPointer(64, name);
                // No class cursor or background brush; we never change the user's cursor.
                require(win.RegisterClassExW(info) != 0, End.UNSUPPORTED);
                classRegistered = true;
            }
            for (WindowSlot slot : slots) slot.create();
            Pointer firstCover = slots.get(0).cover;
            require(Wts.INSTANCE.WTSRegisterSessionNotification(firstCover, 0) != 0, End.MONITOR);
            notificationWindow = firstCover;
        }

        private Pointer window(Rectangle where) throws GuardFault {
            session.requireLive();
            Pointer hwnd = win.CreateWindowExW(WINDOW_EX_STYLE, className, null, WS_POPUP,
                    where.x, where.y, where.width, where.height, null, null, module, null);
            require(hwnd != null, End.UNSUPPORTED);
            return hwnd;
        }

        private void show(WindowSlot slot, Pointer hwnd, Rectangle bounds) throws GuardFault {
            checkLayout();
            session.requireLive();
            setRectangularRegion(hwnd, bounds);
            require(win.SetWindowPos(hwnd, Pointer.createConstant(-1L), bounds.x, bounds.y, bounds.width, bounds.height,
                    SWP_NOACTIVATE | SWP_SHOWWINDOW | SWP_NOOWNERZORDER) != 0, End.UNSUPPORTED); // HWND_TOPMOST
            redraw(slot, hwnd);
            require(geometryMatches(hwnd, bounds), End.UNSUPPORTED);
        }

        private void setRectangularRegion(Pointer hwnd, Rectangle bounds) throws GuardFault {
            Gdi32 gdi = Gdi32.INSTANCE;
            Pointer region = gdi.CreateRectRgn(0, 0, bounds.width, bounds.height);
            require(region != null, End.UNSUPPORTED);
            if (win.SetWindowRgn(hwnd, region, 1) == 0) {
                gdi.DeleteObject(region);
                throw new GuardFault(End.UNSUPPORTED);
            }
            // On success the system owns region; an explicit rectangle also rules out rounded corners.
        }

        private final class WindowSlot {
            private final Monitor monitor;
            private final Rectangle bounds, probeArea;
            private Pointer panel, cover;
            private int dpi, panelPaints, coverPaints, fullPaints;
            private ProbePattern panelPattern = ProbePattern.BASE, coverPattern = ProbePattern.COVER;

            WindowSlot(Monitor monitor) {
                this.monitor = monitor;
                bounds = monitor.bounds().rectangle();
                probeArea = monitor.bounds().probeArea();
            }

            void create() throws GuardFault {
                // Both HWNDs enter their own monitor directly, never move across a DPI boundary.
                panel = window(probeArea);
                cover = window(probeArea);
                dpi = win.GetDpiForWindow(panel);
                require(dpi > 0, End.DISPLAY_UNSUPPORTED);
                checkDpi(End.DISPLAY_UNSUPPORTED);
                require(win.SetLayeredWindowAttributes(panel, 0, (byte) 0xff, LWA_ALPHA) != 0
                        && win.SetLayeredWindowAttributes(cover, 0, (byte) 0xff, LWA_ALPHA) != 0, End.UNSUPPORTED);
            }

            void calibrate() throws GuardFault {
                long presentedAfter = qpc();
                show(this, panel, probeArea);
                sample(ProbePattern.BASE, presentedAfter);

                presentedAfter = qpc();
                show(this, cover, probeArea);
                sample(ProbePattern.COVER, presentedAfter);
                verifyCover(cover, probeArea, WDA_NONE);

                require(win.SetWindowDisplayAffinity(cover, WDA_EXCLUDEFROMCAPTURE) != 0, End.UNSUPPORTED);
                verifyCover(cover, probeArea, WDA_EXCLUDEFROMCAPTURE);
                sample(ProbePattern.EXCLUDED, repaintPanel(ProbePattern.EXCLUDED));
                verifyCover(cover, probeArea, WDA_EXCLUDEFROMCAPTURE);
            }

            void promote() throws GuardFault {
                coverPattern = null; // Black-fill this same, still-excluded HWND at full physical size.
                show(this, cover, bounds);
            }

            void checkDpi(End end) throws GuardFault {
                if (dpi != 0) {
                    checkDpi(cover, end);
                    if (panel != null) checkDpi(panel, end);
                }
            }

            private void checkDpi(Pointer hwnd, End end) throws GuardFault {
                int actualDpi = win.GetDpiForWindow(hwnd);
                // An invalid/moved HWND is a window failure, not proof that the display topology changed.
                require(actualDpi != 0 && win.AreDpiAwarenessContextsEqual(win.GetWindowDpiAwarenessContext(hwnd), PMV2) != 0
                        && Pointer.nativeValue(win.MonitorFromWindow(hwnd, 0)) == monitor.handle(),
                        end == End.DISPLAY_UNSUPPORTED ? end : End.UNSUPPORTED);
                require(actualDpi == dpi, end); // Never apply a suggested move or resize after the baseline.
            }

            long repaintPanel(ProbePattern pattern) throws GuardFault {
                session.requireLive();
                require(win.IsWindowVisible(panel) != 0 && geometryMatches(panel, probeArea), End.UNSUPPORTED);
                panelPattern = pattern;
                long marker = qpc();
                redraw(this, panel);
                return marker;
            }

            void removePanel() throws GuardFault {
                require(win.DestroyWindow(panel) != 0, End.UNSUPPORTED);
                panel = null;
            }
        }

        private void redraw(WindowSlot slot, Pointer hwnd) throws GuardFault {
            boolean isCover = hwnd.equals(slot.cover);
            int before = isCover ? slot.coverPaints : slot.panelPaints;
            require(win.InvalidateRect(hwnd, null, 0) != 0 && win.UpdateWindow(hwnd) != 0
                    && (isCover ? slot.coverPaints : slot.panelPaints) != before, End.UNSUPPORTED);
            session.requireLive();
        }

        private void verifyCover(Pointer cover, Rectangle bounds, int affinity) throws GuardFault {
            require(cover != null && cover.equals(win.GetAncestor(cover, 2)) // GA_ROOT
                    && win.GetWindowThreadProcessId(cover, null) == Kernel32.INSTANCE.GetCurrentThreadId()
                    && win.IsWindowVisible(cover) != 0 && win.IsIconic(cover) == 0
                    && !cover.equals(win.GetForegroundWindow()), End.UNSUPPORTED);
            int style = win.GetWindowLongW(cover, -16), extended = win.GetWindowLongW(cover, -20);
            require((style & (WS_POPUP | WS_VISIBLE)) == (WS_POPUP | WS_VISIBLE)
                    && (style & (WS_CHILD | WS_CAPTION | WS_THICKFRAME)) == 0
                    && (extended & WINDOW_EX_STYLE) == WINDOW_EX_STYLE && geometryMatches(cover, bounds), End.UNSUPPORTED);
            try (Memory alpha = cleared(1); Memory value = cleared(4); Memory rect = cleared(16)) {
                require(win.GetLayeredWindowAttributes(cover, null, alpha, value) != 0
                        && (alpha.getByte(0) & 0xff) == 255 && value.getInt(0) == LWA_ALPHA, End.UNSUPPORTED);
                value.setInt(0, -1);
                require(win.GetWindowDisplayAffinity(cover, value) != 0 && value.getInt(0) == affinity, End.UNSUPPORTED);
                require(Dwm.INSTANCE.DwmGetWindowAttribute(cover, DWMWA_CLOAKED, value, 4) >= 0
                        && value.getInt(0) == 0, End.UNSUPPORTED);
                require(Dwm.INSTANCE.DwmGetWindowAttribute(cover, DWMWA_EXTENDED_FRAME_BOUNDS, rect, 16) >= 0
                        && sameRect(rect, 0, bounds), End.UNSUPPORTED);
            }
            verifyNoWindowAbove(cover, bounds);
        }

        private boolean geometryMatches(Pointer hwnd, Rectangle bounds) {
            try (Memory rect = cleared(16); Memory pt = cleared(8)) {
                Rectangle local = new Rectangle(0, 0, bounds.width, bounds.height);
                return win.GetWindowRect(hwnd, rect) != 0 && sameRect(rect, 0, bounds)
                        && win.GetClientRect(hwnd, rect) != 0 && sameRect(rect, 0, local)
                        && win.ClientToScreen(hwnd, pt) != 0 && pt.getInt(0) == bounds.x && pt.getInt(4) == bounds.y
                        && win.GetWindowRgnBox(hwnd, rect) == 2 && sameRect(rect, 0, local); // SIMPLEREGION
            }
        }

        private void verifyNoWindowAbove(Pointer cover, Rectangle covered) throws GuardFault {
            try (Memory rect = cleared(16); Memory cloak = cleared(4)) {
                Pointer next = win.GetWindow(cover, 3); // GW_HWNDPREV = next higher z-order window.
                for (int checked = 0; next != null; checked++, next = win.GetWindow(next, 3)) {
                    require(checked < 256, End.UNSUPPORTED); // Never chase unbounded or unstable z-order chains.
                    if (win.IsWindowVisible(next) == 0 || win.IsIconic(next) != 0) continue;
                    require(win.GetWindowRect(next, rect) != 0, End.UNSUPPORTED);
                    if (rect.getInt(0) >= covered.x + covered.width || rect.getInt(8) <= covered.x
                            || rect.getInt(4) >= covered.y + covered.height || rect.getInt(12) <= covered.y) continue;
                    require(Dwm.INSTANCE.DwmGetWindowAttribute(next, DWMWA_CLOAKED, cloak, 4) >= 0
                            && cloak.getInt(0) != 0, End.UNSUPPORTED);
                }
            }
        }

        private WindowSlot slotFor(Pointer hwnd) {
            for (WindowSlot slot : slots) if (hwnd.equals(slot.cover) || hwnd.equals(slot.panel)) return slot;
            return null;
        }

        private long windowProc(Pointer hwnd, int message, long wparam, long lparam) {
            try {
                switch (message) {
                    case WM_PAINT -> {
                        WindowSlot slot = slotFor(hwnd);
                        if (slot != null) {
                            if (hwnd.equals(slot.cover)) {
                                if (paint(hwnd, slot.coverPattern, slot.bounds)) slot.fullPaints++;
                                slot.coverPaints++;
                            } else {
                                paint(hwnd, slot.panelPattern, slot.bounds);
                                slot.panelPaints++;
                            }
                            return 0;
                        }
                    }
                    case WM_ERASEBKGND -> { return 1; } // WM_PAINT redraws the entire invalidated client.
                    case WM_NCHITTEST -> { return -1; } // HTTRANSPARENT; layered + transparent passes mouse input through.
                    case WM_MOUSEACTIVATE -> { return 3; } // MA_NOACTIVATE
                    case WM_SETCURSOR -> { return 1; } // Do not let DefWindowProc set a cursor for either popup.
                    case WM_DISPLAYCHANGE -> { session.end(End.TOPOLOGY_CHANGED); return 0; }
                    case WM_DPICHANGED -> {
                        WindowSlot slot = slotFor(hwnd);
                        // Creation can deliver an initial notification before the HWND/DPI baseline is known.
                        if (slot != null && slot.dpi != 0 && ((wparam & 0xffff) != slot.dpi
                                || ((wparam >>> 16) & 0xffff) != slot.dpi)) session.end(End.TOPOLOGY_CHANGED);
                        return 0;
                    }
                    case WM_WTSSESSION_CHANGE, WM_ENDSESSION -> { session.end(End.MONITOR); return 0; }
                    case WM_QUERYENDSESSION -> { session.end(End.MONITOR); return 1; }
                    case WM_CLOSE -> { session.end(End.UNSUPPORTED); return 0; }
                    default -> { }
                }
                return win.DefWindowProcW(hwnd, message, wparam, lparam);
            } catch (GuardFault | RuntimeException | LinkageError failure) {
                session.end(End.UNSUPPORTED);
                return 0;
            }
        }

        private boolean paint(Pointer hwnd, ProbePattern pattern, Rectangle fullBounds) throws GuardFault {
            try (Memory paint = cleared(72); Memory rect = cleared(16)) { // x64 PAINTSTRUCT, RECT
                Pointer dc = win.BeginPaint(hwnd, paint);
                require(dc != null, End.UNSUPPORTED);
                try {
                    require(win.GetClientRect(hwnd, rect) != 0, End.UNSUPPORTED);
                    int width = rect.getInt(8), height = rect.getInt(12);
                    boolean full = pattern == null && width == fullBounds.width && height == fullBounds.height;
                    Gdi32 gdi = Gdi32.INSTANCE;
                    if (pattern == null) {
                        require(win.FillRect(dc, rect, gdi.GetStockObject(4)) != 0, End.UNSUPPORTED); // BLACK_BRUSH
                        // During resize the same HWND can repaint while still small. A subsequent full
                        // redraw is required by show(), and only the full-size paint needs the label.
                        if (full) {
                            rect.setInt(4, height / 2 - 18);
                            rect.setInt(12, height / 2 + 18);
                            require(gdi.SetTextColor(dc, 0x00ffffff) != -1 && gdi.SetBkMode(dc, 1) != 0, End.UNSUPPORTED);
                            require(win.DrawTextW(dc, new WString(EXIT_LABEL), EXIT_LABEL.length(), rect,
                                    0x0001 | 0x0004 | 0x0020 | 0x0800) > 0, End.UNSUPPORTED);
                        }
                    } else {
                        require(width == DxgiDesktopCapture.PROBE_WIDTH && height == DxgiDesktopCapture.PROBE_HEIGHT,
                                End.UNSUPPORTED);
                        for (int i = 0; i < 4; i++) {
                            int rgb = pattern.rgb(i);
                            int x = (i % 2) * width / 2, y = (i / 2) * height / 2;
                            putRect(rect, new Rectangle(x, y, width / 2, height / 2));
                            int colorRef = ((rgb & 255) << 16) | (rgb & 0xff00) | ((rgb >>> 16) & 255);
                            Pointer brush = gdi.CreateSolidBrush(colorRef);
                            require(brush != null, End.UNSUPPORTED);
                            try { require(win.FillRect(dc, rect, brush) != 0, End.UNSUPPORTED); }
                            finally { gdi.DeleteObject(brush); }
                        }
                    }
                    require(gdi.GdiFlush() != 0, End.UNSUPPORTED);
                    return full;
                } finally {
                    require(win.EndPaint(hwnd, paint) != 0, End.UNSUPPORTED);
                }
            }
        }

        @Override public void close() {
            sampler.shutdownNow(); // May interrupt a capture check; never wait for a native COM call.
            for (WindowSlot slot : slots) {
                if (slot.panel != null) cleanup(() -> win.ShowWindow(slot.panel, SW_HIDE));
                if (slot.cover != null) cleanup(() -> win.ShowWindow(slot.cover, SW_HIDE));
            }
            if (notificationWindow != null) cleanup(() -> Wts.INSTANCE.WTSUnRegisterSessionNotification(notificationWindow));
            for (WindowSlot slot : slots) {
                if (slot.cover != null) cleanup(() -> win.DestroyWindow(slot.cover));
                if (slot.panel != null) cleanup(() -> win.DestroyWindow(slot.panel));
            }
            if (classRegistered) cleanup(() -> win.UnregisterClassW(className, module));
            // Any failed or stalled cleanup is bounded by the process watchdog; OS destroys all HWNDs.
        }

        private void cleanup(Runnable action) {
            try { action.run(); }
            catch (RuntimeException | LinkageError ignored) { /* Continue removing the other HWNDs. */ }
        }
    }

    private static boolean enterPmV2(User32 win) {
        return win.SetThreadDpiAwarenessContext(PMV2) != null
                && win.AreDpiAwarenessContextsEqual(win.GetThreadDpiAwarenessContext(), PMV2) != 0;
    }

    private static void defaultInputDesktop() throws GuardFault {
        try {
            User32 win = User32.INSTANCE;
            Pointer station = win.GetProcessWindowStation();
            Pointer thread = win.GetThreadDesktop(Kernel32.INSTANCE.GetCurrentThreadId());
            require("WinSta0".equalsIgnoreCase(objectName(station)) && "Default".equalsIgnoreCase(objectName(thread)),
                    End.MONITOR);
            Pointer input = win.OpenInputDesktop(0, 0, 0x0001); // DESKTOP_READOBJECTS, no switching.
            require(input != null, End.MONITOR);
            try {
                require("Default".equalsIgnoreCase(objectName(input)), End.MONITOR);
            } finally {
                require(win.CloseDesktop(input) != 0, End.MONITOR);
            }
            // OpenInputDesktop alone can return a saved desktop for a disconnected session.
            require(sessionValue(8, 4, End.MONITOR) == 0, End.MONITOR); // WTSConnectState / WTSActive
        } catch (RuntimeException | LinkageError failure) {
            throw new GuardFault(End.MONITOR);
        }
    }

    private static int sessionValue(int type, int size, End failure) throws GuardFault {
        PointerByReference data = new PointerByReference();
        try (Memory bytes = cleared(4)) {
            try {
                require(Wts.INSTANCE.WTSQuerySessionInformationW(null, -1, type, data, bytes) != 0
                        && data.getValue() != null && bytes.getInt(0) >= size, failure); // WTS_CURRENT_SESSION
                return size == 2 ? Short.toUnsignedInt(data.getValue().getShort(0)) : data.getValue().getInt(0);
            } finally {
                if (data.getValue() != null) Wts.INSTANCE.WTSFreeMemory(data.getValue());
            }
        }
    }

    private static String objectName(Pointer object) throws GuardFault {
        require(object != null, End.MONITOR);
        try (Memory text = cleared(256); Memory size = cleared(4)) {
            require(User32.INSTANCE.GetUserObjectInformationW(object, 2, text, 256, size) != 0
                    && size.getInt(0) > 2 && size.getInt(0) <= 256, End.MONITOR); // UOI_NAME (byte count)
            return wide(text, 0, size.getInt(0) / 2);
        }
    }

    private static String wide(Memory value, long offset, int maxChars) throws GuardFault {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < maxChars; i++) {
            char c = (char) value.getShort(offset + 2L * i);
            if (c == 0) {
                require(!text.isEmpty(), End.MONITOR);
                return text.toString();
            }
            text.append(c);
        }
        throw new GuardFault(End.MONITOR);
    }

    private static boolean supportedWindows() {
        try (Memory version = cleared(276)) { // RTL_OSVERSIONINFOW, not a manifest-virtualized version API.
            version.setInt(0, 276);
            return NtDll.INSTANCE.RtlGetVersion(version) == 0 && version.getInt(4) >= 10 && version.getInt(12) >= 19041;
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private static boolean dwmFlush() { return Dwm.INSTANCE.DwmFlush() >= 0; }

    private static long qpc() throws GuardFault {
        try (Memory value = cleared(8)) {
            require(Kernel32.INSTANCE.QueryPerformanceCounter(value) != 0 && value.getLong(0) > 0, End.CAPTURE_CHECK);
            return value.getLong(0);
        }
    }

    private static Memory cleared(long bytes) { Memory data = new Memory(bytes); data.clear(); return data; }
    private static long ms(long value) { return TimeUnit.MILLISECONDS.toNanos(value); }
    private static void pause() { LockSupport.parkNanos(TICK); }

    private static void putRect(Memory nativeRect, Rectangle r) {
        nativeRect.setInt(0, r.x);
        nativeRect.setInt(4, r.y);
        nativeRect.setInt(8, r.x + r.width);
        nativeRect.setInt(12, r.y + r.height);
    }

    private static boolean sameRect(Memory nativeRect, int offset, Rectangle r) {
        return nativeRect.getInt(offset) == r.x && nativeRect.getInt(offset + 4) == r.y
                && nativeRect.getInt(offset + 8) == r.x + r.width && nativeRect.getInt(offset + 12) == r.y + r.height;
    }

    private static void require(boolean condition, End end) throws GuardFault {
        if (!condition) throw new GuardFault(end);
    }

    private static Thread daemon(String name, Runnable work) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    private static final class GuardFault extends Exception {
        @java.io.Serial private static final long serialVersionUID = 1L;
        final End code;
        GuardFault(End code) { super(null, null, false, false); this.code = code; }
    }

    @FunctionalInterface private interface CaptureAction { boolean run() throws IOException; }
    @FunctionalInterface private interface ProbeAction { boolean run(long deadline) throws IOException; }
    private interface WndProc extends StdCallLibrary.StdCallCallback {
        long callback(Pointer hwnd, int message, long wparam, long lparam);
    }

    private interface Kernel32 extends StdCallLibrary {
        Kernel32 INSTANCE = Native.load("kernel32", Kernel32.class); // Already loaded by Windows.
        int GetSystemDirectoryW(char[] buffer, int capacity);
        int GetCurrentThreadId();
        Pointer GetModuleHandleW(WString module);
        int QueryPerformanceCounter(Pointer value);
    }

    private static final class SystemDlls {
        private static final String DIR = directory();
        private static String directory() {
            char[] buf = new char[32768];
            int count = Kernel32.INSTANCE.GetSystemDirectoryW(buf, buf.length);
            if (count <= 0 || count >= buf.length) throw new IllegalStateException("Missing system directory");
            return new String(buf, 0, count);
        }
        static String path(String name) { return DIR + "\\" + name + ".dll"; }
    }

    private interface NtDll extends StdCallLibrary {
        NtDll INSTANCE = Native.load(SystemDlls.path("ntdll"), NtDll.class);
        int RtlGetVersion(Pointer version);
    }

    private interface Wts extends StdCallLibrary {
        Wts INSTANCE = Native.load(SystemDlls.path("wtsapi32"), Wts.class);
        int WTSQuerySessionInformationW(Pointer server, int session, int type, PointerByReference data, Pointer bytes);
        void WTSFreeMemory(Pointer data);
        int WTSRegisterSessionNotification(Pointer window, int flags);
        int WTSUnRegisterSessionNotification(Pointer window);
    }

    private interface Dwm extends StdCallLibrary {
        Dwm INSTANCE = Native.load(SystemDlls.path("dwmapi"), Dwm.class);
        int DwmFlush();
        int DwmGetWindowAttribute(Pointer window, int attribute, Pointer value, int bytes);
    }

    private interface Gdi32 extends StdCallLibrary {
        Gdi32 INSTANCE = Native.load(SystemDlls.path("gdi32"), Gdi32.class);
        Pointer GetStockObject(int index);
        Pointer CreateSolidBrush(int colorRef);
        Pointer CreateRectRgn(int left, int top, int right, int bottom);
        int DeleteObject(Pointer object);
        int SetTextColor(Pointer dc, int color);
        int SetBkMode(Pointer dc, int mode);
        int GdiFlush();
    }

    private interface User32 extends StdCallLibrary, Win32DisplayTopology.Api {
        User32 INSTANCE = Native.load(SystemDlls.path("user32"), User32.class);
        int PeekMessageW(Pointer msg, Pointer window, int min, int max, int remove);
        long DispatchMessageW(Pointer msg);
        int RegisterHotKey(Pointer window, int id, int modifiers, int vk);
        int UnregisterHotKey(Pointer window, int id);
        Pointer GetProcessWindowStation();
        Pointer GetThreadDesktop(int threadId);
        Pointer OpenInputDesktop(int flags, int inherit, int access);
        int CloseDesktop(Pointer desktop);
        int GetUserObjectInformationW(Pointer object, int index, Pointer data, int bytes, Pointer needed);
        Pointer SetThreadDpiAwarenessContext(Pointer context);
        Pointer GetThreadDpiAwarenessContext();
        int AreDpiAwarenessContextsEqual(Pointer left, Pointer right);
        Pointer GetWindowDpiAwarenessContext(Pointer window);
        int GetDpiForWindow(Pointer window);
        Pointer MonitorFromWindow(Pointer window, int flags);
        short RegisterClassExW(Pointer info);
        int UnregisterClassW(WString windowClass, Pointer module);
        Pointer CreateWindowExW(int extended, WString windowClass, WString title, int style, int x, int y,
                int w, int h, Pointer parent, Pointer menu, Pointer instance, Pointer arg);
        int SetLayeredWindowAttributes(Pointer window, int colorKey, byte alpha, int flags);
        int GetLayeredWindowAttributes(Pointer window, Pointer colorKey, Pointer alpha, Pointer flags);
        int SetWindowDisplayAffinity(Pointer window, int affinity);
        int GetWindowDisplayAffinity(Pointer window, Pointer affinity);
        int SetWindowRgn(Pointer window, Pointer region, int redraw);
        int GetWindowRgnBox(Pointer window, Pointer rect);
        int SetWindowPos(Pointer window, Pointer after, int x, int y, int width, int height, int flags);
        int ShowWindow(Pointer window, int command);
        int IsWindowVisible(Pointer window);
        int IsIconic(Pointer window);
        int GetWindowLongW(Pointer window, int index);
        Pointer GetAncestor(Pointer window, int flags);
        int GetWindowThreadProcessId(Pointer window, Pointer processId);
        Pointer GetWindow(Pointer window, int command);
        Pointer GetForegroundWindow();
        int GetWindowRect(Pointer window, Pointer rect);
        int GetClientRect(Pointer window, Pointer rect);
        int ClientToScreen(Pointer window, Pointer point);
        int InvalidateRect(Pointer window, Pointer rect, int erase);
        int UpdateWindow(Pointer window);
        Pointer BeginPaint(Pointer window, Pointer paint);
        int EndPaint(Pointer window, Pointer paint);
        int FillRect(Pointer dc, Pointer rect, Pointer brush);
        int DrawTextW(Pointer dc, WString text, int length, Pointer rect, int format);
        long DefWindowProcW(Pointer window, int message, long wparam, long lparam);
        int DestroyWindow(Pointer window);
    }
}
