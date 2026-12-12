package localremote;

import java.awt.AWTError;
import java.awt.AWTException;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import javax.imageio.ImageIO;

/**
 * Isolated Java 17 desktop worker. Stdout is exclusively the JRM3 binary stream;
 * stdin carries trusted-parent commands, which are nevertheless range checked.
 * Each command starts with a positive, strictly increasing long sequence, then
 * its byte opcode and payload. The worker starts parked until BEGIN_CAPTURE; it
 * can process recovery releases and stop without ever grabbing the desktop.
 * Successful commands return type 3 ACKs containing
 * that sequence and snapshots of the remote pressed-key and pressed-button sets.
 * Coordinates on Windows x64 are pixels relative to the verified capture viewport.
 * The capture thread publishes display generations; guarded input cannot cross one
 * or run before its first full frame. Raw key/button up is for crash recovery only.
 *
 * <p>Clipboard text explicitly replaces the clipboard, is not restored, and uses
 * VK_CONTROL + VK_V; no clipboard access occurs for any other command.
 *
 * <p>There is one capture/PNG/output thread and no frame queue. A native Robot
 * call may hang while holding robotLock: killing/restarting that isolated process
 * on a heartbeat timeout is deliberately the parent's responsibility.
 */
public final class CaptureWorker {
    private static final int MAGIC = WorkerBridge.WORKER_MAGIC;
    private static final int TILE_SIZE = 256;
    private static final long MAX_PIXELS = 12_000_000L;
    private static final int MAX_TEXT_CHARS = 4096;
    private static final long MAX_BACKOFF_MS = 2000;

    private final DataInputStream input;
    private final DataOutputStream output;
    private final Object robotLock = new Object();
    private final Object outputLock = new Object();
    // Accessed under robotLock. Bulk release uses only these remote-owned states;
    // explicit up commands can additionally recover states tracked by the parent.
    private final Set<Integer> pressedKeys = new LinkedHashSet<>();
    private final Set<Integer> pressedButtons = new LinkedHashSet<>();
    private final Set<String> reportedErrors = new HashSet<>();
    private final long periodNanos;
    private final CaptureMode captureMode;
    private volatile boolean closing;
    // All viewport/input state is under robotLock. Plan creation and pixel publication belong
    // to the capture thread. The command thread can fence a plan, but never writes a catalog.
    private Plan plan;
    private NativeDisplays.Display canvasPointerOutput;
    private Selection pendingSelect;
    private String requestedDisplay = ""; // empty follows the actual primary, not another secondary
    private boolean inputReady, hasSourceImage, needsEpoch, videoInputOnly, forcePng;
    // Commands change this under robotLock; encoding checks it without taking that lock.
    private volatile long modeSequence;
    private Screen screen, robotScreen;
    private Robot robot;
    private Thread captureThread;

    private CaptureWorker(int fps, CaptureMode captureMode, DataInputStream input, DataOutputStream output) {
        this.input = input;
        this.output = output;
        this.captureMode = captureMode;
        periodNanos = 1_000_000_000L / fps;
    }

    public static void main(String[] args) {
        final int fps;
        final CaptureMode captureMode;
        try {
            if (args.length > 3) {
                throw new IllegalArgumentException();
            }
            fps = args.length > 0 ? Integer.parseInt(args[0]) : 8;
            int tileSize = args.length > 1 ? Integer.parseInt(args[1]) : TILE_SIZE;
            captureMode = args.length > 2 ? CaptureMode.valueOf(args[2]) : CaptureMode.COMPATIBILITY;
            if (fps < 1 || fps > 15 || tileSize != TILE_SIZE) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException invalidArguments) {
            System.err.println("CaptureWorker: invalid arguments");
            System.exit(2);
            return;
        }
        ImageIO.setUseCache(false);
        CaptureWorker worker = new CaptureWorker(fps, captureMode,
                new DataInputStream(new BufferedInputStream(System.in)),
                // Bypass PrintStream, which would silently swallow broken-pipe errors.
                new DataOutputStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out))));
        int exitCode = worker.run();
        // Also terminates AWT helper threads. No join on a possibly stuck Robot call.
        System.exit(exitCode);
    }

    private int run() {
        int exitCode = 0;
        try {
            synchronized (outputLock) {
                output.writeInt(MAGIC);
                output.flush();
            }
            readCommands(); // Main thread owns stdin; only BEGIN_CAPTURE starts the capture thread.
        } catch (IOException | RuntimeException | AWTError | LinkageError failure) {
            exitCode = 1;
            System.err.println("CaptureWorker: input or protocol failure");
            try {
                reportErrorOnce("Input command failed");
            } catch (IOException outputFailure) {
                // Do not print exception messages, clipboard text, or command values.
                System.err.println("CaptureWorker: output unavailable");
            }
        } finally {
            closing = true;
            if (captureThread != null) {
                captureThread.interrupt();
            }
            synchronized (robotLock) {
                releaseRemoteLocked();
            }
        }
        return exitCode;
    }

    private void readCommands() throws IOException {
        long lastSequence = 0;
        while (!closing) {
            // Distinguish clean EOF between messages from a truncated long/payload.
            int firstSequenceByte = input.read();
            if (firstSequenceByte == -1) {
                return;
            }
            long sequence = firstSequenceByte;
            for (int i = 1; i < Long.BYTES; i++) {
                sequence = (sequence << 8) | input.readUnsignedByte();
            }
            if (sequence <= 0 || sequence <= lastSequence) {
                throw new IOException("Invalid sequence");
            }
            int command = input.readUnsignedByte();
            if (command == WorkerBridge.STOP_CAPTURE) {
                closing = true;
                if (captureThread != null) captureThread.interrupt();
            }
            switch (command) {
                case 2, 3 -> {
                    InputCommand recovery = readInput(command);
                    if (recovery.down) throw new IOException("Unguarded down command");
                    synchronized (robotLock) {
                        // Recovery UPs can precede BEGIN and need no active or even attached output.
                        injectLocked(recovery, null);
                    }
                }
                case 5, WorkerBridge.STOP_CAPTURE -> {
                    synchronized (robotLock) {
                        if (!releaseRemoteLocked()) throw new IOException("Release failed");
                    }
                }
                case WorkerBridge.BEGIN_CAPTURE -> {
                    if (captureThread != null) throw new IOException("Capture already started");
                }
                case WorkerBridge.SELECT_DISPLAY -> {
                    String id = input.readUTF();
                    if (!DisplayCatalog.validId(id) || captureMode != CaptureMode.DXGI || captureThread == null) {
                        throw new IOException("Invalid display selection");
                    }
                    synchronized (robotLock) {
                        if (pendingSelect != null) throw new IOException("Display selection already pending");
                        // SELECT is independently force-PNG: a preceding mode command may have been cleared.
                        changeModeLocked(false, sequence);
                        fenceInputLocked();
                        pendingSelect = new Selection(sequence, id);
                    }
                }
                case WorkerBridge.VIDEO_INPUT_ONLY -> {
                    boolean wanted = readBoolean();
                    synchronized (robotLock) {
                        if (captureThread == null || wanted && (captureMode != CaptureMode.DXGI
                                || !hasSourceImage || needsEpoch || pendingSelect != null || plan == null
                                || plan.canvas != null)) {
                            throw new IOException("Invalid capture mode transition");
                        }
                        if (wanted) InteractiveDesktopCheck.requireUnlockedDefault();
                        changeModeLocked(wanted, sequence);
                    }
                }
                case WorkerBridge.GUARDED_INPUT -> {
                    long expectedEpoch = input.readLong();
                    // Always consume and validate the entire payload before checking the generation.
                    InputCommand guarded = readInput(input.readUnsignedByte());
                    if (expectedEpoch < 1 || expectedEpoch > DisplayCatalog.MAX_SAFE_INTEGER) {
                        throw new IOException("Invalid input generation");
                    }
                    synchronized (robotLock) {
                        guardedInputLocked(expectedEpoch, guarded);
                    }
                }
                default -> throw new IOException("Unknown command");
            }
            synchronized (robotLock) {
                try {
                    sendAck(sequence, new ArrayList<>(pressedKeys), new ArrayList<>(pressedButtons));
                } catch (IOException outputFailure) {
                    // No further messages may follow a partially written ACK.
                    outputFailed();
                    return;
                }
            }
            lastSequence = sequence;
            if (command == WorkerBridge.BEGIN_CAPTURE) {
                captureThread = new Thread(this::captureLoop, "desktop-capture-png");
                captureThread.setDaemon(true);
                captureThread.start();
            } else if (command == WorkerBridge.SELECT_DISPLAY || command == WorkerBridge.VIDEO_INPUT_ONLY) {
                LockSupport.unpark(captureThread);
            }
        }
    }

    // DataInputStream.readBoolean accepts any nonzero byte: reject malformed values.
    private boolean readBoolean() throws IOException {
        int value = input.readUnsignedByte();
        if (value > 1) {
            throw new IOException("Invalid boolean");
        }
        return value == 1;
    }

    private InputCommand readInput(int opcode) throws IOException {
        return switch (opcode) {
            case 1 -> {
                int x = input.readInt(), y = input.readInt();
                if (x < 0 || y < 0 || x >= MAX_PIXELS || y >= MAX_PIXELS) throw new IOException("Invalid move");
                yield new InputCommand(opcode, x, y, false, null);
            }
            case 2, 3 -> {
                int value = input.readInt();
                boolean down = readBoolean();
                if (opcode == 2 ? value < 1 || value > 3 : value <= KeyEvent.VK_UNDEFINED || value > 0xffff) {
                    throw new IOException("Invalid button or key");
                }
                yield new InputCommand(opcode, value, 0, down, null);
            }
            case 4 -> {
                int amount = input.readInt();
                if (amount < -12 || amount > 12) throw new IOException("Invalid wheel");
                yield new InputCommand(opcode, amount, 0, false, null);
            }
            case 6 -> {
                String text = input.readUTF();
                if (text.length() > MAX_TEXT_CHARS) throw new IOException("Text too long");
                yield new InputCommand(opcode, 0, 0, false, text);
            }
            default -> throw new IOException("Unknown guarded input");
        };
    }

    private void changeModeLocked(boolean wanted, long sequence) throws IOException {
        if (!releaseRemoteLocked()) throw new IOException("Release failed");
        videoInputOnly = wanted;
        modeSequence = sequence; // Also cancels a PNG that is already being compared/encoded.
        if (!wanted) { inputReady = false;forcePng = true; }
        else inputReady = hasSourceImage && !needsEpoch;
    }

    private void guardedInputLocked(long expectedEpoch, InputCommand command) throws IOException {
        if (!inputReady || needsEpoch || pendingSelect != null || plan == null || expectedEpoch != plan.epoch) return;
        final NativeDisplays.DpiScope dpi;
        try {
            dpi = captureDpiScope();
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            fenceInputLocked();
            return;
        }
        try (dpi) {
            if (videoInputOnly || plan.canvas != null) {
                try { InteractiveDesktopCheck.requireUnlockedDefault(); }
                catch (IOException | RuntimeException | LinkageError unavailable) {
                    fenceInputLocked();
                    reportErrorOnce("Interactive desktop unavailable");
                    return;
                }
            }
            if (!layoutMatchesLocked(plan)) {
                fenceInputLocked();
                return;
            }
            if (plan.canvas == null) injectLocked(command, plan.active);
            else injectCanvasLocked(command);
        }
    }

    private void injectCanvasLocked(InputCommand command) throws IOException {
        if (command.opcode == 1) {
            Point point = plan.active.desktopPoint(command.value, command.second);
            canvasPointerOutput = plan.canvas.displayAt(point);
            // An empty part of the bounding rectangle belongs to no display.
            if (canvasPointerOutput != null && !NativeDisplays.moveCursor(canvasPointerOutput, point)) fenceInputLocked();
            return;
        }
        boolean needsPointer = command.opcode == 4 || (command.opcode == 2 && command.down);
        if (!needsPointer || canvasPointerOutput != null) injectLocked(command, canvasPointerOutput);
    }

    private void injectLocked(InputCommand command, NativeDisplays.Display active) throws IOException {
        int value = command.value;
        if (command.opcode == 1) {
            Point point = active.desktopPoint(value, command.second);
            if (active.monitorHandle() != 0) {
                if (!NativeDisplays.moveCursor(active, point)) fenceInputLocked();
            } else {
                ensureRobotLocked(null); // Non-Windows / unsupported-architecture compatibility only.
                robot.mouseMove(point.x, point.y);
            }
            return;
        }
        // A local mouse move may leave the selected output between remote commands. Never
        // press/wheel on another output, but do not suppress an owned or recovery release.
        if (active != null && active.monitorHandle() != 0
                && (command.opcode == 4 || (command.opcode == 2 && command.down))
                && !NativeDisplays.cursorOn(active)) return;
        ensureRobotLocked(null);
        switch (command.opcode) {
            case 2 -> {
                int mask = buttonMask(value);
                if (command.down) {
                    if (pressedButtons.add(value)) robot.mousePress(mask);
                } else {
                    robot.mouseRelease(mask);
                    pressedButtons.remove(value);
                }
            }
            case 3 -> {
                if (command.down) {
                    // Record before calling native code, so partial failure can release.
                    if (pressedKeys.add(value)) robot.keyPress(value);
                } else {
                    robot.keyRelease(value);
                    pressedKeys.remove(value);
                }
            }
            case 4 -> robot.mouseWheel(value);
            case 6 -> pasteTextLocked(command.text);
            default -> throw new IllegalStateException("Unvalidated input command");
        }
    }

    private void pasteTextLocked(String text) throws IOException {
        if (!releaseRemoteLocked()) throw new IOException("Release failed");
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        try {
            pressedKeys.add(KeyEvent.VK_CONTROL);
            robot.keyPress(KeyEvent.VK_CONTROL);
            pressedKeys.add(KeyEvent.VK_V);
            robot.keyPress(KeyEvent.VK_V);
        } finally {
            if (!releaseRemoteLocked()) throw new IOException("Paste release failed");
        }
    }

    private boolean releaseRemoteLocked() {
        canvasPointerOutput = null;
        if (robot == null) {
            return pressedKeys.isEmpty() && pressedButtons.isEmpty();
        }
        boolean released = true;
        // Reverse order: e.g. release V before CONTROL; attempt every recorded state.
        List<Integer> keys = new ArrayList<>(pressedKeys);
        for (int i = keys.size() - 1; i >= 0; i--) {
            int key = keys.get(i);
            try {
                robot.keyRelease(key);
                pressedKeys.remove(key);
            } catch (RuntimeException | AWTError failure) {
                released = false;
            }
        }
        for (int button : new ArrayList<>(pressedButtons)) {
            try {
                robot.mouseRelease(buttonMask(button));
                pressedButtons.remove(button);
            } catch (RuntimeException | AWTError failure) {
                released = false;
            }
        }
        return released;
    }

    private Screen ensureScreenLocked() throws IOException {
        GraphicsDevice device = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
        var config = device.getDefaultConfiguration();
        Rectangle bounds = config.getBounds();
        if (!validDimensions(bounds.width, bounds.height)) {
            screen = null;
            throw new IOException("Unsupported display size");
        }
        AffineTransform transform = config.getDefaultTransform();
        if (screen == null || !screen.matches(device, bounds, transform)) screen = new Screen(device, bounds, transform);
        return screen;
    }

    private void ensureRobotLocked(Screen current) throws IOException {
        if (robot == null || (current != null && robotScreen != current)) {
            try {
                // Key/button/wheel and recovery do not depend on AWT's selected display geometry.
                Robot replacement = current == null ? new Robot() : new Robot(current.device);
                replacement.setAutoDelay(0);
                replacement.setAutoWaitForIdle(false);
                robot = replacement;
                robotScreen = current;
            } catch (AWTException failure) {
                throw new IOException("Robot unavailable");
            }
        }
    }

    private NativeDisplays.DpiScope captureDpiScope() throws IOException {
        return captureMode == CaptureMode.DXGI || NativeDisplays.supportsPlatform() ? NativeDisplays.enterPmV2() : null;
    }

    // PMv2 and robotLock required on the Windows capture/input path.
    private Layout readLayoutLocked() throws IOException {
        if (captureMode == CaptureMode.DXGI || NativeDisplays.supportsPlatform()) {
            return new Layout(NativeDisplays.read(), null);
        }
        Screen awt = ensureScreenLocked();
        Rectangle b = awt.bounds;
        var primary = new NativeDisplays.Display("primary", awt.device.getIDstring(), 0, b.x, b.y, b.width, b.height,
                (int) Math.round(96 * awt.transform.getScaleX()), (int) Math.round(96 * awt.transform.getScaleY()), true);
        return new Layout(List.of(primary), awt);
    }

    private void fenceInputLocked() throws IOException {
        inputReady = false;
        canvasPointerOutput = null;
        needsEpoch = true;
        if (!releaseRemoteLocked()) throw new IOException("Release failed");
        if (captureThread != null) LockSupport.unpark(captureThread);
    }

    private boolean layoutMatchesLocked(Plan expected) {
        try {
            return expected.layout.equals(readLayoutLocked());
        } catch (IOException | RuntimeException | AWTError | LinkageError unavailable) {
            // Unverified geometry is indistinguishable from a hotplug for input safety.
            return false;
        }
    }

    private boolean confirmPlanLocked(Plan expected) throws IOException {
        try (NativeDisplays.DpiScope dpi = captureDpiScope()) {
            if (layoutMatchesLocked(expected)) return true;
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            // Failed PMv2 verification likewise fences the old plan.
        }
        fenceInputLocked();
        return false;
    }

    private Plan reconcileLocked(Layout layout, DxgiSession dxgi) throws IOException {
        boolean changed = plan == null || !layout.equals(plan.layout);
        if (!changed && pendingSelect == null && !needsEpoch && plan.active != null
                && (dxgi == null || dxgi.open())) return plan;
        inputReady = false;
        if (!releaseRemoteLocked()) throw new IOException("Release failed");
        if (changed && dxgi != null) dxgi.rejected.clear();
        List<NativeDisplays.Display> sources;
        try {
            sources = dxgi == null ? layout.displays.stream().filter(NativeDisplays.Display::primary).toList()
                    : DxgiDesktopCapture.availableDisplays(layout.displays);
            sources = sources.stream().filter(display -> wireSource(display).valid())
                    .filter(display -> dxgi == null || !dxgi.rejected.contains(display.id()))
                    .limit(DisplayCatalog.MAX_SOURCES).toList();
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            publishPlanLocked(layout, List.of(), null);
            throw unavailable;
        }
        String wanted = pendingSelect == null ? requestedDisplay : pendingSelect.id;
        NativeDisplays.Display primary = NativeDisplays.primary(sources);
        if (primary == null) sources = List.of(); // A missing primary does not authorize another output.
        DesktopCanvas overview = dxgi != null && sources.size() == layout.displays.size() ? DesktopCanvas.of(sources) : null;
        boolean wantsCanvas = DesktopCanvas.ID.equals(wanted);
        NativeDisplays.Display active = wantsCanvas ? (overview == null ? null : overview.viewport())
                : NativeDisplays.find(sources, wanted);
        if (!wantsCanvas && active == null) active = primary;
        if (dxgi != null) {
            dxgi.close(); // A new epoch needs a first desktop image, including a same-output SELECT.
            if (active != null) {
                try {
                    if (wantsCanvas) dxgi.open(overview);
                    else dxgi.capture = DxgiDesktopCapture.open(active);
                } catch (IOException unavailable) {
                    if (wantsCanvas || active.primary()) {
                        publishPlanLocked(layout, List.of(), null);
                        throw unavailable;
                    }
                    dxgi.rejected.add(active.id());
                    sources = sources.stream().filter(display -> !dxgi.rejected.contains(display.id())).toList();
                    active = primary;
                    try {
                        dxgi.capture = DxgiDesktopCapture.open(active);
                    } catch (IOException primaryUnavailable) {
                        publishPlanLocked(layout, List.of(), null);
                        throw primaryUnavailable;
                    }
                }
            }
        }
        if (!layout.equals(readLayoutLocked())) {
            fenceInputLocked();
            throw new IOException("Display layout changed while opening capture");
        }
        requestedDisplay = active != null && active.id().equals(wanted) ? wanted : "";
        var catalogSources = new ArrayList<>(sources);
        if (overview != null && catalogSources.size() == overview.displays().size()) catalogSources.add(overview.viewport());
        if (active == null && wantsCanvas) {
            publishPlanLocked(layout, List.of(), null);
            // Keep the requested view across a temporary outage. Do not fall back to a different screen.
            requestedDisplay = wanted;
            throw new IOException("Combined desktop unavailable");
        }
        return publishPlanLocked(layout, catalogSources, active, wantsCanvas ? overview : null);
    }

    private Plan publishPlanLocked(Layout layout, List<NativeDisplays.Display> sources, NativeDisplays.Display active)
            throws IOException {
        return publishPlanLocked(layout, sources, active, null);
    }

    private Plan publishPlanLocked(Layout layout, List<NativeDisplays.Display> sources, NativeDisplays.Display active,
                                   DesktopCanvas canvas) throws IOException {
        if (active == null) sources = List.of();
        Selection origin = pendingSelect;
        if (plan != null && origin == null && !needsEpoch && Objects.equals(layout, plan.layout)
                && sources.equals(plan.sources) && Objects.equals(active, plan.active)) return plan;
        long epoch = plan == null ? 1 : plan.epoch + 1;
        if (epoch > DisplayCatalog.MAX_SAFE_INTEGER) throw new IOException("Display generation exhausted");
        var catalog = new DisplayCatalog(epoch, origin == null ? 0 : origin.sequence, active == null ? "" : active.id(),
                sources.stream().map(CaptureWorker::wireSource).toList());
        try {
            synchronized (outputLock) {
                catalog.write(output);
                output.flush();
            }
        } catch (IOException outputFailure) {
            outputFailed(); // A partial catalog is fatal, not a recoverable capture error.
            throw outputFailure;
        }
        plan = new Plan(epoch, layout, List.copyOf(sources), active, canvas);
        canvasPointerOutput = null;
        inputReady = hasSourceImage = false;
        if (active == null && origin != null) requestedDisplay = origin.id;
        pendingSelect = null;
        needsEpoch = false;
        return plan;
    }

    private static DisplayCatalog.Source wireSource(NativeDisplays.Display display) {
        var identity = new DisplayCatalog.CaptureIdentity(display.monitorHandle(), display.deviceName());
        return new DisplayCatalog.Source(display.id(), display.x(), display.y(), display.width(), display.height(),
                display.dpiX(), display.dpiY(), display.primary(), identity.valid() ? identity : null);
    }

    private Acquired acquireLocked(CompatibilitySession legacy, DxgiSession dxgi) throws IOException {
        final NativeDisplays.DpiScope dpi;
        try {
            dpi = captureDpiScope();
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            captureLayoutUnavailableLocked();
            throw unavailable;
        }
        final Layout layout;
        try (dpi) {
            try {
                layout = readLayoutLocked();
            } catch (IOException | RuntimeException | AWTError | LinkageError unavailable) {
                captureLayoutUnavailableLocked();
                throw unavailable;
            }
            if (forcePng) {
                forcePng = false;
                // The duplication is owner-thread-only. Reopen for a genuinely new complete source image,
                // but retain the exact plan/epoch when the physical source has not changed.
                if (dxgi != null) {
                    dxgi.close();
                    if (plan != null && !needsEpoch && pendingSelect == null && layout.equals(plan.layout)
                            && plan.active != null) {
                        InteractiveDesktopCheck.requireUnlockedDefault();
                        if (plan.canvas != null) dxgi.open(plan.canvas);
                        else dxgi.capture = DxgiDesktopCapture.open(plan.active);
                    }
                }
            }
            Plan current = reconcileLocked(layout, dxgi);
            if (current.active == null) throw new IOException("No supported primary display");
            if (dxgi != null) return new Acquired(current, dxgi.grab(current.canvas), 3);
            return legacy.grab(current);
        }
    }

    private void captureLayoutUnavailableLocked() throws IOException {
        markCaptureFailedLocked();
        if (!releaseRemoteLocked()) throw new IOException("Release failed");
        publishPlanLocked(null, List.of(), null);
    }

    private void markCaptureFailedLocked() {
        if (hasSourceImage) needsEpoch = true;
        inputReady = false;
    }

    /** No pixel API, duplication grab, cursor capture, comparison or encoding on this path. */
    private void monitorLocked() throws IOException {
        if (plan == null || plan.active == null || needsEpoch || pendingSelect != null) {
            throw new IOException("Monitor source unavailable");
        }
        try (NativeDisplays.DpiScope dpi = captureDpiScope()) {
            InteractiveDesktopCheck.requireUnlockedDefault();
            if (!layoutMatchesLocked(plan)) {
                fenceInputLocked();
                throw new IOException("Monitor display layout changed");
            }
        }
        sendHeartbeat();
    }

    private void captureLoop() {
        try (CompatibilitySession legacy = captureMode == CaptureMode.COMPATIBILITY ? new CompatibilitySession() : null;
             DxgiSession dxgi = captureMode == CaptureMode.DXGI ? new DxgiSession() : null) {
            captureLoop(legacy, dxgi);
        }
    }

    private void captureLoop(CompatibilitySession legacy, DxgiSession dxgi) {
        int[] before = null;
        long baselineEpoch = 0, baselineMode = -1;
        int reportedBackend = 0;
        long backoffMs = 100;
        while (!closing) {
            long started = System.nanoTime();
            long delayNanos = periodNanos;
            try {
                final Acquired acquired;
                final long processingMode;
                synchronized (robotLock) {
                    if (closing) break;
                    processingMode = modeSequence;
                    try {
                        if (videoInputOnly) {
                            monitorLocked();
                            acquired = null;
                        } else acquired = acquireLocked(legacy, dxgi);
                    } catch (IOException | RuntimeException | AWTError | LinkageError failure) {
                        markCaptureFailedLocked();
                        throw failure;
                    }
                }
                if (acquired == null) {
                    before = null;baselineEpoch = 0;baselineMode = processingMode;backoffMs = 100;
                    long remaining = 250_000_000L - (System.nanoTime() - started);
                    if (remaining > 0 && !closing) LockSupport.parkNanos(this, remaining);
                    continue;
                }
                if (processingMode != modeSequence) {
                    if (acquired.image != null) acquired.image.flush();
                    before = null;
                    continue;
                }
                Plan current = acquired.plan;
                int width = current.active.width(), height = current.active.height();
                final int[] after;
                BufferedImage image = acquired.image;
                if (image == null) {
                    after = null; // DXGI idle timeout is not a capture failure.
                } else try {
                    if (image.getWidth() != width || image.getHeight() != height) throw new IOException("Capture size mismatch");
                    after = image.getRGB(0, 0, width, height, null, 0, width);
                    for (int i = 0; i < after.length; i++) after[i] &= 0x00ffffff;
                } finally {
                    image.flush();
                }
                if (current.epoch != baselineEpoch || processingMode != baselineMode) before = null;
                if (processingMode != modeSequence) { before = null;continue; }
                long beforeEncode = System.nanoTime();
                List<Tile> tiles = after == null ? List.of() : encodeTiles(before, after, width, height, processingMode);
                long encodeNs = System.nanoTime() - beforeEncode;
                synchronized (robotLock) {
                    if (closing) break;
                    // Input may have fenced the generation during encoding. Recheck physical layout
                    // before exposing new pixels even if no input has noticed a change yet.
                    boolean publish = processingMode == modeSequence && !videoInputOnly
                            && plan == current && !needsEpoch && pendingSelect == null
                            && (tiles.isEmpty() || confirmPlanLocked(current));
                    boolean updated = publish && !tiles.isEmpty();
                    try {
                        if (publish && reportedBackend != acquired.backend) {
                            sendBackend(acquired.backend);
                            reportedBackend = acquired.backend;
                        }
                        if (updated) {
                            sendUpdate(processingMode, width, height, tiles);
                            inputReady = hasSourceImage = true; // Full source precedes deltas/guarded input.
                        }
                        synchronized (outputLock) {
                            WorkerTimings.sendTick(output, beforeEncode - started, encodeNs, updated);
                        }
                    } catch (IOException outputFailure) {
                        outputFailed();
                        return;
                    }
                    if (publish && after != null) {
                        before = after;
                        baselineEpoch = current.epoch;baselineMode = processingMode;
                        synchronized (outputLock) { reportedErrors.clear(); }
                    } else if (!publish) {
                        before = null;
                    }
                }
                backoffMs = 100;
            } catch (Exception | AWTError | LinkageError failure) {
                before = null;
                if (closing) break;
                final boolean released;
                synchronized (robotLock) {
                    markCaptureFailedLocked();
                    released = releaseRemoteLocked();
                }
                if (dxgi != null) {
                    try { dxgi.close(); } catch (RuntimeException | LinkageError ignored) { }
                }
                try {
                    reportErrorOnce(captureError(failure));
                    if (!released) reportErrorOnce("Remote input release failed");
                    sendHeartbeat();
                } catch (IOException outputFailure) {
                    outputFailed();
                    return;
                }
                delayNanos = backoffMs * 1_000_000L;
                started = System.nanoTime();
                backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
            }
            // No deadline accumulation; SELECT or topology detection may wake the next round early.
            long remaining = delayNanos - (System.nanoTime() - started);
            if (remaining > 0 && !closing) LockSupport.parkNanos(this, remaining);
        }
    }

    private List<Tile> encodeTiles(int[] before, int[] after, int width, int height, long expectedMode)
            throws IOException {
        List<Tile> tiles = new ArrayList<>();
        for (int y = 0; y < height; y += TILE_SIZE) {
            int h = Math.min(TILE_SIZE, height - y);
            for (int x = 0; x < width; x += TILE_SIZE) {
                if (expectedMode != modeSequence) return List.of();
                int w = Math.min(TILE_SIZE, width - x);
                if (!changedTile(before, after, width, x, y, w, h)) {
                    continue;
                }
                BufferedImage tileImage = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                try {
                    tileImage.setRGB(0, 0, w, h, after, y * width + x, width);
                    ByteArrayOutputStream png = new ByteArrayOutputStream(w * h);
                    if (!ImageIO.write(tileImage, "png", png)) {
                        throw new IOException("PNG writer unavailable");
                    }
                    tiles.add(new Tile(x, y, w, h, png.toByteArray()));
                } finally {
                    tileImage.flush();
                }
            }
        }
        return tiles;
    }

    static boolean validDimensions(int width, int height) {
        return width > 0 && height > 0 && (long) width * height <= MAX_PIXELS;
    }

    /** Exact pixel comparison; no hash collisions or sampling can hide changes. */
    static boolean changedTile(int[] before, int[] after, int width,
                               int x, int y, int w, int h) {
        long end = ((long) y + h - 1) * width + x + w;
        if (after == null || width <= 0 || x < 0 || y < 0 || w <= 0 || h <= 0
                || (long) x + w > width || end > after.length || end < 0) {
            throw new IllegalArgumentException("Invalid tile region");
        }
        if (before == null || before.length != after.length) {
            return true;
        }
        for (int row = 0; row < h; row++) {
            int start = (y + row) * width + x;
            for (int column = 0; column < w; column++) {
                if (before[start + column] != after[start + column]) {
                    return true;
                }
            }
        }
        return false;
    }

    static int buttonMask(int button) {
        return switch (button) {
            case 1 -> InputEvent.BUTTON1_DOWN_MASK;
            case 2 -> InputEvent.BUTTON2_DOWN_MASK;
            case 3 -> InputEvent.BUTTON3_DOWN_MASK;
            default -> throw new IllegalArgumentException("Invalid button");
        };
    }

    /** Compatibility capture only: Win32 real cursor, with a fixed arrow if unavailable. */
    private static void drawPointer(BufferedImage image, Rectangle bounds) {
        if (CursorCapture.draw(image, bounds)) {
            return; // Real system cursor (arrow, I-beam, hand, resize...) already composited.
        }
        try {
            PointerInfo info = MouseInfo.getPointerInfo();
            if (info == null) {
                return;
            }
            Point location = info.getLocation();
            int x = location.x - bounds.x;
            int y = location.y - bounds.y;
            if (x < 0 || y < 0 || x >= image.getWidth() || y >= image.getHeight()) {
                return;
            }
            Graphics2D graphics = image.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON);
                int[] xs = {x, x, x + 11, x + 4, x + 7, x + 4, x + 1};
                int[] ys = {y, y + 16, y + 12, y + 12, y + 16, y + 19, y + 12};
                if (x + 12 >= image.getWidth() || y + 20 >= image.getHeight()) {
                    return;
                }
                graphics.setColor(Color.WHITE);
                graphics.fillPolygon(xs, ys, xs.length);
                graphics.setColor(Color.BLACK);
                graphics.setStroke(new BasicStroke(1.2f));
                graphics.drawPolygon(xs, ys, xs.length);
            } finally {
                graphics.dispose();
            }
        } catch (RuntimeException | AWTError ignored) {
            // Headless, permission or coordinate problems: fall back to no cursor.
        }
    }

    private void sendUpdate(long sequence, int width, int height, List<Tile> tiles) throws IOException {
        synchronized (outputLock) {
            output.writeByte(1);
            output.writeLong(sequence);
            output.writeInt(width);
            output.writeInt(height);
            output.writeInt(tiles.size());
            for (Tile tile : tiles) {
                output.writeInt(tile.x);
                output.writeInt(tile.y);
                output.writeInt(tile.width);
                output.writeInt(tile.height);
                output.writeInt(tile.png.length);
                output.write(tile.png);
            }
            output.flush();
        }
    }

    private void sendAck(long sequence, List<Integer> keys, List<Integer> buttons)
            throws IOException {
        synchronized (outputLock) {
            output.writeByte(3);
            output.writeLong(sequence);
            output.writeInt(keys.size());
            for (int key : keys) {
                output.writeInt(key);
            }
            output.writeInt(buttons.size());
            for (int button : buttons) {
                output.writeInt(button);
            }
            output.flush();
        }
    }

    private void sendBackend(int backend) throws IOException {
        synchronized (outputLock) {
            output.writeByte(4);
            output.writeByte(backend);
            output.flush();
        }
    }

    private void sendHeartbeat() throws IOException {
        synchronized (outputLock) {
            output.writeByte(0);
            output.flush();
        }
    }

    private String captureError(Throwable failure) {
        if (captureMode != CaptureMode.DXGI) return "Desktop capture unavailable";
        String message = failure instanceof IOException ? failure.getMessage() : null;
        return message != null && message.matches("[a-zA-Z0-9 ._():,+/\\-]{1,125}")
                ? "DXGI: " + message : "DXGI: Capture unavailable";
    }

    private void reportErrorOnce(String safeMessage) throws IOException {
        synchronized (outputLock) {
            if (reportedErrors.size() < 8 && reportedErrors.add(safeMessage)) {
                output.writeByte(2);
                output.writeUTF(safeMessage);
                output.flush();
                System.err.println("CaptureWorker: " + safeMessage);
            }
        }
    }

    private void outputFailed() {
        closing = true;
        System.err.println("CaptureWorker: output unavailable");
        // Main may be blocked reading stdin; process exit is the reliable wakeup.
        // If native capture owns robotLock indefinitely, the parent's timeout kills us.
        synchronized (robotLock) {
            releaseRemoteLocked();
        }
        System.exit(1);
    }

    private record Tile(int x, int y, int width, int height, byte[] png) { }
    private record InputCommand(int opcode, int value, int second, boolean down, String text) { }
    private record Selection(long sequence, String id) { }
    private record Layout(List<NativeDisplays.Display> displays, Screen awt) { }
    private record Plan(long epoch, Layout layout, List<NativeDisplays.Display> sources, NativeDisplays.Display active,
                        DesktopCanvas canvas) { }
    private record Acquired(Plan plan, BufferedImage image, int backend) { }

    private static final class Screen {
        final GraphicsDevice device;
        final Rectangle bounds;
        final AffineTransform transform;

        Screen(GraphicsDevice device, Rectangle bounds, AffineTransform transform) {
            this.device = device;
            this.bounds = new Rectangle(bounds);
            this.transform = new AffineTransform(transform);
        }

        boolean matches(GraphicsDevice candidate, Rectangle newBounds, AffineTransform newTransform) {
            return device.getIDstring().equals(candidate.getIDstring()) && bounds.equals(newBounds)
                    && transform.equals(newTransform);
        }
    }

    private final class CompatibilitySession implements AutoCloseable {
        private final WindowsScreenCapture nativeCapture = WindowsScreenCapture.open();
        private NativeDisplays.Display rejected;

        Acquired grab(Plan current) throws IOException {
            Rectangle bounds = current.active.bounds();
            BufferedImage image = null;
            int backend = 1; // Java Robot
            if (nativeCapture != null && !current.active.equals(rejected)) {
                try {
                    image = nativeCapture.grab(bounds);
                    backend = 2; // Windows GDI, still primary-only.
                } catch (IOException | RuntimeException | LinkageError unavailable) {
                    rejected = current.active;
                    try { nativeCapture.close(); } catch (RuntimeException | LinkageError ignored) { }
                    System.err.println("CaptureWorker: native capture unavailable; using Robot");
                }
            }
            if (image == null) {
                Screen awt = ensureScreenLocked();
                if (!awt.bounds.equals(bounds) || (current.active.monitorHandle() != 0 && !awt.transform.isIdentity())) {
                    throw new IOException("AWT primary does not match the captured viewport");
                }
                ensureRobotLocked(awt);
                image = robot.createScreenCapture(bounds);
            }
            drawPointer(image, bounds);
            return new Acquired(current, image, backend);
        }

        @Override public void close() {
            if (nativeCapture != null) nativeCapture.close();
        }
    }

    private static final class DxgiSession implements AutoCloseable {
        private DxgiDesktopCapture capture;
        private final Map<String, DxgiDesktopCapture> canvasCaptures = new LinkedHashMap<>();
        private final Map<String, BufferedImage> canvasFrames = new LinkedHashMap<>();
        // Do not advertise a known unacquirable alternate again until the actual topology changes.
        private final Set<String> rejected = new HashSet<>();

        boolean open() { return capture != null || !canvasCaptures.isEmpty(); }

        void open(DesktopCanvas canvas) throws IOException {
            for (var display : canvas.displays()) {
                canvasCaptures.put(display.id(), DxgiDesktopCapture.open(display));
            }
        }

        BufferedImage grab(DesktopCanvas canvas) throws IOException {
            if (canvas == null) return capture.grab();
            boolean updated = false;
            for (var entry : canvasCaptures.entrySet()) {
                BufferedImage image = entry.getValue().grab();
                if (image != null) {
                    BufferedImage old = canvasFrames.put(entry.getKey(), image);
                    if (old != null) old.flush();
                    updated = true;
                }
            }
            return updated && canvasFrames.size() == canvasCaptures.size() ? canvas.compose(canvasFrames) : null;
        }

        @Override public void close() {
            DxgiDesktopCapture old = capture;
            capture = null;
            if (old != null) old.close();
            for (DxgiDesktopCapture source : canvasCaptures.values()) source.close();
            canvasCaptures.clear();
            for (BufferedImage frame : canvasFrames.values()) frame.flush();
            canvasFrames.clear();
        }
    }
}
