package localremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Shared synthetic fixtures: fake PE bytes, reviewed-looking manifests, isolated instances and child processes. */
final class SunshineTestFixture {
    private SunshineTestFixture(){}
    private static final String FIXTURE_RUNTIME_SHA256 = "26991553b5ff0dcbb4a850276bd820671dd919da628b76423e2a9a5127a732c1";
    static final SunshineSecretStore IDENTITY_STORE=new SunshineSecretStore(){
        @Override public byte[] protect(byte[] plain,String binding){return plain.clone();}
        @Override public byte[] unprotect(byte[] encrypted,String binding){return encrypted.clone();}
    };
    static final String CAPABILITIES=Json.stringify(Map.ofEntries(
            Map.entry("integrationProtocol",1L),Map.entry("managedMode",true),Map.entry("isolatedRuntimeRequired",true),
            Map.entry("skipsNvidiaPreferences",true),Map.entry("disablesMdns",true),Map.entry("separateAdminLoopback",true),
            Map.entry("managedShutdownApi",true),Map.entry("refusesUnmanagedLaunch",true),Map.entry("videoOnly",true),Map.entry("startupProbeMayInitializeCapture",true),
            Map.entry("sourceCommit",SunshineManagedProfile.SOURCE_COMMIT)));

    static Path temporary()throws IOException{return Files.createTempDirectory("jrc-sunshine-fixture-").toRealPath();}
    static String sha(Path file)throws IOException{return SunshineManagedProfile.digest(file);}
    static String sha(byte[] bytes)throws IOException{
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }

    /** Minimal AMD64 PE image: never executed, only parsed by SunshineExecutable. */
    static byte[] fakePe(){
        byte[] image=new byte[512];image[0]='M';image[1]='Z';
        image[0x3c]=0x40;
        image[0x40]='P';image[0x41]='E';
        image[0x44]=0x64;image[0x45]=(byte)0x86; // IMAGE_FILE_MACHINE_AMD64
        for(int i=0x48;i<image.length;i++)image[i]=(byte)(i*31);
        return image;
    }

    static SunshineManagedProfile.Build build(Path root,boolean includeConfigTemplate,String patchSha)throws IOException{
        Path exe=root.resolve("sunshine.exe");Files.createDirectories(root.resolve("assets"));
        Files.write(exe,fakePe());Files.write(root.resolve("assets/dummy.dat"),new byte[]{1,2,3,4});
        if(includeConfigTemplate){Files.createDirectories(root.resolve("config"));Files.write(root.resolve("config/sunshine.conf"),"upstream = true\n".getBytes(StandardCharsets.UTF_8));}
        Map<String,Object> manifest=new LinkedHashMap<>();
        manifest.put("schema",1L);manifest.put("sourceCommit",SunshineManagedProfile.SOURCE_COMMIT);
        manifest.put("managedPatchId",SunshineManagedProfile.PATCH_ID);manifest.put("managedPatchSha256",patchSha);
        manifest.put("integrationProtocol",1L);
        manifest.put("runtimePatches",List.of(Map.of("id",SunshineManagedProfile.PATCH_ID,"sha256",patchSha),
                Map.of("id",SunshineManagedProfile.GUARD_PATCH_ID,"sha256",SunshineManagedProfile.GUARD_PATCH_SHA256)));
        var files=new java.util.ArrayList<Map<String,Object>>();
        files.add(Map.of("path","sunshine.exe","sha256",sha(exe)));files.add(Map.of("path","assets/dummy.dat","sha256",sha(root.resolve("assets/dummy.dat"))));
        if(includeConfigTemplate)files.add(Map.of("path","config/sunshine.conf","sha256",sha(root.resolve("config/sunshine.conf"))));
        manifest.put("files",files);
        Files.write(root.resolve(SunshineManagedProfile.BUILD_MANIFEST),Json.stringify(manifest).getBytes(StandardCharsets.UTF_8));
        return inspectBuild(root.resolve(SunshineManagedProfile.BUILD_MANIFEST));
    }

    static SunshineManagedProfile.Build build(Path root)throws IOException{return build(root,true,SunshineManagedProfile.PATCH_SHA256);}

    static SunshineManagedProfile.Build inspectBuild(Path manifest) throws IOException {
        return SunshineManagedProfile.inspectBuild(manifest, FIXTURE_RUNTIME_SHA256);
    }

    static SunshineManagedProfile.Instance stage(SunshineManagedProfile.Build build, Path destination, String manifestSha,
                                                  String bind, int port) throws IOException {
        return SunshineManagedProfile.stage(build, destination, manifestSha, bind, port, IDENTITY_STORE, FIXTURE_RUNTIME_SHA256);
    }

    static SunshineManagedProfile.Instance load(Path destination) throws IOException {
        return SunshineManagedProfile.load(destination, FIXTURE_RUNTIME_SHA256);
    }

    static SunshineManagedProfile.Instance instance(Path parent,String bind,int port)throws IOException{
        var build=build(parent.resolve("build-"+System.nanoTime()),false,SunshineManagedProfile.PATCH_SHA256);
        return stage(build,parent.resolve("instance-"+System.nanoTime()),build.manifestSha256(),bind,port);
    }

    static SunshineBackend.Approval approval(SunshineManagedProfile.Instance instance,boolean capture){
        return new SunshineBackend.Approval(instance.id(),instance.executable().sha256(),capture);
    }

    /** In-memory child. Stdout is pre-loaded; "running" children stay alive until destroy/exit is triggered. */
    static final class FakeProcess extends Process{
        private final PipedOutput output=new PipedOutput();
        private final ByteArrayOutputStream input=new ByteArrayOutputStream();
        private final CountDownLatch exited=new CountDownLatch(1);
        volatile boolean exitedFlag;
        FakeProcess(String stdout,boolean running)throws IOException{
            if(stdout!=null)output.write(stdout.getBytes(StandardCharsets.US_ASCII));
            if(!running)exit();
        }
        String commands(){return input.toString(StandardCharsets.UTF_8);}
        void exit(){exitedFlag=true;output.close();exited.countDown();}
        @Override public OutputStream getOutputStream(){return input;}
        @Override public InputStream getInputStream(){return output.stream;}
        @Override public InputStream getErrorStream(){return InputStream.nullInputStream();}
        @Override public int waitFor()throws InterruptedException{exited.await();return 0;}
        @Override public boolean waitFor(long timeout,TimeUnit unit)throws InterruptedException{return exited.await(timeout,unit);}
        @Override public int exitValue(){if(!exitedFlag)throw new IllegalThreadStateException();return 0;}
        @Override public boolean isAlive(){return !exitedFlag;}
        @Override public long pid(){return 42;}
        @Override public void destroy(){exit();}
        @Override public Process destroyForcibly(){exit();return this;}
    }
    private static final class PipedOutput{
        private final java.io.PipedInputStream stream=new java.io.PipedInputStream(8192);
        private final java.io.PipedOutputStream writer;
        PipedOutput()throws IOException{writer=new java.io.PipedOutputStream(stream);}
        void write(byte[] bytes)throws IOException{writer.write(bytes);}
        void close(){try{writer.close();}catch(IOException ignored){}}
    }
}
