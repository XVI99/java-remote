package localremote;

import com.sun.jna.Pointer;

/** Simulated CCD queries with real native buffers. No calls that change display topology. */
public final class VirtualDisplayHeadlessTest {
    public static void main(String[] args) throws Exception {
        var none = new Console(0, new int[]{0, 0}, new int[][]{{0, 0, 0}, {0, 0, 0}});
        check(Win32DisplayTopology.confirmNoActiveOutputs(none) && none.queries == 2,
                "zero capacity, two successful empty enumerations");
        var overestimated = new Console(0, new int[]{2, 4}, new int[][]{{0, 0, 0}, {0, 0, 0}});
        check(Win32DisplayTopology.confirmNoActiveOutputs(overestimated), "actual path count determines emptiness");
        var attached = new Console(1, new int[]{0, 0}, new int[0][]);
        check(!Win32DisplayTopology.confirmNoActiveOutputs(attached) && attached.queries == 0,
                "existing GDI display is not an empty desktop");
        var newlyAttached = new Console(0, new int[]{2, 4}, new int[][]{{0, 0, 0}, {0, 1, 2}});
        check(!Win32DisplayTopology.confirmNoActiveOutputs(newlyAttached), "new CCD path invalidates an empty sample");
        var gdiChanged = new Console(0, new int[]{0, 0}, new int[][]{{0, 0, 0}, {0, 0, 0}}) {
            @Override public int GetSystemMetrics(int index) { return queries == 2 ? 1 : 0; }
        };
        check(!Win32DisplayTopology.confirmNoActiveOutputs(gdiChanged), "final GDI recheck detects a newly attached monitor");
        for (int error : new int[]{5, 50, 87, 122}) {
            rejects(new Console(0, new int[]{0, 0}, new int[][]{{error, 0, 0}}),
                    "a query error is not evidence of an empty desktop");
        }
        rejects(new Console(0, new int[]{2, 2}, new int[][]{{0, 0, 1}}), "inconsistent mode table");
        rejects(new Console(0, new int[]{2, 2}, new int[][]{{0, 1, 0}}), "active path with missing mode");
        System.out.println("PASS Windows headless CCD empty, topology race and nonempty or unavailable display checks");
    }

    private static void rejects(Console console, String message) throws Exception {
        try {
            Win32DisplayTopology.confirmNoActiveOutputs(console);
        } catch (Win32DisplayTopology.Unverified expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void check(boolean passed, String test) {
        if (!passed) throw new AssertionError(test);
    }

    private static class Console implements Win32DisplayTopology.Api {
        private final int activeGdi;
        private final int[] sizes;
        private final int[][] replies;
        int queries;

        Console(int activeGdi, int[] sizes, int[][] replies) {
            this.activeGdi = activeGdi;
            this.sizes = sizes;
            this.replies = replies;
        }

        @Override public int GetSystemMetrics(int index) {
            check(index == 80, "SM_CMONITORS");
            return activeGdi;
        }

        @Override public int GetDisplayConfigBufferSizes(int flags, Pointer paths, Pointer modes) {
            check(flags == 2, "active-only buffer sizing");
            paths.setInt(0, sizes[0]);
            modes.setInt(0, sizes[1]);
            return 0;
        }

        @Override public int QueryDisplayConfig(int flags, Pointer paths, Pointer pathData, Pointer modes,
                                                 Pointer modeData, Pointer topology) {
            check(flags == 2 && topology == null, "active-only CCD query");
            check(paths.getInt(0) == Math.max(1, sizes[0]) && modes.getInt(0) == Math.max(1, sizes[1])
                    && pathData != null && modeData != null, "destinations are allocated even for a zero-size report");
            int[] reply = replies[queries++];
            paths.setInt(0, reply[1]);
            modes.setInt(0, reply[2]);
            return reply[0];
        }

        @Override public int EnumDisplayMonitors(Pointer dc, Pointer clip, Win32DisplayTopology.MonitorEnum callback,
                                                 Pointer param) { throw new AssertionError("unexpected GDI enumeration"); }

        @Override public int GetMonitorInfoW(Pointer monitor, Pointer info) { throw new AssertionError("unexpected monitor"); }

        @Override public int DisplayConfigGetDeviceInfo(Pointer packet) { throw new AssertionError("unexpected active device"); }
    }
}
