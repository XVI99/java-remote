package localremote;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

/** Build-manifest trust, isolated staging and tamper detection on synthetic bytes; no Sunshine is executed. */
public final class SunshineManagedProfileTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        Path tmp=SunshineTestFixture.temporary();
        manifestTrust(tmp.resolve("a"));
        Path parent=Files.createDirectories(tmp.resolve("parent")).toRealPath();
        staging(parent);
        displayTarget(parent);
        remainingCanvas();
        System.out.println("PASS "+checks+" managed profile checks (synthetic files only)");
    }

    private static void remainingCanvas(){
        var left=physicalOutput("\\\\?\\DISPLAY#TEST0001#A#{GUID}",1,-2560);
        var main=physicalOutput("\\\\?\\DISPLAY#TEST0002#B#{GUID}",2,0);
        var right=physicalOutput("\\\\?\\DISPLAY#TEST0003#C#{GUID}",3,2560);
        var original=SunshineManagedProfile.canvasSelection(List.of(right,main,left));
        var pair=SunshineManagedProfile.canvasSelection(List.of(main,left));
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(left,main)).equals(pair),
                "loss of one tile preserves the two surviving approved displays and their canonical order");
        check(SunshineManagedProfile.remainingCanvasSelection(pair,List.of(left)).equals(left.targetPath()),
                "last surviving approved display becomes the pinned capture source, including a former non-primary display");
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(left,main,right)).isEmpty(),
                "healthy canvas does not trigger recovery");
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of()).isEmpty(),
                "zero outputs cannot select a fallback");
        check(SunshineManagedProfile.remainingCanvasSelection(left.targetPath(),List.of(right)).isEmpty(),
                "a pinned display cannot be substituted");
        var foreign=physicalOutput("\\\\?\\DISPLAY#TEST0004#D#{GUID}",4,2560);
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(left,foreign)).isEmpty(),
                "a newly connected screen does not inherit the prior approval");
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(left,left)).isEmpty(),
                "duplicate display identities do not select a fallback");
        for(var kind:List.of(Win32DisplayTopology.Kind.VIRTUAL,Win32DisplayTopology.Kind.UNKNOWN)){
            var reclassified=new Win32DisplayTopology.Output(left.targetPath(),left.desktop(),kind,1,left.refresh(),null,null);
            check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(reclassified)).isEmpty(),
                    "display type must still be verified as physical");
        }
        var rotated=new Win32DisplayTopology.Output(left.targetPath(),left.desktop(),left.kind(),2,left.refresh(),null,null);
        check(SunshineManagedProfile.remainingCanvasSelection(original,List.of(rotated)).isEmpty(),
                "a rotated surviving display does not use the unrotated capture path");
    }

    private static Win32DisplayTopology.Output physicalOutput(String path,int ordinal,int x){
        var screen=new NativeDisplays.Display("screen-"+ordinal,"DISPLAY"+ordinal,ordinal,x,0,2560,1440,96,96,ordinal==2);
        return new Win32DisplayTopology.Output(path,screen,Win32DisplayTopology.Kind.PHYSICAL,1,(1L<<32)|60,null,null);
    }

    private static void displayTarget(Path parent)throws Exception{
        String identity="\\\\?\\DISPLAY#TEST0001#A#{GUID}";
        String expected="jrc-target:"+java.util.HexFormat.of().formatHex(identity.getBytes(StandardCharsets.US_ASCII));
        check(SunshineManagedProfile.displayTargetSetting(identity).equals(expected),
                "display target remains a stable device path with no config comment delimiters");
        check(SunshineManagedProfile.displayTargetSetting("").isEmpty(),"default source needs no new config key");
        String second="\\\\?\\DISPLAY#TEST0002#B#{GUID}";
        String canvasExpected="jrc-canvas:"+expected.substring("jrc-target:".length())+"|"
                +java.util.HexFormat.of().formatHex(second.getBytes(StandardCharsets.US_ASCII));
        check(SunshineManagedProfile.displayTargetSetting("canvas|"+identity+"|"+second).equals(canvasExpected),
                "native canvas persists the exact approved set");
        reject(()->SunshineManagedProfile.displayTargetSetting("canvas|"+identity+"|"+identity),"duplicate canvas target");
        reject(()->SunshineManagedProfile.displayTargetSetting("canvas|"+second+"|"+identity),"reordered canvas target set");
        reject(()->SunshineManagedProfile.displayTargetSetting("canvas|"+identity+"|"),"empty canvas tile");
        check(VirtualDisplayStatus.matchesHardwareId("ROOT\\MTTVDD") && VirtualDisplayStatus.matchesHardwareId("MttVDD")
                && !VirtualDisplayStatus.matchesHardwareId("ROOT\\MTTVDD-Test")
                && !VirtualDisplayStatus.matchesHardwareId("Virtual Display Driver"), "VDD detection uses exact hardware IDs");
        reject(()->SunshineManagedProfile.displayTargetSetting("\\\\.\\DISPLAY2"),"GDI ordinal cannot identify a display target");
        reject(()->SunshineManagedProfile.displayTargetSetting(identity+"\noutput_name = wrong"),"multiline target rejected");
        var build=SunshineTestFixture.build(parent.resolve("legacy-display-build"));
        Path destination=parent.resolve("unsupported-display-profile");
        reject(()->SunshineManagedProfile.stageWithDisplay(build,destination,build.manifestSha256(),
                "127.0.0.1",47989,SunshineTestFixture.IDENTITY_STORE,identity),"legacy runtime cannot accept a pinned monitor");
        check(!Files.exists(destination),"rejected display setup creates no instance");
    }
    private static void manifestTrust(Path root)throws Exception{
        var build=SunshineTestFixture.build(root);
        check(build.files().size()==2&&build.files().stream().noneMatch(f->f.path().startsWith("config/")),"verified upstream config templates are not copied into owned runtime");
        check(build.executable().machine()==0x8664&&build.executable().bytes()==512,"AMD64 executable inspected from bytes");
        check(build.manifestSha256().equals(SunshineTestFixture.sha(build.manifest())),"manifest hash is recorded for local approval");
        reject(() -> SunshineManagedProfile.inspectBuild(build.manifest()),
                "production trust rejects a self-consistent manifest outside the reviewed build");
        String manifest=Files.readString(build.manifest(),StandardCharsets.UTF_8);
        String originalAssetSha=SunshineTestFixture.sha(root.resolve("assets/dummy.dat"));
        Files.write(root.resolve("assets/dummy.dat"),new byte[]{9,9,9,9});
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"modified runtime file fails manifest verification");
        Files.writeString(build.manifest(),manifest.replace(originalAssetSha,SunshineTestFixture.sha(root.resolve("assets/dummy.dat"))));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"changing both a dependency and its declared hash fails the independent pin");
        Files.write(root.resolve("assets/dummy.dat"),new byte[]{1,2,3,4});
        Files.writeString(build.manifest(),manifest.replace(SunshineManagedProfile.PATCH_SHA256,"0".repeat(64)));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"unreviewed patch declaration is rejected without executing the binary");
        Files.writeString(build.manifest(),manifest.replace("\"schema\":1","\"schema\":2"));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"unknown schema is rejected");
        Files.writeString(build.manifest(),manifest);
        check(SunshineTestFixture.inspectBuild(build.manifest()).manifestSha256().equals(build.manifestSha256()),"restored manifest verifies again");
        String guard=SunshineManagedProfile.GUARD_PATCH_SHA256;
        Files.writeString(build.manifest(),manifest.replace(",\"runtimePatches\"",",\"xruntimePatches\""));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"manifest without the ordered runtime patch list is refused");
        Files.writeString(build.manifest(),manifest.replace("\"sha256\":\""+guard+"\"","\"sha256\":\""+"e".repeat(64)+"\""));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"wrong fail-closed patch hash is refused: a build without the double-click guard never starts");
        Files.writeString(build.manifest(),manifest.replace("\"sha256\":\""+guard+"\"","\"sha256\":\""+"0".repeat(64)+"\""));
        reject(()->SunshineTestFixture.inspectBuild(build.manifest()),"any other fail-closed patch hash is refused");
        Files.writeString(build.manifest(),manifest);
        check(SunshineTestFixture.inspectBuild(build.manifest()).manifestSha256().equals(build.manifestSha256()),"exact runtime patch list verifies again");
        reject(()->SunshineTestFixture.inspectBuild(root.resolve("sunshine.exe")),"an executable is not accepted as a build manifest");
        reject(()->SunshineExecutable.inspect(root.resolve("assets/dummy.dat")),"non-PE bytes are rejected before any launch");
        byte[] x86=SunshineTestFixture.fakePe();x86[0x44]=0x4c;x86[0x45]=0x01;
        Files.write(root.resolve("x86.exe"),x86,StandardOpenOption.CREATE_NEW);
        reject(()->SunshineExecutable.inspect(root.resolve("x86.exe")),"wrong architecture is rejected");
    }
    private static void staging(Path parent)throws Exception{
        var build=SunshineTestFixture.build(Files.createDirectories(parent.resolve("build")).toRealPath());
        reject(()->SunshineTestFixture.stage(build,parent.resolve("nope"),"0".repeat(64),"127.0.0.1",47989),"unapproved manifest hash cannot stage");
        reject(()->SunshineTestFixture.stage(build,parent.resolve("wan"),build.manifestSha256(),"0.0.0.0",47989),"wildcard bind refused");
        reject(()->SunshineTestFixture.stage(build,parent.resolve("lan"),build.manifestSha256(),"192.168.1.5",47989),"non-tailnet unicast bind refused");
        reject(()->SunshineTestFixture.stage(build,parent.resolve("port"),build.manifestSha256(),"127.0.0.1",80),"port without protocol offsets refused");
        check(!Files.exists(parent.resolve("wan"))&&!Files.exists(parent.resolve("lan"))&&!Files.exists(parent.resolve("port")),"rejected staging creates no directories");
        Path destination=parent.resolve("owned");
        var instance=SunshineTestFixture.stage(build,destination,build.manifestSha256(),"127.0.0.1",47989);
        check(instance.root().equals(destination.toRealPath())&&instance.adminPort()==47990,"owned root and admin port offset");
        check(Files.exists(destination.resolve("config/sunshine.conf"))&&Files.readString(destination.resolve("config/sunshine.conf"),StandardCharsets.UTF_8).startsWith("# JavaRemote owned"),"instance config comes only from the owned template, never the upstream one");
        String config=Files.readString(instance.config(),StandardCharsets.UTF_8);
        check(config.contains("jrc_managed_mode = enabled")&&config.contains("stream_audio = disabled")&&config.contains("upnp = disabled")&&config.contains("system_tray = disabled"),"managed, video-only, unpublished, trayless configuration");
        check(config.contains("bind_address = 127.0.0.1")&&config.contains("port = 47989"),"loopback media bind and base port");
        for(String key:List.of("file_apps","file_state","credentials_file","pkey","cert","log_path"))
            check(config.lines().anyMatch(l->l.startsWith(key+" = ")&&l.contains("/owned/config/")),"absolute owned path for "+key);
        Map<String,Object> credentials=Json.object(Files.readString(destination.resolve("config/credentials.json"),StandardCharsets.UTF_8));
        check(credentials.containsKey("username")&&credentials.containsKey("salt")&&credentials.containsKey("password"),"fresh admin credentials pre-seeded");
        String apps=Files.readString(destination.resolve("config/apps.json"),StandardCharsets.UTF_8);
        check(apps.contains("\"Desktop\"")&&!apps.contains("Steam")&&!apps.contains("command"),"Desktop-only app list without preparation commands");
        check(Files.exists(destination.resolve("assets/dummy.dat"))&&!config.contains("upstream = true"),"listed runtime copied; upstream config template never leaks into the owned config");
        var loaded=SunshineTestFixture.load(destination);
        check(loaded.id().equals(instance.id())&&loaded.command().equals(List.of(instance.executable().path().toString(),instance.config().toString())),"reload reproduces the exact two-argument launch");
        reject(() -> SunshineManagedProfile.load(destination), "production trust also applies to a previously staged instance");
        var unexpected=Files.writeString(destination.resolve("assets/unknown.dat"),"unreviewed file");
        reject(loaded::revalidate, "new file outside the runtime inventory prevents a previously loaded instance from launching");
        Files.delete(unexpected);
        Files.writeString(destination.resolve("config/sunshine.log"),"runtime log");
        loaded.revalidate();checks++;
        reject(()->SunshineTestFixture.stage(build,destination,build.manifestSha256(),"127.0.0.1",47989),"existing directory is never overwritten");
        Files.writeString(instance.config(),config+"stream_audio = enabled\n");
        reject(()->SunshineTestFixture.load(destination),"edited configuration is refused instead of silently adopted");
        Files.writeString(instance.config(),config);
        Files.writeString(destination.resolve("assets/dummy.dat"),"tampered");
        reject(()->SunshineTestFixture.load(destination),"modified runtime file is refused");
        Files.write(destination.resolve("assets/dummy.dat"),new byte[]{1,2,3,4});
        check(SunshineTestFixture.load(destination).id().equals(instance.id()),"restored instance loads again");
        Path receipt=destination.resolve("jrc-instance.json");String receiptText=Files.readString(receipt,StandardCharsets.UTF_8);
        Files.writeString(receipt,receiptText+"\n");
        reject(loaded::revalidate,"a loaded instance rejects a replaced receipt even when the previous config still exists");
        check(SunshineTestFixture.load(destination).command().equals(loaded.command()),"fresh validation can load an intact legacy config");
        Files.writeString(receipt,receiptText);
        Files.writeString(destination.resolve("config/jrc-source-00000000-0000-0000-0000-000000000001.conf"),config);
        check(SunshineTestFixture.load(destination).config().equals(loaded.config()),"an uncommitted source config cannot replace the current source");
        check(receiptText.contains("\"failClosedPatchSha256\":\""+SunshineManagedProfile.GUARD_PATCH_SHA256+"\""),"instance receipt records the fail-closed patch identity");
        Files.writeString(receipt,receiptText.replace(SunshineManagedProfile.GUARD_PATCH_ID,"jrc-none"));
        reject(()->SunshineTestFixture.load(destination),"an instance from a build without the fail-closed guard is not accepted");
        Files.writeString(receipt,receiptText.replace(SunshineManagedProfile.GUARD_PATCH_SHA256,"0".repeat(64)));
        reject(()->SunshineTestFixture.load(destination),"an instance with another fail-closed patch hash is not accepted");
        var priorReceipt = Json.object(receiptText);
        priorReceipt.remove("runtimePatches");
        Files.writeString(receipt, Json.stringify(priorReceipt));
        check(SunshineTestFixture.load(destination).id().equals(instance.id()),"exact reviewed r2 instances can reload pre-upgrade receipts");
        priorReceipt.put("runtimePatches", List.of());
        Files.writeString(receipt, Json.stringify(priorReceipt));
        reject(()->SunshineTestFixture.load(destination),"a present runtime patch chain must be exact");
        Files.writeString(receipt,receiptText);
        check(SunshineTestFixture.load(destination).id().equals(instance.id()),"intact receipt loads again");
        Path links=Files.createDirectories(parent.resolve("links"));
        boolean linked;
        try{Files.createSymbolicLink(links.resolve("alias"),destination);linked=true;}
        catch(IOException|UnsupportedOperationException unavailable){linked=false;checks++;} // No privilege to create links: nothing to assert.
        if(linked)reject(()->SunshineTestFixture.load(links.resolve("alias")),"symlinked instance paths are not adopted");
    }
    private static void check(boolean pass,String name){checks++;if(!pass)throw new AssertionError(name);}
    private interface ThrowingRunnable{void run()throws Exception;}
    private static void reject(ThrowingRunnable run,String name){
        try{run.run();throw new AssertionError(name);}
        catch(IOException|IllegalArgumentException expected){checks++;}
        catch(Exception other){throw new AssertionError(name,other);}
    }
}
