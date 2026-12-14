package localremote;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/** Starts and verifies the Windows display owned by a software device lease. */
final class VirtualDisplaySession implements AutoCloseable {
    private static final Duration WAIT = Duration.ofSeconds(8);
    private final WindowsSoftwareDisplay device;
    private final List<Win32DisplayTopology.Output> baseline;
    private final Win32DisplayTopology.Output target;
    private VirtualDisplayBinding binding;
    private boolean closed;

    private VirtualDisplaySession(WindowsSoftwareDisplay device, List<Win32DisplayTopology.Output> baseline,
                                  Win32DisplayTopology.Output target) {
        this.device = device;
        this.baseline = baseline;
        this.target = target;
    }

    /** Called by the local device owner after the operator approves creation. */
    static VirtualDisplaySession open() throws IOException, InterruptedException {
        return open(Win32DisplayTopology.Mode.QHD_60);
    }

    static VirtualDisplaySession open(Win32DisplayTopology.Mode mode) throws IOException, InterruptedException {
        if (!Win32DisplayTopology.Mode.QHD_60.equals(mode) && !Win32DisplayTopology.Mode.TABLET_60.equals(mode))
            throw new IOException("不支持的超级屏模式。");
        var staged = VirtualDisplayPackage.inspect();
        if (staged.state() != VirtualDisplayPackage.State.REVIEWED) throw new IOException(staged.state().label);
        var present = VirtualDisplayStatus.detect();
        if (present != VirtualDisplayStatus.State.MISSING) throw new IOException(present.label);
        var baseline = Win32DisplayTopology.inspectForVirtualDisplay();
        if (baseline.stream().anyMatch(output -> output.adapter() == null || output.adapter().mttVdd())) {
            throw new IOException("现有显示器的设备身份无法确认。");
        }
        try (var settings = mode.equals(Win32DisplayTopology.Mode.TABLET_60)
                ? VirtualDisplayPackage.tabletSettings() : null) {
            return create(mode, staged, baseline);
        }
    }

    private static VirtualDisplaySession create(Win32DisplayTopology.Mode mode, VirtualDisplayPackage.Inspection staged,
                                                List<Win32DisplayTopology.Output> baseline) throws IOException, InterruptedException {
        var device = WindowsSoftwareDisplay.open();
        try {
            var target = awaitTarget(device.instanceId(), baseline, staged, mode, null, null);
            if (!mode.matches(target)) {
                var expected = Win32DisplayTopology.setOwnedMode(baseline, target, mode);
                target = awaitTarget(device.instanceId(), baseline, staged, mode, target.targetPath(), expected);
            }
            return new VirtualDisplaySession(device, baseline, target);
        } catch (IOException | InterruptedException | RuntimeException | LinkageError failure) {
            try {
                device.close();
                if (!(failure instanceof InterruptedException)) verifyRemoval(baseline);
            } catch (InterruptedException cleanup) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(cleanup);
            } catch (IOException | RuntimeException | LinkageError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    Win32DisplayTopology.Output target() {
        return target;
    }

    synchronized VirtualDisplayBinding.Target bindCapture() throws IOException {
        if (closed) throw new IOException("超级屏设备已关闭。");
        if (binding == null) binding = VirtualDisplayBinding.open(device.instanceId(), target.targetPath());
        return binding.target();
    }

    @Override public synchronized void close() {
        if (closed) return;
        try {
            if (binding != null) binding.close();
        } finally {
            device.close();
            closed = true;
        }
    }

    /** PnP's unplug completes asynchronously even after the handle has closed. */
    void verifyRemoval() throws IOException, InterruptedException {
        verifyRemoval(baseline);
    }

    static void verifyRemoval(List<Win32DisplayTopology.Output> baseline) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        do {
            var current = readActiveOutputs();
            if (current != null && current.size() == baseline.size() && unmodified(baseline, current)
                    && VirtualDisplayStatus.detect() == VirtualDisplayStatus.State.MISSING) return;
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        throw new IOException("Windows 尚未确认超级屏已回收，或原显示布局已发生变化。");
    }

    private static Win32DisplayTopology.Output awaitTarget(String instanceId, List<Win32DisplayTopology.Output> baseline,
                                                           VirtualDisplayPackage.Inspection staged, Win32DisplayTopology.Mode mode,
                                                           String expectedPath, Win32DisplayTopology.Bounds expectedBounds)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        do {
            var current = readActiveOutputs();
            if (current != null) {
                if (!unmodified(baseline, current)) throw new IOException("创建超级屏时现有显示布局发生变化。");
                var own = addedTarget(instanceId, baseline, current);
                if (own != null && (expectedBounds == null || expectedPath.equals(own.targetPath())
                        && mode.matches(own) && expectedBounds.rectangle().equals(own.desktop().bounds()))
                        && VirtualDisplayStatus.detect() == VirtualDisplayStatus.State.RUNNING) {
                    String driver = VirtualDisplayStatus.activeDriverInf(instanceId);
                    if (driver != null) {
                        if (!staged.publishedInf().equalsIgnoreCase(driver) || !staged.equals(VirtualDisplayPackage.inspect())) {
                            throw new IOException("超级屏设备使用的驱动与已审核的驱动包不一致。");
                        }
                        return own;
                    }
                }
            }
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        throw new IOException(expectedBounds == null ? "Windows 未确认新的扩展超级屏。"
                : "Windows 未确认超级屏支持 " + mode.width() + " × " + mode.height() + "、60 Hz。");
    }

    private static List<Win32DisplayTopology.Output> readActiveOutputs() {
        try {
            return Win32DisplayTopology.inspectForVirtualDisplay();
        } catch (IOException unavailableDuringTransition) {
            return null;
        }
    }

    static Win32DisplayTopology.Output addedTarget(String instanceId, List<Win32DisplayTopology.Output> baseline,
                                                    List<Win32DisplayTopology.Output> current) {
        if (current.size() != baseline.size() + 1 || !unmodified(baseline, current)) return null;
        for (var candidate : current) {
            if (candidate.adapter() != null && candidate.adapter().mttVdd()
                    && candidate.adapter().instanceId().equalsIgnoreCase(instanceId)
                    && candidate.kind() == Win32DisplayTopology.Kind.VIRTUAL
                    && candidate.rotation() == 1 && candidate.desktop().primary() == baseline.isEmpty()
                    && (!baseline.isEmpty() || candidate.desktop().x() == 0 && candidate.desktop().y() == 0)
                    && baseline.stream().noneMatch(output -> output.targetPath().equals(candidate.targetPath())
                            || output.desktop().bounds().intersects(candidate.desktop().bounds()))) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean unmodified(List<Win32DisplayTopology.Output> baseline,
                                       List<Win32DisplayTopology.Output> current) {
        return baseline.stream().allMatch(prior -> current.stream().anyMatch(output -> sameOutput(prior, output)));
    }

    private static boolean sameOutput(Win32DisplayTopology.Output before, Win32DisplayTopology.Output after) {
        var prior = before.desktop();
        var current = after.desktop();
        return before.targetPath().equals(after.targetPath()) && before.adapter() != null && before.adapter().equals(after.adapter())
                && before.kind() == after.kind() && before.rotation() == after.rotation() && before.refresh() == after.refresh()
                && java.util.Objects.equals(before.signal(), after.signal())
                && prior.primary() == current.primary() && prior.bounds().equals(current.bounds())
                && prior.dpiX() == current.dpiX() && prior.dpiY() == current.dpiY();
    }
}
