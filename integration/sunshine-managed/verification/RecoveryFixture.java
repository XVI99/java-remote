package localremote;

import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Color;
import java.awt.Graphics;
import java.awt.GraphicsEnvironment;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;

/** Replaces the desktop entry point in an isolated test copy of the packaged application. */
public final class RecoveryFixture {
    private interface SwitchKeyboard extends StdCallLibrary {
        SwitchKeyboard INSTANCE=Native.load("user32",SwitchKeyboard.class);
        short GetAsyncKeyState(int virtualKey);
    }

    private static boolean switchKeyHeld(){return SwitchKeyboard.INSTANCE.GetAsyncKeyState(0x7c)<0;} // VK_F13

    static void invokePrivacyEmergencyHotkey() throws java.awt.AWTException {
        int[] keys = {java.awt.event.KeyEvent.VK_CONTROL, java.awt.event.KeyEvent.VK_ALT,
                java.awt.event.KeyEvent.VK_SHIFT, java.awt.event.KeyEvent.VK_F9};
        for (int key : keys) {
            if (SwitchKeyboard.INSTANCE.GetAsyncKeyState(key) < 0) {
                throw new AssertionError("A local emergency hotkey key is already held");
            }
        }
        var keyboard = new java.awt.Robot();
        keyboard.setAutoDelay(15);
        int pressed = 0;
        try {
            for (int key : keys) {
                keyboard.keyPress(key);
                pressed++;
            }
        } finally {
            while (pressed > 0) keyboard.keyRelease(keys[--pressed]);
        }
    }

    public static void main(String[] args) throws Exception {
        if(args.length>0&&VirtualDisplayBroker.OPTION.equals(args[0])){
            System.exit(VirtualDisplayBroker.runHelper(args));
            return;
        }
        if (args.length != 3) return;
        System.setProperty("sun.java2d.uiScale", "1.0");
        if (args[0].equals("--synthetic-virtual-lease")) {
            holdSyntheticLease(Path.of(args[1]),args[2]);
            return;
        }
        boolean resumed = SunshineRecovery.RESUME_OPTION.equals(args[0]);
        Path testRoot = resumed ? Path.of(args[1]).getParent().getParent().getParent() : Path.of(args[2]);
        try {
            if (resumed) {
                var resume = SunshineRecovery.accept(args[1], args[2]);
                if(Files.isRegularFile(testRoot.resolve("verify-live-virtual-recovery.request")))
                    confirmRecoveredVirtualSource(testRoot,resume.instance());
                if(Files.isRegularFile(testRoot.resolve("virtual-fallback.request"))){
                    var original=Json.object(Files.readString(testRoot.resolve("virtual-armed.json")));
                    if(!resume.instance().displayTarget().equals(original.get("display"))
                            ||!SunshineManagedProfile.digest(resume.instance().certificate()).equals(original.get("certificate")))
                        throw new AssertionError("Recovery selected a different physical display or pairing certificate");
                    Path committed=testRoot.resolve("physical-committed.json");
                    if(Files.notExists(committed)){
                        Files.writeString(committed,Json.stringify(Map.of("receipt",resume.instance().receiptSha())));
                        Runtime.getRuntime().halt(73); // Test a crash after receipt commit and before native start.
                    }
                    if(!resume.instance().receiptSha().equals(Json.object(Files.readString(committed)).get("receipt")))
                        throw new AssertionError("The retry did not reuse the approved physical receipt");
                }
                if (Files.isRegularFile(testRoot.resolve("missing-canvas.request"))) {
                    var prepared = Json.object(Files.readString(testRoot.resolve("missing-canvas-armed.json")));
                    var restored = resume.instance();
                    if (!restored.displayTarget().equals(prepared.get("display"))
                            || !SunshineManagedProfile.digest(restored.certificate()).equals(prepared.get("certificate"))
                            || restored.receiptSha().equals(prepared.get("syntheticReceipt"))) {
                        throw new AssertionError("Recovery did not commit the surviving physical canvas and retain pairing");
                    }
                    Path checkpoint = testRoot.resolve("missing-canvas-committed.json");
                    if (Files.notExists(checkpoint)) {
                        Files.writeString(checkpoint, Json.stringify(Map.of("receipt",restored.receiptSha())));
                        Runtime.getRuntime().halt(74);
                    }
                    if (!restored.receiptSha().equals(Json.object(Files.readString(checkpoint)).get("receipt"))) {
                        throw new AssertionError("The retry changed the already committed canvas");
                    }
                }
                run(testRoot, resume.instance(), resume, false);
            } else if (args[0].startsWith("--test-recovery") || args[0].startsWith("--test-quality")) {
                InteractiveDesktopCheck.requireUnlockedDefault();
                var build = SunshineManagedProfile.inspectBuild(Path.of(args[1]));
                Path liveVirtual=testRoot.resolve("live-virtual.request");
                if(Files.isRegularFile(liveVirtual)){
                    runWithVirtualDisplay(testRoot,build,Files.readString(liveVirtual).strip());
                    return;
                }
                boolean canvas = args[0].endsWith("-canvas");
                var binding = switch(args[0]){
                    case "--test-quality-primary" -> selectPhysical(true);
                    case "--test-quality-secondary" -> selectPhysical(false);
                    case "--test-recovery", "--test-recovery-canvas", "--test-quality", "--test-quality-canvas" -> null;
                    default -> throw new IllegalArgumentException("Invalid test mode");
                };
                var secrets = SunshineSecretStore.windows();
                var canvasOutputs = canvas ? Win32DisplayTopology.inspect() : java.util.List.<Win32DisplayTopology.Output>of();
                String selector = canvas ? SunshineManagedProfile.canvasSelection(canvasOutputs)
                        : binding != null ? binding.targetPath() : "";
                if (canvas && selector.isEmpty()) throw new AssertionError("No valid combined desktop");
                boolean versioned=Files.isRegularFile(testRoot.resolve("versioned-recovery.request"));
                if(versioned&&!args[0].equals("--test-recovery-canvas"))throw new AssertionError("Expected canvas recovery");
                String initialSource=versioned?selectPhysical(true).targetPath():selector;
                var instance = initialSource.isEmpty() ? SunshineManagedProfile.stage(build, testRoot.resolve("host"),
                        build.manifestSha256(), "127.0.0.1", 54989, secrets)
                        : SunshineManagedProfile.stageWithDisplay(build, testRoot.resolve("host"),
                                build.manifestSha256(), "127.0.0.1", 54989, secrets, initialSource);
                if(versioned)instance=SunshineManagedProfile.changeDisplay(instance,selector);
                if (binding != null) {
                    var screen = binding.desktop();
                    Files.writeString(testRoot.resolve("display.json"), Json.stringify(Map.of(
                            "width", screen.width(), "height", screen.height(), "x", screen.x(), "y", screen.y())));
                    if(Files.isRegularFile(testRoot.resolve("single-source.request")))writeSingleDisplayProbes(testRoot,screen);
                }
                if (canvas) {
                    var rectangles = canvasOutputs.stream().map(output -> output.desktop().bounds()).toList();
                    var bounds = rectangles.stream().reduce(java.awt.Rectangle::union).orElseThrow();
                    Files.writeString(testRoot.resolve("display.json"), Json.stringify(Map.of("width", bounds.width,
                            "height", bounds.height, "x", bounds.x, "y", bounds.y, "count", canvasOutputs.size())));
                    boolean fullCurtains=Files.isRegularFile(testRoot.resolve("full-curtains.request"));
                    var points = rectangles.stream().map(rect -> Map.of("x",rect.x+(fullCurtains?368:145),
                            "y",rect.y+(fullCurtains?160:100))).toList();
                    var geometry = new java.util.LinkedHashMap<String,Object>(Map.of("width",bounds.width,
                            "height",bounds.height,"x",bounds.x,"y",bounds.y,"points",points,
                            "pid",ProcessHandle.current().pid()));
                    for(int y=bounds.y+8;y<bounds.y+bounds.height-8&&!geometry.containsKey("gap");y+=32)
                        for(int x=bounds.x+8;x<bounds.x+bounds.width-8;x+=32){
                            var around=new java.awt.Rectangle(x-5,y-5,11,11);
                            if(rectangles.stream().noneMatch(rect->rect.intersects(around))){
                                geometry.put("gap",Map.of("x",x,"y",y));
                                break;
                            }
                        }
                    if(Files.isRegularFile(testRoot.resolve("canvas-pick.request"))){
                        if(canvasOutputs.size()!=2||!geometry.containsKey("gap"))
                            throw new AssertionError("Selection verification requires two physical displays and a gap");
                        var secondary=selectPhysical(false).desktop().bounds();
                        geometry.put("pick",Map.of("x",secondary.x+145,"y",secondary.y+100));
                    }
                    Files.writeString(testRoot.resolve("canvas-input.json"),Json.stringify(geometry));
                }
                run(testRoot, instance, null, args[0].startsWith("--test-quality"));
            }
        } catch (Exception | AssertionError failed) {
            var stack = new StringWriter();
            failed.printStackTrace(new PrintWriter(stack));
            Files.writeString(testRoot.resolve(resumed ? "restore-error.txt" : "fixture-error.txt"), stack.toString());
            System.exit(1);
        }
    }

    private static void holdSyntheticLease(Path root,String parent) throws Exception {
        String[] identity=parent.split(",",-1);
        var owner=new SunshineRecovery.Owner(Long.parseLong(identity[0]),Long.parseLong(identity[1]));
        String absentMonitor="\\\\?\\DISPLAY#JRC-RECOVERY#"+UUID.randomUUID();
        try(var watched=SunshineRecovery.open(owner);
            var grant=VirtualDisplayBinding.open("SWD\\JAVAREMOTE\\"+UUID.randomUUID(),absentMonitor)){
            if(watched==null||watched.exited(0))throw new IOException("Original fixture owner was not live");
            Path pending=root.resolve("virtual-lease.pending");
            Files.writeString(pending,Json.stringify(Map.of("selection",grant.target().selection())));
            Files.move(pending,root.resolve("virtual-lease.json"),StandardCopyOption.ATOMIC_MOVE);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(40);
            while(!watched.exited(100)){
                if(System.nanoTime()>=deadline||Files.exists(root.resolve("stop.request")))return;
            }
            Thread.sleep(3200); // The independent device helper can outlive the terminated controller briefly.
        }
        Files.writeString(root.resolve("virtual-retired.json"),"{}");
    }

    private static SunshineRecovery armSyntheticVirtualFallback(Path root,SunshineBackend backend,
                                                               SunshineManagedProfile.Instance original)throws Exception{
        var devices=backend.devices().get(8,TimeUnit.SECONDS).clients();
        if(devices.size()!=1||!devices.get(0).enabled())throw new AssertionError("The original pairing must be established");
        if(backend.stop().get(12,TimeUnit.SECONDS).managedProcessAlive())throw new IOException("Original stream did not stop");
        var app=SunshineRecovery.AppImage.locate();
        var owner=SunshineRecovery.currentOwner();
        Process helper=new ProcessBuilder(app.javaw().resolveSibling("java.exe").toString(),"-cp",
                System.getProperty("java.class.path"),RecoveryFixture.class.getName(),"--synthetic-virtual-lease",
                root.toString(),owner.pid()+","+owner.started()).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        boolean armed=false;
        try{
            var leaseFile=root.resolve("virtual-lease.json");
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
            while(Files.notExists(leaseFile)&&helper.isAlive()&&System.nanoTime()<deadline)Thread.sleep(80);
            if(Files.notExists(leaseFile))throw new IOException("Synthetic display helper did not publish its capture lease");
            String target=(String)Json.object(Files.readString(leaseFile)).get("selection");
            // The disposable receipt exercises recovery without starting a driver or capturing a synthetic source.
            var virtual=saveSyntheticVirtualSelection(original,target);
            try{
                SunshineManagedProfile.verifyRetiredVirtualDisplay(virtual);
                throw new AssertionError("The physical source was restored while virtual capture was still authorized");
            }catch(IOException expected){
                if(!expected.getMessage().contains("等待超级屏"))throw expected;
            }
            var recovery=SunshineRecovery.arm(virtual);
            try{
                Files.writeString(root.resolve("virtual-armed.json"),Json.stringify(Map.of(
                        "display",original.displayTarget(),"certificate",SunshineManagedProfile.digest(original.certificate()))));
                armed=true;
                return recovery;
            }finally{
                if(!armed)recovery.disarm();
            }
        }finally{
            if(!armed&&helper.isAlive())helper.destroyForcibly();
        }
    }

    private static SunshineManagedProfile.Instance saveSyntheticVirtualSelection(SunshineManagedProfile.Instance original,
                                                                                 String selection)throws Exception{
        String revision=UUID.randomUUID().toString();
        Path receipt=original.root().resolve("jrc-instance.json");
        var values=Json.object(Files.readString(receipt));
        Path config=original.root().resolve("config/jrc-source-"+revision+".conf");
        String old=Files.readString(original.config());
        int setting=old.indexOf("\noutput_name = ");
        if(setting<0)throw new AssertionError("Expected the original pinned physical display in the configuration");
        Files.writeString(config,old.substring(0,setting+1)+"output_name = "
                +SunshineManagedProfile.displayTargetSetting(selection)+"\n# JavaRemote display revision "+revision+"\n");
        values.put("displayTarget",selection);
        values.put("physicalFallback",original.displayTarget());
        values.put("displayRevision",revision);
        values.put("configSha256",SunshineManagedProfile.digest(config));
        Files.writeString(receipt,Json.stringify(values));
        return SunshineManagedProfile.load(original.root());
    }

    private static void prepareMissingCanvas(Path root,SunshineBackend backend,SunshineManagedProfile.Instance original,
                                             SunshineRecovery recovery)throws Exception {
        var outputs = Win32DisplayTopology.inspect();
        var liveCanvas = SunshineManagedProfile.canvasSelection(outputs);
        if (!original.combinedDisplays() || !original.displayTarget().equals(liveCanvas) || outputs.size() >= 8
                || recovery == null || !recovery.supportsPhysicalSwitch()
                || !backend.status().managedProcessAlive() || backend.devices().get(8,TimeUnit.SECONDS).clients().size() != 1) {
            throw new AssertionError("The fixture requires an armed combined physical display");
        }
        var paths = new java.util.ArrayList<>(outputs.stream().map(Win32DisplayTopology.Output::targetPath).toList());
        paths.add("\\\\?\\DISPLAY#JRC-RECOVERY#" + UUID.randomUUID());
        paths.sort(String::compareTo);
        var selected = "canvas|" + String.join("|",paths);
        var planned = SunshineManagedProfile.planPhysicalDisplayChange(original, selected);
        String previousConfig = Files.readString(original.config());
        int setting = previousConfig.indexOf("\noutput_name = ");
        if (setting < 0) throw new AssertionError("Missing the original physical display configuration");
        Path config = original.root().resolve("config/jrc-source-" + planned.revision() + ".conf");
        Files.writeString(config, previousConfig.substring(0,setting+1) + "output_name = "
                + SunshineManagedProfile.displayTargetSetting(selected) + "\n# JavaRemote display revision " + planned.revision() + "\n");
        Path receipt = original.root().resolve("jrc-instance.json");
        var values = Json.object(Files.readString(receipt));
        values.put("displayTarget", selected);
        values.put("displayRevision", planned.revision());
        values.put("configSha256", SunshineManagedProfile.digest(config));
        var pendingReceipt = original.root().resolve("synthetic-canvas.pending");
        Files.writeString(pendingReceipt, Json.stringify(values));
        if (!planned.receipt().equals(SunshineManagedProfile.digest(pendingReceipt))) {
            throw new AssertionError("Synthetic physical receipt differs from the planned one");
        }
        recovery.stagePhysicalSwitch(original, planned);
        // Model an interrupted capture and let Windows release the running engine's receipt handle.
        var approval = new SunshineBackend.Approval(original.id(), original.executable().sha256(), true);
        if (backend.forceStop(approval).get(10, TimeUnit.SECONDS).managedProcessAlive()) {
            throw new IOException("The original engine did not release the synthetic receipt");
        }
        Files.move(pendingReceipt, receipt, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Path pending = root.resolve("missing-canvas-armed.pending");
        Files.writeString(pending, Json.stringify(Map.of("display", liveCanvas, "syntheticReceipt", planned.receipt(),
                "certificate", SunshineManagedProfile.digest(original.certificate()))));
        Files.move(pending, root.resolve("missing-canvas-armed.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static Win32DisplayTopology.Output selectPhysical(boolean primary) throws Exception {
        return Win32DisplayTopology.inspect().stream()
                .filter(output -> output.kind() == Win32DisplayTopology.Kind.PHYSICAL && output.rotation() == 1
                        && output.desktop().primary() == primary)
                .findFirst().orElseThrow(() -> new AssertionError("Requested physical output is unavailable"));
    }

    private static void runWithVirtualDisplay(Path root,SunshineManagedProfile.Build build,String mode)throws Exception{
        boolean headless=mode.equals("Headless");
        if(!headless&&!mode.equals("Extended"))throw new IOException("Unknown virtual display test mode");
        if(!build.supportsVirtualDisplay())throw new IOException("The reviewed engine lacks virtual display binding");
        var driver=VirtualDisplayPackage.detect();
        if(driver!=VirtualDisplayPackage.State.REVIEWED)throw new IOException(driver.label);
        var baseline=Win32DisplayTopology.inspectForVirtualDisplay();
        if(headless!=baseline.isEmpty())throw new IOException("The physical display baseline does not match the requested mode");
        if(baseline.stream().anyMatch(output->output.kind()!=Win32DisplayTopology.Kind.PHYSICAL||output.adapter()==null))
            throw new IOException("The original physical layout could not be identified");
        String physical=baseline.isEmpty()?"":baseline.size()==1?baseline.get(0).targetPath()
                :SunshineManagedProfile.canvasSelection(baseline);
        if(!headless&&physical.isEmpty())throw new IOException("The original physical source cannot be pinned");
        var secrets=SunshineSecretStore.windows();
        var original=headless?SunshineManagedProfile.stage(build,root.resolve("host"),build.manifestSha256(),"127.0.0.1",54989,secrets)
                :SunshineManagedProfile.stageWithDisplay(build,root.resolve("host"),build.manifestSha256(),"127.0.0.1",54989,secrets,physical);
        SunshineManagedProfile.Instance virtual;
        try(var broker=VirtualDisplayBroker.open()){
            var target=broker.target();
            virtual=SunshineManagedProfile.changeDisplay(original,target.selection());
            var output=VirtualDisplaySession.addedTarget(target.instanceId(),baseline,Win32DisplayTopology.inspectForVirtualDisplay());
            if(output==null||!output.targetPath().equals(target.monitorPath())||!Win32DisplayTopology.Mode.QHD_60.matches(output))
                throw new AssertionError("Windows did not confirm the owned virtual output at 2560 x 1440, 60 Hz");
            var screen=output.desktop();
            Files.writeString(root.resolve("virtual.json"),Json.stringify(Map.of(
                    "width",screen.width(),"height",screen.height(),"primary",screen.primary(),
                    "refreshNumerator",Integer.toUnsignedLong((int)output.refresh()),"refreshDenominator",output.refresh()>>>32,
                    "physical",physical,"baseline",Win32DisplayTopology.privacyTopologyProof(baseline),
                    "certificate",SunshineManagedProfile.digest(virtual.certificate()))));
            writeSingleDisplayProbes(root,screen);
            run(root,virtual,null,true);
        }
        VirtualDisplaySession.verifyRemoval(baseline);
        var restored=SunshineManagedProfile.changeDisplay(virtual,physical);
        confirmRecoveredVirtualSource(root,restored);
    }

    private static void writeSingleDisplayProbes(Path root,NativeDisplays.Display screen)throws IOException{
        var geometry=new java.util.LinkedHashMap<String,Object>(Map.of("width",screen.width(),"height",screen.height(),
                "x",screen.x(),"y",screen.y(),"singleSource",true,"pid",ProcessHandle.current().pid()));
        geometry.put("points",java.util.List.of(Map.of("x",screen.x()+145,"y",screen.y()+100)));
        Files.writeString(root.resolve("single-input.json"),Json.stringify(geometry));
        geometry.put("points",java.util.List.of(Map.of("x",screen.x()+368,"y",screen.y()+160)));
        Files.writeString(root.resolve("single-marker.json"),Json.stringify(geometry));
    }

    private static void confirmRecoveredVirtualSource(Path root,SunshineManagedProfile.Instance restored)throws Exception{
        var proof=Json.object(Files.readString(root.resolve("virtual.json")));
        var outputs=Win32DisplayTopology.inspectForVirtualDisplay();
        if(restored.virtualDisplay()||!restored.displayTarget().equals(proof.get("physical"))
                ||!SunshineManagedProfile.digest(restored.certificate()).equals(proof.get("certificate"))
                ||!Win32DisplayTopology.privacyTopologyProof(outputs).equals(proof.get("baseline"))
                ||VirtualDisplayStatus.detect()!=VirtualDisplayStatus.State.MISSING){
            throw new AssertionError("Virtual display cleanup did not preserve the original physical outputs and pairing");
        }
        Files.writeString(root.resolve("live-virtual-retired.json"),"{}");
    }

    private static void run(Path root, SunshineManagedProfile.Instance instance, SunshineRecovery.Resume resume,
                            boolean qualityOnly) throws Exception {
        var approval = new SunshineBackend.Approval(instance.id(), instance.executable().sha256(), true);
        var motionTargets = new java.util.ArrayList<MotionTarget>();
        boolean fullCurtains = Files.isRegularFile(root.resolve("full-curtains.request"));
        boolean testSingleSource=resume==null&&Files.isRegularFile(root.resolve("single-source.request"));
        boolean testPrivacy = testSingleSource||instance.combinedDisplays()
                && (fullCurtains||Files.isRegularFile(root.resolve("privacy-sample.request")));
        boolean testCaptureLease = Files.isRegularFile(root.resolve("capture-lease.request"));
        boolean testDisplaySwitch = Files.isRegularFile(root.resolve("display-switch.request"));
        boolean testArmedSwitch = Files.isRegularFile(root.resolve("armed-display-switch.request"));
        boolean testCanvasPick = Files.isRegularFile(root.resolve("canvas-pick.request"));
        boolean testCanvasPickBaseline = Files.isRegularFile(root.resolve("canvas-pick-baseline.request"));
        Path switchCrash = root.resolve("switch-crash.request");
        var crashAt = resume == null && Files.isRegularFile(switchCrash)
                ? SunshineDisplaySwitch.Checkpoint.valueOf(Files.readString(switchCrash).strip()) : null;
        boolean measureMotion = testCanvasPick || testCanvasPickBaseline;
        boolean testVirtualFallback = Files.isRegularFile(root.resolve("virtual-fallback.request"));
        boolean verifyLiveVirtualRecovery=Files.isRegularFile(root.resolve("verify-live-virtual-recovery.request"));
        boolean testManagedPrivacy=Files.isRegularFile(root.resolve("managed-privacy.request"));
        var capabilityProbes = new AtomicInteger();
        SunshineBackend.Launcher launcher = (selected, command) -> {
            if (command.get(1).equals("--jrc-capabilities")) capabilityProbes.incrementAndGet();
            return SunshineOwnedProcess.launch(selected, command);
        };
        try (var privacySample = new CanvasPrivacyFixture();
             var backend = new SunshineBackend(launcher, new SunshineAdminClient(SunshineSecretStore.windows()));
             var managedPrivacy = new ManagedPrivacyFixture(backend,testManagedPrivacy,fullCurtains)) {
            SunshineRecovery recovery = null;
            try {
                SunshineBackend.Snapshot ready;
                if (resume == null) {
                    backend.configure(instance);
                    if (!backend.verifyIntegration(approval).get(14, TimeUnit.SECONDS).integrationVerified()) {
                        throw new AssertionError("Fixture engine didn't verify");
                    }
                    if (qualityOnly) {
                        var outputs = selectedOutputs(instance,testSingleSource);
                        SwingUtilities.invokeAndWait(() -> {
                            if (testPrivacy) {
                                privacySample.start(outputs,fullCurtains||testSingleSource);
                                if(testSingleSource&&!testManagedPrivacy)
                                    motionTargets.add(showMotionTarget(outputs.get(0).desktop(),root.resolve("canvas-clicks.log")));
                            } else if(instance.combinedDisplays()||testDisplaySwitch||testCanvasPickBaseline){
                                var drag=Files.isRegularFile(root.resolve("canvas-drag.request"))
                                        ?new CanvasDragTrace(root.resolve("canvas-drag.json"),outputs):null;
                                int button=testCanvasPick?java.awt.event.MouseEvent.BUTTON1:java.awt.event.MouseEvent.BUTTON2;
                                for(var output:outputs)motionTargets.add(showMotionTarget(output.desktop(),root.resolve("canvas-clicks.log"),drag,button));
                            }else{
                                var expected=outputs.stream().filter(output->output.targetPath().equals(instance.displayTarget()))
                                        .map(Win32DisplayTopology.Output::desktop).findFirst().orElse(null);
                                motionTargets.add(showMotionTarget(expected,null));
                            }
                        });
                    }
                    if((!qualityOnly&&!testVirtualFallback)||verifyLiveVirtualRecovery||testArmedSwitch) {
                        recovery = SunshineRecovery.arm(instance);
                    }
                    if (!backend.start(approval).get(14, TimeUnit.SECONDS).managedProcessAlive()) {
                        throw new AssertionError("Unable to start the original instance");
                    }
                    ready = recovery==null ? awaitQualityManagement(backend) : SunshineRecovery.awaitManagement(backend, recovery);
                } else {
                    recovery = resume.recovery();
                    ready = SunshineRecovery.restore(backend, resume);
                }
                if (resume == null && instance.combinedDisplays()) {
                    var screen = Win32DisplayTopology.inspect().stream()
                            .filter(output -> SunshineManagedProfile.containsCanvasDisplay(instance.displayTarget(), output.targetPath()))
                            .findFirst().orElseThrow();
                    var staleLoss = new SunshineDisplaySwitch.CanvasLoss(instance, ready.ownedPid(), screen.targetPath());
                    if (!ready.managementReady() || SunshineDisplaySwitch.observeCanvasLoss(instance, ready.ownedPid()) != null
                            || SunshineDisplaySwitch.recoverCanvas(backend, null, staleLoss, recovery) != null
                            || backend.profile() != instance || backend.status().ownedPid() != ready.ownedPid()) {
                        throw new AssertionError("A stale loss indication must retain the live combined capture source");
                    }
                    System.out.println("PASS unchanged physical topology rejects a stale canvas-loss indication");
                }
                if (testCaptureLease) {
                    if (!instance.supportsPhysicalCaptureLease()) throw new AssertionError("Missing trusted physical capture capability");
                    var admin = new SunshineAdminClient(SunshineSecretStore.windows());
                    if (admin.physicalCapture(instance) != null) throw new AssertionError("Capture lease available before streaming");
                }
                String readyName = resume == null ? "initial.json" : "recovered.json";
                Files.writeString(root.resolve(readyName), Json.stringify(Map.of(
                        "javaPid", ProcessHandle.current().pid(), "sunshinePid", ready.ownedPid(), "instance", instance.id())));
                Path pairingCode = root.resolve("JavaRemote-workbench-qa-client/pair.pin");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
                int nextDisplay=1;
                boolean motionStarted = false;
                boolean motionEnded = false;
                while (System.nanoTime() < deadline && !Files.exists(root.resolve("stop.request"))) {
                    if (measureMotion && !motionStarted && Files.isRegularFile(root.resolve("motion-start.request"))) {
                        writeMotionSnapshot(root.resolve("motion-start.json"), motionTargets);
                        motionStarted = true;
                    }
                    if (motionStarted && !motionEnded && Files.isRegularFile(root.resolve("motion-end.request"))) {
                        writeMotionSnapshot(root.resolve("motion-end.json"), motionTargets);
                        motionEnded = true;
                    }
                    if (testPrivacy) privacySample.advance(root);
                    if (testCaptureLease) verifyCaptureLease(root, instance, backend);
                    managedPrivacy.advance(root);
                    if(testDisplaySwitch&&nextDisplay<=2&&Files.isRegularFile(root.resolve("switch-"+nextDisplay+".request"))){
                        verifyDisplaySwitch(root,backend,nextDisplay++,null,capabilityProbes,
                                testArmedSwitch?recovery:null,null,managedPrivacy);
                    }
                    if(testCanvasPick&&nextDisplay==1){
                        backend.probePhysicalCapture().get(2,TimeUnit.SECONDS);
                        var pick=backend.canvasPick();
                        if(pick!=null){
                            verifyDisplaySwitch(root,backend,nextDisplay++,pick,capabilityProbes,
                                    crashAt==null?null:recovery,crashAt,managedPrivacy);
                        }
                    }
                    if (resume == null && Files.exists(pairingCode)) approveTestClient(pairingCode, backend);
                    if(resume==null&&testVirtualFallback&&recovery==null&&Files.isRegularFile(root.resolve("arm-virtual.request"))){
                        recovery=armSyntheticVirtualFallback(root,backend,instance);
                    }
                    if (resume == null && Files.isRegularFile(root.resolve("arm-missing-canvas.request"))
                            && Files.notExists(root.resolve("missing-canvas-armed.json"))) {
                        prepareMissingCanvas(root, backend, instance, recovery);
                    }
                    if (resume != null && Files.exists(root.resolve("revoke.request")) && !Files.exists(root.resolve("revoked.json"))) {
                        revokeTestClient(root, backend);
                    }
                    Thread.sleep(180);
                }
            } finally {
                if (recovery != null && (resume == null || Files.exists(root.resolve("stop.request")))) {
                    recovery.disarm();
                }
                if (backend.status().managedProcessAlive() && backend.stop().get(12, TimeUnit.SECONDS).managedProcessAlive()) {
                    backend.forceStop(approval).get(5, TimeUnit.SECONDS);
                }
            }
        } finally {
            if (!motionTargets.isEmpty()) {
                SwingUtilities.invokeAndWait(() -> motionTargets.forEach(target -> target.window().dispose()));
            }
        }
        Files.writeString(root.resolve("stopped.json"), "{}");
    }

    private static java.util.List<Win32DisplayTopology.Output> selectedOutputs(SunshineManagedProfile.Instance instance,
                                                                             boolean singleSource)throws IOException{
        if(instance.displayTarget().isEmpty())return java.util.List.of();
        var outputs=instance.virtualDisplay()?Win32DisplayTopology.inspectWithAdapters():Win32DisplayTopology.inspect();
        if(!singleSource)return outputs;
        String target=instance.virtualDisplay()?VirtualDisplayBinding.parse(instance.displayTarget()).monitorPath():instance.displayTarget();
        var selected=outputs.stream().filter(output->output.targetPath().equals(target)).toList();
        if(selected.size()!=1)throw new IOException("Could not place verification markers on the single selected output");
        return selected;
    }

    private static void verifyDisplaySwitch(Path root,SunshineBackend backend,int step,SunshineBackend.CanvasPick pick,
                                            AtomicInteger capabilityProbes, SunshineRecovery recovery,
                                            SunshineDisplaySwitch.Checkpoint crashAt,ManagedPrivacyFixture managedPrivacy)throws Exception{
        var previous=backend.profile();
        var before=backend.status();
        var privacy=managedPrivacy.controller();
        var oldGuard=privacy==null?null:managedPrivacy.activeGuard();
        var approved=backend.devices().get(8,TimeUnit.SECONDS).clients();
        if(approved.size()!=1||!approved.get(0).enabled())throw new AssertionError("Expected one original active pairing");
        String certificate=SunshineManagedProfile.digest(previous.certificate());
        var outputs=Win32DisplayTopology.inspect();
        var target=step==1?selectPhysical(false):null;
        String selection=target==null?SunshineManagedProfile.canvasSelection(outputs):target.targetPath();
        if(selection.isEmpty()||previous.displayTarget().equals(selection))throw new AssertionError("Missing distinct display for switch");

        if(pick!=null&&!pick.target().equals(selection)){
            throw new AssertionError("Picking nominated the wrong physical display or accepted the gap");
        }
        long nominations=pick==null?0:Files.readString(root.resolve("host/config/sunshine.log"),
                java.nio.charset.StandardCharsets.ISO_8859_1).lines()
                .filter(line->line.contains("JavaRemote received a selection on a live physical canvas")).count();
        if(pick!=null&&nominations!=1)throw new AssertionError("Expected exactly one native nomination before restart");
        if(step==1&&pick==null){
            try{
                SunshineManagedProfile.changeDisplay(previous,selection);
                throw new AssertionError("An active process did not lock its source configuration");
            }catch(java.io.IOException expected){ }
            try{
                SunshineDisplaySwitch.apply(backend,null,previous,"\\\\?\\DISPLAY#JRC-MISSING-SWITCH",null);
                throw new AssertionError("An absent display was accepted as a switch target");
            }catch(java.io.IOException expected){ }
            if(!backend.status().managedProcessAlive()||backend.status().ownedPid()!=before.ownedPid()
                    ||!SunshineManagedProfile.load(previous.root()).receiptSha().equals(previous.receiptSha())){
                throw new AssertionError("A refused switch changed the original process or receipt");
            }
            if(Files.isRegularFile(root.resolve("display-switch-key.request"))&&!switchKeyHeld()){
                throw new AssertionError("The original stream was not holding the verification key");
            }
        }

        SunshineDisplaySwitch.Observer observer = checkpoint -> {
            if (checkpoint == SunshineDisplaySwitch.Checkpoint.PRIVACY_RELEASED && oldGuard != null) {
                var state = privacy.view();
                if (oldGuard.isAlive() || state.canRevoke() || state.phase().mayHaveCover()
                        || backend.status().ownedPid() != before.ownedPid()) {
                    throw new AssertionError("The privacy guard must exit before stopping the original display source");
                }
                Files.writeString(root.resolve("privacy-released-"+step+".json"),Json.stringify(Map.of("pid",oldGuard.pid())));
            }
            if (checkpoint != crashAt) return;
            var current = backend.profile();
            if (backend.status().managedProcessAlive() || recovery == null || !recovery.active()
                    || !recovery.supportsPhysicalSwitch() || target == null) {
                throw new AssertionError("Expected a stopped owned engine and the active original recovery guard");
            }
            if (checkpoint == SunshineDisplaySwitch.Checkpoint.OLD_SOURCE_STOPPED
                    ? current != previous : !current.displayTarget().equals(selection)) {
                throw new AssertionError("The test pause does not match the selected commit boundary");
            }
            var area = target.desktop().bounds();
            Files.writeString(root.resolve("display-switch-paused.json"), Json.stringify(Map.of(
                    "checkpoint", checkpoint.name(), "receipt", current.receiptSha(), "originalReceipt", previous.receiptSha(),
                    "canvas", current.combinedDisplays(), "width", area.width, "height", area.height, "x", area.x, "y", area.y)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (System.nanoTime() < deadline && !Files.exists(root.resolve("stop.request"))) Thread.sleep(120);
            throw new IOException("The verification did not terminate JavaRemote at the selected display switch boundary");
        };
        var switched=pick==null?SunshineDisplaySwitch.apply(backend,privacy,previous,selection,recovery,observer):
                SunshineDisplaySwitch.applyPick(backend,privacy,pick,recovery,observer);
        if(switched==null)throw new AssertionError("The nominated viewer or capture was no longer current");
        if(recovery!=null&&(switched.recovery()!=recovery||!recovery.active())){
            throw new AssertionError("The physical switch did not retain the original recovery guard");
        }
        boolean checkedKey=step==1&&Files.isRegularFile(root.resolve("display-switch-key.request"));
        if(checkedKey&&switchKeyHeld())throw new AssertionError("A held keyboard input survived replacement of the old host");
        var now=awaitQualityManagement(backend);
        var replacement=switched.instance();
        if(!switched.restarted()||!previous.id().equals(replacement.id())||now.ownedPid()==before.ownedPid()
                ||replacement.configSha().equals(previous.configSha())||!replacement.displayTarget().equals(selection)){
            throw new AssertionError("The owned instance did not restart with its new source");
        }
        try{
            previous.revalidate();
            throw new AssertionError("The old receipt still validates after the switch");
        }catch(java.io.IOException expected){ }
        if(!certificate.equals(SunshineManagedProfile.digest(replacement.certificate()))
                ||!approved.equals(backend.devices().get(8,TimeUnit.SECONDS).clients())){
            throw new AssertionError("The switch changed the existing paired identity");
        }

        var area=target!=null?target.desktop().bounds():outputs.stream().map(output->output.desktop().bounds())
                .reduce(java.awt.Rectangle::union).orElseThrow();
        Files.writeString(root.resolve("switched-"+step+".json"),Json.stringify(Map.of("instance",replacement.id(),
                "pid",now.ownedPid(),"width",area.width,"height",area.height,"x",area.x,"y",area.y,
                "count",outputs.size(),"oldInputReleased",checkedKey,"canvasNominations",nominations,
                "capabilityProbes",capabilityProbes.get())));
    }

    private static void verifyCaptureLease(Path root, SunshineManagedProfile.Instance instance, SunshineBackend backend) throws Exception {
        Path live = root.resolve("capture-live.json");
        Path idle = root.resolve("capture-idle.json");
        if (Files.isRegularFile(root.resolve("capture-live.request")) && !Files.exists(live)) {
            var proof = backend.probePhysicalCapture().get(2500, TimeUnit.MILLISECONDS);
            if (proof != null) Files.writeString(live, Json.stringify(Map.of("pid", proof.owner(), "session", proof.session(), "epoch", proof.epoch())));
        }
        if (Files.isRegularFile(root.resolve("capture-idle.request")) && Files.exists(live) && !Files.exists(idle)) {
            var admin = new SunshineAdminClient(SunshineSecretStore.windows());
            if (admin.physicalCapture(instance) == null && backend.status().managedProcessAlive()) {
                Files.writeString(idle, "{}");
            }
        }
    }

    private static SunshineBackend.Snapshot awaitQualityManagement(SunshineBackend backend) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(13);
        while (System.nanoTime() < deadline && backend.status().managedProcessAlive()) {
            var status = backend.probeManagement().get(5, TimeUnit.SECONDS);
            if (status.managementReady()) return status;
            Thread.sleep(200);
        }
        throw new AssertionError("The disposable quality host did not become ready");
    }

    private record MotionTarget(JWindow window, String displayId, AtomicLong changedPaints) {}

    private static void writeMotionSnapshot(Path report, java.util.List<MotionTarget> targets) throws IOException {
        var counts = new java.util.LinkedHashMap<String, Long>();
        long timeNs = System.nanoTime();
        for (var target : targets) counts.put(target.displayId(), target.changedPaints().get());
        Files.writeString(report, Json.stringify(Map.of("timeNs", timeNs, "changedPaints", counts)));
    }

    private static MotionTarget showMotionTarget(NativeDisplays.Display expected, Path clickLog) {
        return showMotionTarget(expected,clickLog,null,java.awt.event.MouseEvent.BUTTON2);
    }

    private static MotionTarget showMotionTarget(NativeDisplays.Display expected,Path clickLog,CanvasDragTrace drag,int recordedButton) {
        var screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration();
        if (expected != null) {
            screen = java.util.Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                    .map(device -> device.getDefaultConfiguration())
                    .filter(configuration -> configuration.getBounds().equals(expected.bounds()))
                    .findFirst().orElseThrow(() -> new AssertionError("AWT motion window does not match physical output"));
        }
        var bounds = screen.getBounds();
        var target = new JWindow(screen);
        target.setBounds(bounds.x + 32, bounds.y + 80, 230, 54);
        target.setFocusableWindowState(false);
        target.setAlwaysOnTop(true);
        var changedPaints = new AtomicLong();
        var panel = new JPanel() {
            private int lastOffset = -1;

            @Override protected void paintComponent(Graphics graphics) {
                graphics.setColor(new Color(30, 41, 64));
                graphics.fillRect(0, 0, getWidth(), getHeight());
                graphics.setColor(Color.WHITE);
                graphics.drawString("JavaRemote 画质测试", 12, 20);
                int offset = (int) (System.nanoTime() / 4_000_000 % (getWidth() - 32));
                graphics.fillRect(12 + offset, 30, 16, 12);
                if (offset != lastOffset) {
                    changedPaints.incrementAndGet();
                    lastOffset = offset;
                }
            }
        };
        if(clickLog!=null)panel.addMouseListener(new java.awt.event.MouseAdapter(){
            @Override public void mousePressed(java.awt.event.MouseEvent event){record(event,"down");}
            @Override public void mouseReleased(java.awt.event.MouseEvent event){record(event,"up");}
            private void record(java.awt.event.MouseEvent event,String action){
                if(event.getButton()!=recordedButton)return;
                try{
                    Files.writeString(clickLog,expected.id()+" "+action+System.lineSeparator(),
                            java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
                }catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
            }
        });
        if(drag!=null){
            panel.addMouseListener(drag);
            panel.addMouseMotionListener(drag);
        }
        target.add(panel);
        var animation = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "quality-fixture-stimulus");
            thread.setDaemon(true);
            return thread;
        });
        var paintPending = new AtomicBoolean();
        target.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent event) { animation.shutdownNow(); }
        });
        target.setVisible(true);
        // Keep absolute update deadlines and allow only one outstanding paint on the event thread.
        animation.scheduleAtFixedRate(() -> {
            if (paintPending.getAndSet(true)) return;
            SwingUtilities.invokeLater(() -> {
                try {
                    if (target.isShowing()) panel.paintImmediately(0, 0, panel.getWidth(), panel.getHeight());
                } finally {
                    paintPending.set(false);
                }
            });
        }, 0, 8, TimeUnit.MILLISECONDS);
        return new MotionTarget(target, expected == null ? screen.getDevice().getIDstring() : expected.id(), changedPaints);
    }

    private static final class CanvasDragTrace extends MouseAdapter {
        private final Path report;
        private final java.util.List<Win32DisplayTopology.Output> outputs;
        private String pressedOn;
        private String draggedOn;
        private int completedDrags;

        CanvasDragTrace(Path report,java.util.List<Win32DisplayTopology.Output> outputs){
            this.report=report;
            this.outputs=outputs;
        }

        @Override public void mousePressed(MouseEvent event) {
            if(event.getButton()!=MouseEvent.BUTTON1)return;
            pressedOn=displayAt(event);
            draggedOn="";
        }

        @Override public void mouseDragged(MouseEvent event) {
            if(pressedOn==null||(event.getModifiersEx()&MouseEvent.BUTTON1_DOWN_MASK)==0)return;
            String display=displayAt(event);
            if(!display.isEmpty()&&!display.equals(pressedOn))draggedOn=display;
        }

        @Override public void mouseReleased(MouseEvent event) {
            if(event.getButton()!=MouseEvent.BUTTON1||pressedOn==null)return;
            try{
                int sequence = ++completedDrags;
                Path record = sequence == 1 ? report : report.resolveSibling("canvas-drag-" + sequence + ".json");
                Files.writeString(record,Json.stringify(Map.of(
                        "pressedOn",pressedOn,"draggedOn",draggedOn,"releasedOn",displayAt(event))));
            }catch(IOException failure){
                throw new java.io.UncheckedIOException(failure);
            }finally{
                pressedOn=null;
            }
        }

        private String displayAt(MouseEvent event) {
            return outputs.stream().map(Win32DisplayTopology.Output::desktop)
                    .filter(screen->screen.bounds().contains(event.getXOnScreen(),event.getYOnScreen()))
                    .map(NativeDisplays.Display::id).findFirst().orElse("");
        }
    }

    private static void approveTestClient(Path code, SunshineBackend backend) throws Exception {
        var devices = backend.devices().get(8, TimeUnit.SECONDS);
        if (devices.pending().isEmpty()) return;
        if (devices.pending().size() != 1 || !devices.pending().get(0).address().equals("127.0.0.1") ||
                !devices.clients().isEmpty()) {
            throw new AssertionError("Expected one loopback request against an empty test host");
        }
        char[] pin = Files.readString(code).toCharArray();
        Files.delete(code);
        try {
            var approved = backend.approvePairing(devices.pending().get(0).id(), pin, "JavaRemote loopback test")
                    .get(16, TimeUnit.SECONDS);
            if (!approved.enabled()) throw new AssertionError("Could not confirm the test client certificate");
            Files.writeString(code.getParent().resolve("paired.json"), "{}");
        } finally {
            java.util.Arrays.fill(pin, '\0');
        }
    }

    private static void revokeTestClient(Path root, SunshineBackend backend) throws Exception {
        var devices = backend.devices().get(8, TimeUnit.SECONDS);
        if (devices.clients().size() != 1 || !devices.clients().get(0).name().equals("JavaRemote loopback test")) {
            throw new AssertionError("Refusing to revoke any device other than the disposable enrolled test client");
        }
        backend.revoke(devices.clients().get(0).id()).get(12, TimeUnit.SECONDS);
        if (!backend.devices().get(8, TimeUnit.SECONDS).clients().isEmpty()) {
            throw new AssertionError("The disposed test client is still enrolled");
        }
        Files.writeString(root.resolve("revoked.json"), "{}");
    }
}
