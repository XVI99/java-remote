package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class VirtualDisplaySessionTest {
    private static final Pointer HANDLE = Pointer.createConstant(12);
    private static final String DEVICE = "SWD\\JAVAREMOTE\\PnP-decorated";
    private static final Duration TIMEOUT = Duration.ofMillis(70);
    private static final String TEST_PATH = "\\\\?\\DISPLAY#JRC-LEASE-TEST";

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--binding-holder")) {
            try (var binding = VirtualDisplayBinding.open(DEVICE, TEST_PATH)) {
                System.out.println(binding.target().selection());
                System.out.flush();
                System.in.read();
            }
            return;
        }
        testTopology();
        var tablet=Win32DisplayTopology.Mode.superScreen("tablet");
        check(tablet.width()==1920 && tablet.height()==1440 && tablet.hz()==60,"tablet mode");
        check(Win32DisplayTopology.Mode.superScreen("wide").equals(Win32DisplayTopology.Mode.QHD_60),"wide mode");
        try { Win32DisplayTopology.Mode.superScreen("custom"); throw new AssertionError("unexpected custom mode"); }
        catch(IOException expected) { }
        var timer=new WorkbenchReceiver.ScreenTimeout();
        long minute=TimeUnit.MINUTES.toNanos(1);
        timer.begin(0);
        check(!timer.expired(false,10*minute-1) && timer.expired(false,10*minute),"unused lease timeout");
        timer.begin(0);
        check(!timer.expired(true,12*minute) && !timer.expired(false,13*minute),"active capture");
        check(!timer.expired(true,14*minute) && !timer.expired(false,15*minute)
                && timer.expired(false,16*minute),"reconnect grace period");
        if (NativeDisplays.supportsPlatform()) {
            testTemporaryMode();
            testLease();
            testBinding();
            testForcedBindingExit();
        }
        System.out.println("PASS virtual display ownership, software-device lease and Windows capture event checks");
    }

    private static void testTemporaryMode() throws Exception {
        var base=java.nio.file.Files.createTempDirectory("tablet-mode-test").toRealPath();
        var dir=base.resolve("config");
        var file=dir.resolve("vdd_settings.xml");
        try (var settings=VirtualDisplayPackage.TabletSettings.create(dir)) {
            check(java.nio.file.Files.readString(file).contains("<width>1920</width><height>1440</height>"),"tablet mode advertised");
        }
        check(!java.nio.file.Files.exists(dir),"temporary settings removed");
        java.nio.file.Files.createDirectory(dir);
        java.nio.file.Files.writeString(file,"existing");
        try(var settings=VirtualDisplayPackage.TabletSettings.create(dir)) {
            check(java.nio.file.Files.readString(file).equals("existing"),"existing settings retained");
        }
        check(java.nio.file.Files.readString(file).equals("existing"),"existing settings not removed");
        java.nio.file.Files.delete(file);
        java.nio.file.Files.delete(dir);
        java.nio.file.Files.delete(base);
    }

    private static void testBinding() throws Exception {
        var binding = VirtualDisplayBinding.open(DEVICE, TEST_PATH);
        VirtualDisplayBinding.Target live;
        try (binding) {
            live = binding.target();
            check(live.isLive(), "live Windows event");
            check(live.setting().equals(SunshineManagedProfile.displayTargetSetting(live.selection())), "engine wire format");
            String other = live.selection().replace(live.instanceId(), live.instanceId() + "-OTHER");
            check(!VirtualDisplayBinding.parse(other).isLive(), "same nonce cannot authorize another instance");
        }
        check(!live.isLive(), "revoked Windows event");
    }

    private static void testForcedBindingExit() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        Process holder = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                VirtualDisplaySessionTest.class.getName(), "--binding-holder")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var report = holder.inputReader();
        try {
            String selection = CompletableFuture.supplyAsync(() -> {
                try { return report.readLine(); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }).get(5, TimeUnit.SECONDS);
            check(selection != null, "child announced its capture permission");
            var target = VirtualDisplayBinding.parse(selection);
            check(target.isLive(), "another process can verify permission while the owner lives");
            holder.destroyForcibly();
            check(holder.waitFor(5, TimeUnit.SECONDS), "synthetic owner terminated");
            long exitObserved = System.nanoTime();
            long deadline = exitObserved + TimeUnit.SECONDS.toNanos(2);
            while (target.isLive() && System.nanoTime() < deadline) Thread.sleep(10);
            check(!target.isLive(), "Windows removed the event after forced termination");
            System.out.println("PASS Windows removed virtual capture permission within "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exitObserved) + " ms of observed forced exit");
        } finally {
            if (holder.isAlive()) holder.destroyForcibly();
            report.close();
        }
    }

    private static void testLease() throws Exception {
        var good = new Fake(0, 0, HANDLE, DEVICE);
        var display = WindowsSoftwareDisplay.open(good, TIMEOUT);
        check(display.instanceId().equals(DEVICE) && good.closes == 0, "returned PnP identity and open lease");
        display.close();
        display.close();
        check(good.closes == 1, "release exactly once");

        fails(new Fake(0x80070005, 0, HANDLE, DEVICE), 0);
        fails(new Fake(0, 0x80004005, HANDLE, null), 1);
        fails(new Fake(0, 0, Pointer.createConstant(17), DEVICE), 1);
        fails(new Fake(0, 0, HANDLE, ""), 1);
        fails(new Fake(0, 0, HANDLE, "X".repeat(200)), 1);
        fails(new Fake(0, 0, null, null), 1);
        var interrupted = new Fake(0, 0, null, null);
        Thread.currentThread().interrupt();
        try {
            WindowsSoftwareDisplay.open(interrupted, TIMEOUT);
            throw new AssertionError("interrupted call should release the lease");
        } catch (InterruptedException expected) {
            check(interrupted.closes == 1, "interruption releases lease");
        }
    }

    private static void fails(Fake api, int closes) throws Exception {
        try {
            WindowsSoftwareDisplay.open(api, TIMEOUT);
            throw new AssertionError("invalid creation was accepted");
        } catch (IOException expected) {
            check(api.closes == closes, "failed creation release count");
        }
    }

    private static void testTopology() {
        var physical = output("main", 0, 144, true, 1, 60, "PCI\\GPU", false);
        var virtual = output("owned", 2560, 96, false, 2, 60, DEVICE, true);
        var first = output("owned", 0, 96, true, 2, 60, DEVICE, true);
        check(VirtualDisplaySession.addedTarget(DEVICE, List.of(), List.of(first)) == first,
                "an owned output becomes the primary desktop from a verified empty layout");
        check(VirtualDisplaySession.addedTarget(DEVICE, List.of(), List.of(virtual)) == null,
                "headless output must be primary");
        check(VirtualDisplaySession.addedTarget(DEVICE, List.of(), List.of(
                output("owned", -2560, 96, true, 2, 60, DEVICE, true))) == null,
                "headless primary must be at the origin");
        check(VirtualDisplaySession.addedTarget(DEVICE, List.of(), List.of(first, physical)) == null,
                "a newly appearing physical screen invalidates the headless baseline");
        check(VirtualDisplaySession.addedTarget(DEVICE, List.of(), List.of(
                output("foreign", 0, 96, true, 2, 60, "ROOT\\MTTVDD\\0000", true))) == null,
                "another virtual driver instance cannot become the owned headless source");
        var baseline = List.of(physical);
        check(VirtualDisplaySession.addedTarget(DEVICE.toLowerCase(java.util.Locale.ROOT), baseline,
                List.of(virtual, physical)) == virtual, "exact PnP ID, case insensitive and independent of enumeration");
        var movedHandle = output("main", 0, 144, true, 5, 60, "PCI\\GPU", false);
        check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(movedHandle, virtual)) == virtual,
                "physical layout matched by stable device identity");
        var foreign = output("other", 5120, 96, false, 3, 60, DEVICE + "-other", true);
        check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(physical, foreign)) == null,
                "another MttVDD instance is not owned");
        check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(physical, virtual, foreign)) == null,
                "multiple added outputs fail");
        check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(physical,
                output("owned", 1800, 96, false, 2, 60, DEVICE, true))) == null, "overlap fails");
        check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(physical,
                output("owned", 2560, 96, true, 2, 60, DEVICE, true))) == null, "primary virtual fails");
        for (var changed : List.of(
                output("main", 0, 96, true, 1, 60, "PCI\\GPU", false),
                output("main", -2560, 144, true, 1, 60, "PCI\\GPU", false),
                output("main", 0, 144, false, 1, 60, "PCI\\GPU", false),
                output("main", 0, 144, true, 1, 120, "PCI\\GPU", false),
                output("main", 0, 144, true, 1, 60, "PCI\\GPU-other", false))) {
            check(VirtualDisplaySession.addedTarget(DEVICE, baseline, List.of(changed, virtual)) == null,
                    "physical layout, DPI, refresh, primary and adapter are protected");
        }
    }

    private static Win32DisplayTopology.Output output(String target, int x, int dpi, boolean primary, long handle,
                                                       int hz, String instance, boolean virtual) {
        var display = new NativeDisplays.Display("screen" + handle, "\\\\.\\DISPLAY" + handle, handle,
                x, 0, 2560, 1440, dpi, dpi, primary);
        return new Win32DisplayTopology.Output(target, display,
                virtual ? Win32DisplayTopology.Kind.VIRTUAL : Win32DisplayTopology.Kind.PHYSICAL, 1,
                (1L << 32) | hz, null, new VirtualDisplayStatus.Adapter(instance, virtual));
    }

    private static void check(boolean passed, String test) {
        if (!passed) throw new AssertionError(test);
    }

    private static final class Fake implements WindowsSoftwareDisplay.Api {
        private final int createResult, callbackResult;
        private final Pointer callbackHandle;
        private final String id;
        private int closes;

        private Fake(int createResult, int callbackResult, Pointer callbackHandle, String id) {
            this.createResult = createResult;
            this.callbackResult = callbackResult;
            this.callbackHandle = callbackHandle;
            this.id = id;
        }

        @Override public int SwDeviceCreate(WString enumerator, WString parent, Pointer info, int count, Pointer properties,
                                            WindowsSoftwareDisplay.CreateCallback callback, Pointer context,
                                            PointerByReference handle) {
            check("JavaRemote".equals(enumerator.toString()) && "HTREE\\ROOT\\0".equals(parent.toString()), "namespace");
            check(info.getInt(0) == 72 && info.getInt(40) == 8, "x64 size and flags");
            check(info.getPointer(8).getWideString(0).matches("[a-f0-9-]{36}"), "unique input instance");
            var ids = info.getPointer(16);
            check("MttVDD".equals(ids.getWideString(0)) && ids.getShort(12) == 0 && ids.getShort(14) == 0, "hardware ID");
            check(info.getPointer(24) == null && info.getPointer(32) == null && info.getPointer(56) == null
                    && info.getPointer(64) == null, "no optional native parameters");
            if (createResult != 0) return createResult;
            if (callbackHandle != null) { // Exercise a callback that arrives before creation returns.
                if (id == null) {
                    callback.invoke(callbackHandle, callbackResult, null, null);
                } else {
                    try (var buffer = new Memory((id.length() + 1L) * 2)) {
                        buffer.setWideString(0, id);
                        callback.invoke(callbackHandle, callbackResult, null, buffer);
                    }
                }
            }
            handle.setValue(HANDLE);
            return 0;
        }

        @Override public void SwDeviceClose(Pointer handle) {
            check(HANDLE.equals(handle), "only release the owned handle");
            closes++;
        }
    }
}
