package localremote;

import java.util.List;

public final class VirtualDisplayPrivacyTest {
    private static final String INSTANCE = "SWD\\JAVAREMOTE\\OWN";
    private static final String PATH = "\\\\?\\DISPLAY#OWN";
    private static final VirtualDisplayBinding.Target TARGET =
            new VirtualDisplayBinding.Target("00000000000000000000000000000000", INSTANCE, PATH);

    public static void main(String[] args) throws Exception {
        var main = output("main", "DISPLAY1", "PCI\\MAIN", 0, 0, true, false, 1);
        var left = output("left", "DISPLAY2", "PCI\\LEFT", -2560, 0, false, false, 1);
        var virtual = output(PATH, "DISPLAY4", INSTANCE, 2560, 0, false, true, 1);
        var layout = List.of(virtual, main, left);
        check(Win32DisplayTopology.privacyPhysicalOutputs(layout, TARGET).equals(List.of(main, left)),
                "both physical outputs are selected and the owned VDD is excluded");
        check(Win32DisplayTopology.privacyPhysicalOutputs(List.of(main, virtual), TARGET).equals(List.of(main)),
                "single physical output with a VDD");
        rejects(List.of(main, left), "VDD unplugged");
        rejects(List.of(main, output(PATH, "DISPLAY4", "ROOT\\MTTVDD\\0000", 2560, 0, false, true, 1)),
                "different virtual instance with the same monitor path");
        rejects(List.of(main, output(PATH, "DISPLAY4", INSTANCE, 2560, 0, false, false, 1)),
                "same monitor path on a physical adapter");
        rejects(List.of(main, output(PATH, "DISPLAY4", INSTANCE, 2560, 0, false, true, 2)),
                "rotated VDD");
        rejects(List.of(main, output(PATH, "DISPLAY4", INSTANCE, 1900, 0, false, true, 1)),
                "overlapping VDD");
        rejects(List.of(main, output(PATH, "DISPLAY1", INSTANCE, 2560, 0, false, true, 1)),
                "duplicated GDI source");
        rejects(List.of(output(PATH, "DISPLAY4", INSTANCE, 0, 0, true, true, 1)),
                "no physical screen in headless mode");
        rejects(List.of(main, left, virtual, output("foreign", "DISPLAY5", "SWD\\OTHER\\1", 0, 1440, false, true, 1)),
                "another virtual display is not covered");
        rejects(List.of(main, left, virtual, output("top", "DISPLAY6", "PCI\\TOP", 0, -1440, false, false, 1)),
                "too many physical displays for the verified guard");

        String approved = Win32DisplayTopology.privacyTopologyProof(layout);
        check(approved.equals(Win32DisplayTopology.privacyTopologyProof(List.of(left, main, virtual))),
                "consent depends on devices and geometry rather than enumeration order");
        check(!approved.equals(Win32DisplayTopology.privacyTopologyProof(List.of(virtual, main,
                output("left", "DISPLAY2", "PCI\\REPLACEMENT", -2560, 0, false, false, 1)))),
                "same size replacement invalidates consent");
        check(!approved.equals(Win32DisplayTopology.privacyTopologyProof(List.of(virtual, main,
                output("left", "DISPLAY2", "PCI\\LEFT", 0, -1440, false, false, 1)))),
                "moving a physical screen invalidates consent");
        var physicalMain = withoutAdapter(main);
        var physicalLeft = withoutAdapter(left);
        var physicalProof = Win32DisplayTopology.privacyTopologyProof(List.of(physicalMain, physicalLeft));
        check(physicalProof.equals(Win32DisplayTopology.privacyTopologyProof(List.of(physicalLeft, physicalMain))),
                "physical consent is stable across enumeration reorder without adapter lookup");
        check(!physicalProof.equals(Win32DisplayTopology.privacyTopologyProof(List.of(physicalMain))),
                "disconnecting a second physical screen invalidates consent");
        check(!physicalProof.equals(Win32DisplayTopology.privacyTopologyProof(List.of(physicalMain,
                withoutAdapter(output("replacement", "DISPLAY2", "PCI\\LEFT", -2560, 0, false, false, 1))))),
                "same-size physical replacement invalidates consent");
        System.out.println("PASS physical and VDD privacy layout, ownership, overlap and consent checks");
    }

    private static Win32DisplayTopology.Output withoutAdapter(Win32DisplayTopology.Output output) {
        return new Win32DisplayTopology.Output(output.targetPath(), output.desktop(), output.kind(),
                output.rotation(), output.refresh(), output.signal(), null);
    }

    private static Win32DisplayTopology.Output output(String path, String name, String instance, int x, int y,
                                                      boolean primary, boolean virtual, int rotation) {
        var screen = new NativeDisplays.Display(name, name, Long.parseLong(name.substring(7)), x, y, 2560, 1440,
                96, 96, primary);
        return new Win32DisplayTopology.Output(path, screen,
                virtual ? Win32DisplayTopology.Kind.VIRTUAL : Win32DisplayTopology.Kind.PHYSICAL, rotation,
                (1L << 32) | 60, null, new VirtualDisplayStatus.Adapter(instance, virtual));
    }

    private static void rejects(List<Win32DisplayTopology.Output> layout, String check) throws Exception {
        try {
            Win32DisplayTopology.privacyPhysicalOutputs(layout, TARGET);
        } catch (Win32DisplayTopology.Unverified expected) {
            return;
        }
        throw new AssertionError(check);
    }

    private static void check(boolean passed, String test) {
        if (!passed) throw new AssertionError(test);
    }
}
