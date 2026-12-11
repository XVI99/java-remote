package localremote;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Local, app-relative native executable + exact runtime closure. Never search PATH for code. */
record NativeMediaBundle(Path executable, Path system32) {
    private static final List<String> DLLS = List.of("datachannel.dll", "juice.dll", "srtp2.dll", "libcrypto-3-x64.dll",
            "libssl-3-x64.dll", "msvcp140.dll", "vcruntime140.dll", "vcruntime140_1.dll");

    static NativeMediaBundle available(InetAddress listener, String name) {
        if (!NativeVideoSdp.tailnet(listener)) return null;
        if (!"rtc-desktop.exe".equals(name) && !"rtc-synthetic.exe".equals(name)) return null;
        try {
            if (!NativeDisplays.supportsPlatform() || !listener.getHostAddress().equals(DesktopLauncher.findTailscaleAddress())) return null;
            Path jar = Path.of(NativeMediaBundle.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            if (!Files.isRegularFile(jar)) return null;
            Path directory = jar.getParent().resolve("native-video");
            Path executable = directory.resolve(name);
            if (!codeFile(executable)) return null;
            for (String dll : DLLS) if (!codeFile(directory.resolve(dll))) return null;
            if ("rtc-desktop.exe".equals(name)&&!codeFile(directory.resolve("msvcp140_atomic_wait.dll"))) return null;
            String root = System.getenv("SystemRoot");
            if (root == null || !Path.of(root).isAbsolute()) return null;
            return new NativeMediaBundle(executable, Path.of(root,"System32"));
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    private static boolean codeFile(Path path) throws IOException {
        return Files.isRegularFile(path) && path.toRealPath().equals(path);
    }

    /** Probe only this packaged executable's static capability command; it never opens a desktop/socket. */
    Map<String,Object> desktopCapabilities() {
        Process child=null;
        try {
            child=start("--capabilities");
            if(!child.waitFor(3,TimeUnit.SECONDS)||child.exitValue()!=0)return null;
            byte[] bytes=child.getInputStream().readNBytes(8193);
            if(bytes.length==0||bytes.length>8192)return null;
            for(byte b:bytes)if(b!=9&&b!=10&&b!=13&&(b<32||b>126))return null;
            Map<String,Object> data=Json.object(new String(bytes,StandardCharsets.US_ASCII));
            if(!(data.get("protocolVersions") instanceof List<?> versions)||!versions.contains(2L)
                    ||!Boolean.TRUE.equals(data.get("liveRate"))||!Boolean.FALSE.equals(data.get("audio"))
                    ||!(data.get("maxBitrate") instanceof Long max)||max<8_000_000||max>DesktopVideoProfile.PREVIEW_MAX_BITRATE
                    ||!(data.get("physicalMaxFps") instanceof Long fps)||fps<30||fps>144||!DesktopVideoProfile.FRAME_RATES.contains(fps.intValue())
                    ||!(data.get("maxH264Level") instanceof Long level)||level<31||level>42)return null;
            return Map.copyOf(data);
        } catch(IOException|RuntimeException failure) {
            return null;
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();return null;
        } finally {
            if(child!=null&&child.isAlive())child.destroyForcibly();
        }
    }

    Process start(String... args) throws IOException {
        Path directory = executable.getParent();
        var command = new ArrayList<String>();
        command.add(executable.toString());
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.equalsIgnoreCase("Path") || key.regionMatches(true,0,"OPENSSL_",0,8));
        env.put("Path", directory + ";" + system32);
        return builder.start();
    }
}
