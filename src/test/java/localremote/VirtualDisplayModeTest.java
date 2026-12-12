package localremote;

import com.sun.jna.Memory;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class VirtualDisplayModeTest {
    private static final Win32DisplayTopology.Mode MODE = Win32DisplayTopology.Mode.QHD_60;
    private static final int PATH = 72, MODE_INFO = 64;

    public static void main(String[] args) throws Exception {
        verifyPlacement();
        verifyReadBack();
        verifyLastTimingRemoved();
        try (var original = fixture();
                var proposal = Win32DisplayTopology.proposeMode(original, 1,
                        new Win32DisplayTopology.Bounds(2560, 0, 2560, 1440), MODE)) {
            verifyProposal(original, proposal);
            verifyApplyGuards(proposal);
            original.paths().setInt(12, original.paths().getInt(PATH + 12));
            try (var ignored = Win32DisplayTopology.proposeMode(original, 1,
                    new Win32DisplayTopology.Bounds(2560, 0, 2560, 1440), MODE)) {
                throw new AssertionError("shared physical source accepted");
            } catch (Win32DisplayTopology.Unverified expected) {
                // A mirrored physical source cannot be edited as if it belonged to the VDD.
            }
        }
        System.out.println("PASS virtual QHD mode layout, exact timing readback and CCD validation/apply guards");
    }

    private static void verifyLastTimingRemoved() throws Exception {
        try (var fixture = fixture()) {
            var modes = fixture.modes();
            byte[] virtualTiming = modes.getByteArray(0, MODE_INFO);
            byte[] remaining = modes.getByteArray(MODE_INFO, 3 * MODE_INFO);
            modes.write(0, remaining, 0, remaining.length);
            modes.write(remaining.length, virtualTiming, 0, virtualTiming.length);
            fixture.paths().setInt(12, 0);
            fixture.paths().setInt(32, 2);
            fixture.paths().setInt(PATH + 12, 1);
            fixture.paths().setInt(PATH + 32, 3);
            try (var proposal = Win32DisplayTopology.proposeMode(fixture, 1,
                    new Win32DisplayTopology.Bounds(2560, 0, 2560, 1440), MODE)) {
                check(Arrays.equals(fixture.paths().getByteArray(0, PATH), proposal.paths().getByteArray(0, PATH))
                        && proposal.modeCount() == 3 && proposal.paths().getInt(PATH + 32) == -1,
                        "dropping the last timing leaves the physical path bytes intact");
            }
        }
    }

    private static void verifyPlacement() throws Exception {
        var physical = output(0, 0, 2560, 1440, 60, 1, 2560, 1440, 1);
        var baseline = List.of(physical);
        var right = new Win32DisplayTopology.Bounds(2560, 0, 2560, 1440);
        check(Win32DisplayTopology.placeMode(baseline,
                new Win32DisplayTopology.Bounds(2560, 0, 1920, 1080), MODE).equals(right), "retain safe right-hand placement");
        check(Win32DisplayTopology.placeMode(baseline,
                new Win32DisplayTopology.Bounds(-1920, 0, 1920, 1080), MODE).equals(right), "expansion cannot overlap");
        check(Win32DisplayTopology.placeMode(baseline,
                new Win32DisplayTopology.Bounds(-3840, 0, 3840, 2160), MODE).equals(right), "shrink cannot disconnect");
        var second = output(2560, -1400, 1920, 1080, 60, 1, 1920, 1080, 1);
        check(Win32DisplayTopology.placeMode(List.of(physical, second),
                new Win32DisplayTopology.Bounds(-1920, 0, 1920, 1080), MODE)
                .equals(new Win32DisplayTopology.Bounds(4480, -1400, 2560, 1440)), "add at far right without moving other outputs");
    }

    private static void verifyReadBack() {
        check(MODE.matches(output(0, 0, 2560, 1440, 60, 1, 2560, 1440, 1)), "actual 2560x1440 at 60 Hz");
        check(MODE.matches(output(0, 0, 2560, 1440, 60000, 1001, 2560, 1440, 1)), "59.94 Hz is nominal 60 Hz");
        check(!MODE.matches(output(0, 0, 2560, 1440, 30, 1, 2560, 1440, 1)), "reject 30 Hz");
        check(!MODE.matches(output(0, 0, 2560, 1440, 60, 1, 1920, 1080, 1)), "reject scaled FHD target timing");
        check(!MODE.matches(output(0, 0, 2560, 1440, 60, 1, 2560, 1440, 2)), "reject interlaced timing");
        var scaled = output(0, 0, 2560, 1440, 60, 1, 2560, 1440, 1);
        var wrongSync = new Win32DisplayTopology.Signal(0, 0, rational(30, 1), scaled.signal().active(), 0, 0, 1);
        check(!MODE.matches(new Win32DisplayTopology.Output(scaled.targetPath(), scaled.desktop(), scaled.kind(),
                scaled.rotation(), scaled.refresh(), wrongSync, scaled.adapter())), "reject different hardware and path refresh");
    }

    private static Win32DisplayTopology.Output output(int x, int y, int width, int height, int rate, int denominator,
                                                      int signalWidth, int signalHeight, int scan) {
        var display = new NativeDisplays.Display("out" + x, "\\\\.\\DISPLAY" + x, 1L, x, y, width, height,
                96, 96, x == 0 && y == 0);
        long refresh = rational(rate, denominator);
        long active = rational(signalWidth, signalHeight);
        return new Win32DisplayTopology.Output("path" + x, display, Win32DisplayTopology.Kind.PHYSICAL, 1, refresh,
                new Win32DisplayTopology.Signal(0, 0, refresh, active, 0, 0, scan),
                new VirtualDisplayStatus.Adapter("PCI\\SCREEN", false));
    }

    private static long rational(int numerator, int denominator) {
        return ((long) denominator << 32) | numerator;
    }

    private static Win32DisplayTopology.Configuration fixture() {
        var paths = new Memory(2L * PATH);
        var modes = new Memory(4L * MODE_INFO);
        paths.clear();
        modes.clear();
        paths.setInt(12, 1);
        paths.setInt(32, 3);
        paths.setLong(48, rational(144, 1));
        paths.setInt(PATH + 12, 2);
        paths.setInt(PATH + 32, 0);
        modes.setInt(0, 2);
        modes.setInt(MODE_INFO, 1);
        modes.setInt(MODE_INFO + 16, 2560);
        modes.setInt(MODE_INFO + 20, 1440);
        modes.setInt(2L * MODE_INFO, 1);
        modes.setInt(2L * MODE_INFO + 16, 1920);
        modes.setInt(2L * MODE_INFO + 20, 1080);
        modes.setInt(3L * MODE_INFO, 2);
        modes.setLong(3L * MODE_INFO + 32, rational(144, 1));
        return new Win32DisplayTopology.Configuration(paths, 2, modes, 4);
    }

    private static void verifyProposal(Win32DisplayTopology.Configuration original,
                                       Win32DisplayTopology.Configuration proposal) {
        check(proposal.pathCount() == 2 && proposal.modeCount() == 3, "only owned target timing omitted");
        byte[] physical = original.paths().getByteArray(0, PATH);
        physical[12] = 0; // Source record moved to index 0 after the omitted timing.
        physical[32] = 2; // Target record moved to index 2.
        check(Arrays.equals(physical, proposal.paths().getByteArray(0, PATH)), "physical path fields preserved");
        check(Arrays.equals(original.modes().getByteArray(MODE_INFO, MODE_INFO),
                        proposal.modes().getByteArray(0, MODE_INFO))
                && Arrays.equals(original.modes().getByteArray(3L * MODE_INFO, MODE_INFO),
                        proposal.modes().getByteArray(2L * MODE_INFO, MODE_INFO)), "physical mode records preserved");
        check(proposal.paths().getInt(PATH + 32) == -1 && proposal.paths().getLong(PATH + 48) == rational(60, 1)
                && proposal.paths().getInt(PATH + 56) == 1, "system chooses only the VDD target timing");
        check(proposal.modes().getInt(MODE_INFO + 16) == 2560 && proposal.modes().getInt(MODE_INFO + 20) == 1440
                && proposal.modes().getInt(MODE_INFO + 28) == 2560, "owned source size and position");
        check(original.paths().getInt(PATH + 32) == 0 && original.modes().getInt(2L * MODE_INFO + 16) == 1920,
                "unmodified snapshot remains available for the pre-apply comparison");
    }

    private static void verifyApplyGuards(Win32DisplayTopology.Configuration proposal) throws Exception {
        var ordered = new ArrayList<Integer>();
        Win32DisplayTopology.commitMode((a, b, c, d, flags) -> { ordered.add(flags); return 0; },
                proposal, () -> ordered.add(1));
        check(ordered.equals(List.of(0x60, 1, 0xa0)), "validation, layout recheck, apply without persistence");
        ordered.clear();
        try {
            Win32DisplayTopology.commitMode((a, b, c, d, flags) -> { ordered.add(flags); return 1610; },
                    proposal, () -> ordered.add(1));
            throw new AssertionError("unsupported timing was accepted");
        } catch (IOException expected) {
            check(ordered.equals(List.of(0x60)), "validate failure cannot apply");
        }
        ordered.clear();
        try {
            Win32DisplayTopology.commitMode((a, b, c, d, flags) -> { ordered.add(flags); return 0; },
                    proposal, () -> { throw new IOException("topology moved"); });
            throw new AssertionError("stale topology was accepted");
        } catch (IOException expected) {
            check(ordered.equals(List.of(0x60)), "layout change cannot apply");
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
