package localremote;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Fresh, manifest-listed runtime + owned configuration only. Never adopts an installed Sunshine directory. */
final class SunshineManagedProfile {
    static final String SOURCE_COMMIT="3ced505895a5ed9304e46915d419c51670dc403a";
    static final String PATCH_ID="jrc-managed-v1";
    static final String PATCH_SHA256="c555bfb4e2bc5379dcfbcde45890777dba7127e70556135ce7fe1abba8e048b9";
    /** Runtime patch that refuses every launch except the launcher's two fixed command lines (no double-click). */
    static final String GUARD_PATCH_ID="jrc-fail-closed-v1";
    static final String GUARD_PATCH_SHA256="bf36a271c70817a800a11d808cfbe5e70e14c620cba8d67e8c18fa37d8927063";
    static final String BUILD_MANIFEST="jrc-managed-build.json";
    private static final String DISPLAY_PATCH_ID="jrc-stable-display-target-v1";
    private static final String DISPLAY_PATCH_SHA256="e1d7014cc1b2691cab5b81fab4dac8e214aae8642647d945e7cd3d35180432aa";
    private static final String DISPLAY_TARGET_PREFIX="jrc-target:";
    private static final String CANVAS_PATCH_ID="jrc-direct-desktop-canvas-v1";
    private static final String CANVAS_PATCH_SHA256="9d7e7b386fc074471985ba966b3aabfaa3f5d7faca2836386f92079d2094dd7e";
    private static final String CANVAS_SELECTION_PREFIX="canvas|";
    private static final String CAPTURE_LEASE_PATCH_ID="jrc-physical-capture-lease-v1";
    private static final String CAPTURE_LEASE_PATCH_SHA256="5e9e427a5cd06d98459bdbedcd68d9c51b86e13e3b24c6211210cb1a033416fc";
    private static final String MANAGED_PRIVACY_PATCH_ID="jrc-managed-privacy-requests-v1";
    private static final String MANAGED_PRIVACY_PATCH_SHA256="7e58579555b842863b80485bae2cbb38e32e24af3cead8ebd0d5fbbb50322412";
    private static final String VIRTUAL_PATCH_ID="jrc-owned-virtual-display-v1";
    private static final String VIRTUAL_PATCH_SHA256="dc34ab037f81da5b510a2147c1ec12b3cfeff24e04ec6845b5be7a40296bda93";
    private static final String VIRTUAL_PRIVACY_PATCH_ID="jrc-vdd-physical-privacy-v1";
    private static final String VIRTUAL_PRIVACY_PATCH_SHA256="b19ba2fa7e1a314c2cf811bc2e880e32cb10530573a1b45f69b3844f4099569b";
    private static final String CANVAS_PICK_PATCH_ID="jrc-canvas-point-selection-v1";
    private static final String DISPLAY_RECONNECT_PATCH_ID="jrc-display-switch-reconnect-v1";
    private static final String EFFECTIVE_GUARD_SHA256="45cc41f58e7e331cb88e683a7813669f7b44e706ee5ac3464c5d6db090916da6";
    private static final List<Map<String, String>> VIRTUAL_PRIVACY_RUNTIME_PATCHES = List.of(
            Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256),
            Map.of("id", CANVAS_PATCH_ID, "sha256", CANVAS_PATCH_SHA256),
            Map.of("id", CAPTURE_LEASE_PATCH_ID, "sha256", CAPTURE_LEASE_PATCH_SHA256),
            Map.of("id", MANAGED_PRIVACY_PATCH_ID, "sha256", MANAGED_PRIVACY_PATCH_SHA256),
            Map.of("id", VIRTUAL_PATCH_ID, "sha256", VIRTUAL_PATCH_SHA256),
            Map.of("id", VIRTUAL_PRIVACY_PATCH_ID, "sha256", VIRTUAL_PRIVACY_PATCH_SHA256));
    private static final List<Map<String, String>> CANVAS_RETIREMENT_RUNTIME_PATCHES = Stream.concat(
            VIRTUAL_PRIVACY_RUNTIME_PATCHES.stream(), Stream.of(Map.of(
                    "id", "jrc-canvas-input-retirement-v1", "sha256", "2603e9b5494010597aa8c925227e87c90884fb0367b16d7d657f923ab9f092c9"))).toList();
    private static final List<Map<String, String>> CANVAS_HEARTBEAT_RUNTIME_PATCHES = Stream.concat(
            CANVAS_RETIREMENT_RUNTIME_PATCHES.stream(), Stream.of(Map.of(
                    "id", "jrc-canvas-control-heartbeat-v1", "sha256", "a440124be8469f4e836ea11c8f1528349f3a436ef38dabaadf9d78eeb8d1f938"))).toList();
    private static final List<Map<String, String>> CANVAS_PICK_RUNTIME_PATCHES = Stream.concat(
            CANVAS_HEARTBEAT_RUNTIME_PATCHES.stream(), Stream.of(Map.of(
                    "id", CANVAS_PICK_PATCH_ID, "sha256", "4c7a2009098b9d5d4cea54455ed450e5b7e6f3e6b5d309a0b88b7ba4684618e6"))).toList();
    private static final List<Map<String, String>> PACED_RUNTIME_PATCHES = Stream.concat(
            CANVAS_PICK_RUNTIME_PATCHES.stream(), Stream.of(Map.of(
                    "id", "jrc-paced-fixed-physical-display-v1", "sha256", "1d9e58974d7b49f49d0c92141f5e819a9e71a4358ea12331319bc68efd7aec11"))).toList();
    // Independently reviewed builds. Each digest covers sorted relative paths and hashes of all runtime files.
    private static final List<ReviewedRuntime> REVIEWED_RUNTIMES = List.of(
            new ReviewedRuntime("e22af7aff3cf5c7b01fa71ed24ed4ed86ee920e2b098b09cab786dff6fe4a9c2", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"),
                            Map.of("id", "jrc-live-rate-v1", "sha256", "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"),
                            Map.of("id", "jrc-session-access-v1", "sha256", "d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"),
                            Map.of("id", "jrc-single-display-stream-v1", "sha256", "8f267ac201fde9f21d401032eec4367491c01b9abea031df2fd0b05eeefb44bb"),
                            Map.of("id", "jrc-live-format-v1", "sha256", "7664e5372a3def81355f522ce1079e34562b70544e07db833dc2278eaf9e5beb"),
                            Map.of("id", "jrc-clipboard-v2", "sha256", "9bed35106060c034be2759651772fbfd35f1cb84353f4c4d8d96a1459a75810b"),
                            Map.of("id", "jrc-clipboard-formats-v2", "sha256", "c9ed46cd6ad3d377a7eaecbf43bc5a470dcac0f30307c881a375b9374b2b6107"))).toList()),
            new ReviewedRuntime("c23e0f8a5582edeea7aa8c63825aac83193846b84204185fb14792f163a6394e", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"),
                            Map.of("id", "jrc-live-rate-v1", "sha256", "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"),
                            Map.of("id", "jrc-session-access-v1", "sha256", "d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"),
                            Map.of("id", "jrc-single-display-stream-v1", "sha256", "8f267ac201fde9f21d401032eec4367491c01b9abea031df2fd0b05eeefb44bb"))).toList()),
            new ReviewedRuntime("6921613f17403b02df2d1a5990dcdfb42d505fab889a178aedbb0540d3c09cb3", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"),
                            Map.of("id", "jrc-live-rate-v1", "sha256", "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"),
                            Map.of("id", "jrc-session-access-v1", "sha256", "d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"))).toList()),
            new ReviewedRuntime("ccc17b0518f0aaa76a14b6ae53f4195164e03299f995a986bff9d432f5c2d1d8", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"),
                            Map.of("id", "jrc-live-rate-v1", "sha256", "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"))).toList()),
            new ReviewedRuntime("723a9c21cff1df0b8fab8dba7541c1e0129b8a0b4d62edb26d1e49f8144a4fdf", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4"))).toList()),
            new ReviewedRuntime("dcd9efebe01a9828004617e7d985b6c4d398aa4ba2eda74a848d3a37558c7d36", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "95f07d2a80d9a43770c0d84c272331e13124faf40433c755eac16f29c60c3c5a"))).toList()),
            new ReviewedRuntime("b039c950665d8bcce7d4eb12709eac59f94c20dd0cab8ca1c7fa40b4af4e8429", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(
                            Map.of("id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"),
                            Map.of("id", "jrc-paired-desktop-services-v1", "sha256", "964e8ca97f567ace2282b77c0d16bda13f613b639efc8bb07256feab4fc7f10c"))).toList()),
            new ReviewedRuntime("1c09239bc1bb68dfeba9d33ae1740d0e4121cc6686e063741108d1393122bf96", EFFECTIVE_GUARD_SHA256,
                    Stream.concat(PACED_RUNTIME_PATCHES.stream(), Stream.of(Map.of(
                            "id", DISPLAY_RECONNECT_PATCH_ID, "sha256", "6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919"))).toList()),
            new ReviewedRuntime("4280164f63cfe2b99e0a717413735717428faaebf6d1e66648976441a065f0f5", EFFECTIVE_GUARD_SHA256,
                    PACED_RUNTIME_PATCHES),
            new ReviewedRuntime("67850f6e047e3be1c3a361f36b670b3f73b7a2153edcd687509bda34f21ad5dc", EFFECTIVE_GUARD_SHA256,
                    CANVAS_PICK_RUNTIME_PATCHES),
            new ReviewedRuntime("4fc36ac4432f4f401a839beea9895e140a25e9c7e1fa337525998276753d6b69", EFFECTIVE_GUARD_SHA256,
                    CANVAS_HEARTBEAT_RUNTIME_PATCHES),
            new ReviewedRuntime("54eed1a3fea0293aac8f6408f43a512436fcd36d92cd528ea4e47520980ecbc8", EFFECTIVE_GUARD_SHA256,
                    CANVAS_RETIREMENT_RUNTIME_PATCHES),
            new ReviewedRuntime("22a6c4fe08734cf3c813976959411c7785a167fd269d1edda94de6507a36bda4",
                    EFFECTIVE_GUARD_SHA256, VIRTUAL_PRIVACY_RUNTIME_PATCHES),
            new ReviewedRuntime("9e7f130c59d23b9c6a8f732138b49b7d63d0e45faca79b063c7cb75fd571fa01", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
                            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256),
                            Map.of("id", CANVAS_PATCH_ID, "sha256", CANVAS_PATCH_SHA256),
                            Map.of("id", CAPTURE_LEASE_PATCH_ID, "sha256", CAPTURE_LEASE_PATCH_SHA256),
                            Map.of("id", MANAGED_PRIVACY_PATCH_ID, "sha256", MANAGED_PRIVACY_PATCH_SHA256),
                            Map.of("id", VIRTUAL_PATCH_ID, "sha256", VIRTUAL_PATCH_SHA256))),
            new ReviewedRuntime("4f464f44161e5fe726bbcc24388038deb6cd976cee843aa4aebbcb5af79f5026", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
                            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256),
                            Map.of("id", CANVAS_PATCH_ID, "sha256", CANVAS_PATCH_SHA256),
                            Map.of("id", CAPTURE_LEASE_PATCH_ID, "sha256", CAPTURE_LEASE_PATCH_SHA256),
                            Map.of("id", MANAGED_PRIVACY_PATCH_ID, "sha256", MANAGED_PRIVACY_PATCH_SHA256))),
            new ReviewedRuntime("8aa97c4e212e543913f1b7c78cf5dbade46e3fb9f85e1421d8da2cc39a92e740", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
                            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256),
                            Map.of("id", CANVAS_PATCH_ID, "sha256", CANVAS_PATCH_SHA256),
                            Map.of("id", CAPTURE_LEASE_PATCH_ID, "sha256", CAPTURE_LEASE_PATCH_SHA256))),
            new ReviewedRuntime("6f8c4877d07e387611c763689f92a767084f705ce067df5e129999f8296024ce", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
                            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256),
                            Map.of("id", CANVAS_PATCH_ID, "sha256", CANVAS_PATCH_SHA256))),
            new ReviewedRuntime("74379f08591786b6b6e2647af8b9abe5db718a3d4dc5dde8d11f9863bf59ce73", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"),
                            Map.of("id", DISPLAY_PATCH_ID, "sha256", DISPLAY_PATCH_SHA256))),
            new ReviewedRuntime("2aad46d4948eff594439a2f293028557badf2b99830345fb24fe116abf8825c2", EFFECTIVE_GUARD_SHA256,
                    List.of(Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                            Map.of("id", GUARD_PATCH_ID, "sha256", EFFECTIVE_GUARD_SHA256),
                            Map.of("id", "jrc-effective-managed-mode-v1", "sha256", "d9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2"))),
            guardedRuntime("c4f45ada9a3f8ee522e900c8c6cf9efa3e0b41e89f09f258ada1dfc86489f64a"));
    private static final String RECEIPT="jrc-instance.json";
    private static final long MAX_TOTAL=1024L*1024*1024;
    private record ReviewedRuntime(String digest, String guardSha, List<Map<String, String>> patches) {
        boolean supports(String id){return patches.stream().anyMatch(patch -> id.equals(patch.get("id")));}
    }
    record Entry(String path,String sha256){}
    record Build(Path root,Path manifest,String manifestSha256,SunshineExecutable executable,List<Entry> files,
                 ReviewedRuntime runtime){
        Build {files=List.copyOf(files);}
        boolean supportsDisplayTarget(){return runtime.supports(DISPLAY_PATCH_ID);}
        boolean supportsCanvas(){return runtime.supports(CANVAS_PATCH_ID);}
        boolean supportsVirtualDisplay(){return runtime.supports(VIRTUAL_PATCH_ID);}
    }
    record Instance(String id,Path root,SunshineExecutable executable,Path config,Path certificate,Path protectedSecret,
                    String bindAddress,int port,String configSha,String credentialsSha,String secretSha,List<Entry> runtimeFiles,
                    String displayTarget,String physicalFallback,boolean supportsDisplayTarget,boolean supportsCanvas,
                    boolean supportsVirtualDisplay,
                    boolean supportsPhysicalCaptureLease,boolean supportsManagedPrivacy,boolean supportsCanvasPick,
                    boolean supportsDisplaySwitchReconnect,String receiptSha){
        Instance {runtimeFiles=List.copyOf(runtimeFiles);}
        int adminPort(){return port+1;}
        boolean combinedDisplays(){return isCanvas(displayTarget);}
        boolean virtualDisplay(){return VirtualDisplayBinding.isVirtual(displayTarget);}
        void requireLiveVirtualDisplay() throws IOException {
            if (virtualDisplay() && !VirtualDisplayBinding.parse(displayTarget).isLive())
                throw invalid("超级屏捕获授权已结束，请重新创建本机超级屏。");
        }
        List<String> command(){return List.of(executable.path().toString(),config.toString());}
        void revalidate()throws IOException{
            validateBind(bindAddress);
            executable.revalidate();
            if(!root.toRealPath().equals(root)||!config.startsWith(root.resolve("config")))throw invalid("实例路径改变。");
            if(!receiptSha.equals(sha256(readReceipt(root.resolve(RECEIPT)))))throw invalid("实例记录已更新，请重新载入当前实例。");
            if(!digest(config).equals(configSha)||!digest(root.resolve("config/credentials.json")).equals(credentialsSha)
                    ||!digest(protectedSecret).equals(secretSha))throw invalid("受管理配置或凭据已改变，不会覆盖重置。");
            for(Entry file:runtimeFiles){Path p=contained(root,file.path());if(!digest(p).equals(file.sha256()))throw invalid("运行文件已改变。");}
            validateRuntimeLayout(root, runtimeFiles);
        }
    }
    private SunshineManagedProfile(){}

    static Build inspectBuild(Path selected)throws IOException{
        return inspectBuild(selected, REVIEWED_RUNTIMES);
    }

    static Build inspectBuild(Path selected, String reviewedRuntimeSha) throws IOException {
        return inspectBuild(selected, List.of(guardedRuntime(reviewedRuntimeSha)));
    }

    private static Build inspectBuild(Path selected, List<ReviewedRuntime> reviewedRuntimes) throws IOException {
        if(selected==null||!selected.isAbsolute()||!selected.getFileName().toString().equals(BUILD_MANIFEST))
            throw invalid("请选择本项目受控构建清单，不接受原版安装目录。");
        Path manifest=regular(selected);Path root=manifest.getParent();
        Map<String,Object> data=readObject(manifest,256*1024);
        if(!Long.valueOf(1).equals(data.get("schema"))||!SOURCE_COMMIT.equals(data.get("sourceCommit"))
                ||!PATCH_ID.equals(data.get("managedPatchId"))||!PATCH_SHA256.equals(data.get("managedPatchSha256"))
                ||!Long.valueOf(1).equals(data.get("integrationProtocol")))throw invalid("构建清单的源码或协议版本未经审核。");
        if(!(data.get("files") instanceof List<?> rows)||rows.isEmpty()||rows.size()>4096)throw invalid("运行文件清单无效。");
        var listed = new ArrayList<Entry>();
        var entries = new ArrayList<Entry>();
        var names = new HashSet<String>();
        boolean exe = false;
        for(Object value:rows){
            if(!(value instanceof Map<?,?> row)||!(row.get("path") instanceof String relative)||!(row.get("sha256") instanceof String hash)
                    ||!hash.matches("[0-9a-f]{64}"))throw invalid("运行文件记录无效。");
            relative(root, relative);
            String lower=relative.toLowerCase(java.util.Locale.ROOT);
            if(!names.add(lower)||lower.equals("config")||lower.equals(RECEIPT)||lower.equals(BUILD_MANIFEST))
                throw invalid("构建包不能包含用户配置或重复路径。");
            Entry entry = new Entry(relative, hash);
            listed.add(entry);
            // Upstream distributions may ship default config templates. They are verified but never copied:
            // the owned instance is generated from the reviewed template with fresh credentials only.
            if(lower.startsWith("config/"))continue;
            if(lower.equals("sunshine.exe"))exe=true;
            entries.add(entry);
        }
        if(!exe)throw invalid("构建包缺少sunshine.exe。");
        ReviewedRuntime runtime = requireReviewedRuntime(entries, reviewedRuntimes);
        if (!runtime.patches().equals(data.get("runtimePatches"))) throw invalid("构建清单与已审核的运行时补丁不匹配。");
        long total = 0;
        for (Entry entry : listed) {
            Path file = contained(root, entry.path());
            total += Files.size(file);
            if (total > MAX_TOTAL) throw invalid("构建包超过1 GiB上限。");
            if (!digest(file).equals(entry.sha256())) throw invalid("运行文件与清单哈希不一致。");
        }
        var binary=SunshineExecutable.inspect(root.resolve("sunshine.exe"));
        return new Build(root,manifest,digest(manifest),binary,entries,runtime);
    }

    static Instance stage(Build inspected,Path destination,String approvedManifestSha,String bindAddress,int port,SunshineSecretStore secrets)throws IOException{
        return stage(inspected, destination, approvedManifestSha, bindAddress, port, secrets, REVIEWED_RUNTIMES, "");
    }

    static Instance stageWithDisplay(Build inspected, Path destination, String approvedManifestSha, String bindAddress,
                                     int port, SunshineSecretStore secrets, String targetPath) throws IOException {
        if (inspected == null || !inspected.supportsDisplayTarget()) throw invalid("此构建不支持固定显示器。");
        requireActiveDisplay(targetPath,inspected.supportsCanvas());
        return stage(inspected, destination, approvedManifestSha, bindAddress, port, secrets, REVIEWED_RUNTIMES,
                targetPath);
    }

    static Instance stageWithVirtualDisplay(Build inspected, Path destination, String approvedManifestSha,
                                            String bindAddress, int port, SunshineSecretStore secrets,
                                            VirtualDisplaySession display) throws IOException {
        if (inspected == null || !inspected.supportsVirtualDisplay()) throw invalid("此构建不支持超级屏绑定。");
        var target = display.bindCapture();
        if (!target.isLive()) throw invalid("超级屏捕获授权已结束。");
        return stage(inspected, destination, approvedManifestSha, bindAddress, port, secrets, REVIEWED_RUNTIMES,
                target.selection());
    }

    private static void requireActiveDisplay(String selection,boolean supportsCanvas)throws IOException{
        if(selection.isEmpty())return;
        var outputs=Win32DisplayTopology.inspect();
        if(isCanvas(selection)){
            if(!supportsCanvas||!selection.equals(canvasSelection(outputs)))
                throw invalid("合并画面的显示目标已改变，请重新确认活动物理屏。");
        }else if(outputs.stream().noneMatch(output->output.targetPath().equals(selection)
                &&output.kind()==Win32DisplayTopology.Kind.PHYSICAL&&output.rotation()==1)){
            throw invalid("所选物理显示器已不可用，或不能独立采集。");
        }
    }

    /** The receipt is the commit point. Existing capture configurations and pairing data stay intact. */
    static Instance changeDisplay(Instance expected,String target)throws IOException{
        return changeDisplay(expected,target,UUID.randomUUID().toString(),null);
    }

    record PhysicalDisplayChange(String target, String revision, String receipt) {}

    static Instance rebind(Instance expected,String address,int port)throws IOException{
        validateBind(address);
        if(port<1029||port>65514)throw invalid("端口需在 1029 到 65514 之间。");
        try(var lease=SunshineOwnedProcess.claimInstance(expected)){
            expected.revalidate();
            String revision=UUID.randomUUID().toString();
            Path cfg=expected.root().resolve("config");
            Path config=selectedConfigPath(cfg,revision);
            byte[] content=selectedConfiguration(cfg,address,port,expected.id(),
                    displayTargetSetting(expected.displayTarget()),revision).getBytes(StandardCharsets.UTF_8);
            var receipt=Json.object(new String(readReceipt(expected.root().resolve(RECEIPT)),StandardCharsets.UTF_8));
            receipt.put("bindAddress",address);
            receipt.put("port",port);
            receipt.put("displayRevision",revision);
            receipt.put("configSha256",sha256(content));
            publishDisplayFile(cfg,config,content);
            publishDisplayFile(cfg,expected.root().resolve(RECEIPT),Json.stringify(receipt).getBytes(StandardCharsets.UTF_8));
            return load(expected.root());
        }
    }

    /** Prepare a new runtime directory and retain the old identity/pairing files until the caller publishes its pointer. */
    static Instance upgrade(Instance expected,Build build,Path destination)throws IOException{
        return upgrade(expected,build,destination,REVIEWED_RUNTIMES);
    }

    static Instance upgrade(Instance expected,Build build,Path destination,String reviewedRuntimeSha)throws IOException{
        return upgrade(expected,build,destination,List.of(guardedRuntime(reviewedRuntimeSha)));
    }

    private static Instance upgrade(Instance expected,Build build,Path destination,List<ReviewedRuntime> runtimes)throws IOException{
        if(expected.runtimeFiles().equals(build.files()))return expected;
        try(var lease=SunshineOwnedProcess.claimInstance(expected)){
            expected.revalidate();
            return stage(build,destination,build.manifestSha256(),expected.bindAddress(),expected.port(),
                    SunshineSecretStore.windows(),runtimes,expected.displayTarget(),expected);
        }
    }

    static PhysicalDisplayChange planPhysicalDisplayChange(Instance expected, String target) throws IOException {
        requirePhysicalDisplayChange(expected, target);
        String revision = UUID.randomUUID().toString();
        return new PhysicalDisplayChange(target, revision, sha256(planDisplayChange(expected,target,revision).receipt()));
    }

    static Instance changePhysicalDisplay(Instance expected, PhysicalDisplayChange change) throws IOException {
        requirePhysicalDisplayChange(expected, change.target());
        if (change.receipt() == null || !change.receipt().matches("[0-9a-f]{64}")) {
            throw invalid("物理显示源恢复记录无效。");
        }
        return changeDisplay(expected, change.target(), change.revision(), change.receipt());
    }

    private static void requirePhysicalDisplayChange(Instance expected, String target) throws IOException {
        if (expected.virtualDisplay() || VirtualDisplayBinding.isVirtual(target) || expected.displayTarget().equals(target)) {
            throw invalid("仅支持不同的物理显示源之间切换。");
        }
    }

    private record DisplayChange(Path config, byte[] content, byte[] receipt) {}

    static String planPhysicalFallback(Instance instance,String revision)throws IOException{
        requirePhysicalFallback(instance);
        return sha256(planDisplayChange(instance,instance.physicalFallback(),revision).receipt());
    }

    static Instance restorePhysicalFallback(Instance instance,String revision,String approvedReceipt)throws IOException{
        requirePhysicalFallback(instance);
        if(approvedReceipt==null||!approvedReceipt.matches("[0-9a-f]{64}"))
            throw invalid("原物理显示源的恢复授权无效。");
        return changeDisplay(instance,instance.physicalFallback(),revision,approvedReceipt);
    }

    private static void requirePhysicalFallback(Instance instance)throws IOException{
        if(!instance.virtualDisplay()||instance.physicalFallback().isEmpty())
            throw invalid("请先固定原物理显示源，再授权超级屏异常恢复。");
    }

    private static Instance changeDisplay(Instance expected,String target,String revision,String approvedReceipt)throws IOException{
        try(var lease=SunshineOwnedProcess.claimInstance(expected)){
            expected.revalidate();
            if(approvedReceipt!=null && expected.virtualDisplay()) verifyRetiredVirtualDisplay(expected);
            verifyDisplaySelection(expected,target);
            if(expected.displayTarget().equals(target))return expected;

            var change=planDisplayChange(expected,target,revision);
            if(approvedReceipt!=null&&!approvedReceipt.equals(sha256(change.receipt())))
                throw invalid("显示源配置与已批准的恢复记录不匹配。");
            Path cfg=change.config().getParent();
            if(Files.exists(change.config(),LinkOption.NOFOLLOW_LINKS)){
                if(!digest(contained(expected.root(),"config/"+change.config().getFileName())).equals(sha256(change.content())))
                    throw invalid("已存在的恢复配置与授权不匹配。");
            }else{
                publishDisplayFile(cfg,change.config(),change.content());
            }
            publishDisplayFile(cfg,expected.root().resolve(RECEIPT),change.receipt());
            return load(expected.root());
        }
    }

    private static DisplayChange planDisplayChange(Instance expected,String target,String revision)throws IOException{
        if(!revision.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw invalid("显示源配置版本无效。");
        byte[] prior=readReceipt(expected.root().resolve(RECEIPT));
        if(!expected.receiptSha().equals(sha256(prior)))throw invalid("实例记录已更新，请重新载入当前实例。");
        var updated=Json.object(new String(prior,StandardCharsets.UTF_8));
        Path cfg=expected.root().resolve("config");
        byte[] content=selectedConfiguration(cfg,expected.bindAddress(),expected.port(),expected.id(),displayTargetSetting(target),revision)
                .getBytes(StandardCharsets.UTF_8);
        updated.put("displayRevision",revision);
        updated.put("configSha256",sha256(content));
        if(target.isEmpty())updated.remove("displayTarget");
        else updated.put("displayTarget",target);
        String fallback=expected.virtualDisplay()?expected.physicalFallback():expected.displayTarget();
        if(VirtualDisplayBinding.isVirtual(target)&&!fallback.isEmpty())updated.put("physicalFallback",fallback);
        else updated.remove("physicalFallback");

        return new DisplayChange(selectedConfigPath(cfg,revision),content,Json.stringify(updated).getBytes(StandardCharsets.UTF_8));
    }

    private static void publishDisplayFile(Path directory,Path destination,byte[] content)throws IOException{
        Path temporary=directory.resolve(".jrc-source-"+UUID.randomUUID()+".tmp");
        try{
            writeDurable(temporary,content);
            Files.move(temporary,destination,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{
            Files.deleteIfExists(temporary);
        }
    }

    static void verifyRetiredVirtualDisplay(Instance instance)throws IOException{
        var target=VirtualDisplayBinding.parse(instance.displayTarget());
        if(target.isLive()||Win32DisplayTopology.inspectWithAdapters().stream().anyMatch(output->
                output.targetPath().equals(target.monitorPath()) || output.adapter()==null
                        ||output.adapter().instanceId().equalsIgnoreCase(target.instanceId()))
                ||VirtualDisplayStatus.detect()!=VirtualDisplayStatus.State.MISSING
                ||target.isLive()){
            throw invalid("正在等待超级屏捕获授权撤销和输出回收。");
        }
    }

    static String verifyDisplaySelection(Instance instance,String target)throws IOException{
        if(!instance.supportsDisplayTarget())throw invalid("此构建不支持固定显示器。");
        String setting=displayTargetSetting(target);
        if(VirtualDisplayBinding.isVirtual(target)){
            if(!instance.supportsVirtualDisplay())throw invalid("此构建不支持超级屏绑定。");
            var binding=VirtualDisplayBinding.parse(target);
            if(!binding.isLive())throw invalid("超级屏捕获授权已结束，请重新创建本机超级屏。");
            var output=Win32DisplayTopology.inspectWithAdapters().stream().filter(candidate->
                    candidate.kind()==Win32DisplayTopology.Kind.VIRTUAL&&candidate.rotation()==1
                            &&candidate.targetPath().equals(binding.monitorPath())&&candidate.adapter()!=null
                            &&candidate.adapter().mttVdd()&&candidate.adapter().instanceId().equalsIgnoreCase(binding.instanceId()))
                    .findFirst().orElseThrow(()->invalid("无法确认活动超级屏及其捕获授权。"));
            if(!Win32DisplayTopology.Mode.QHD_60.matches(output) && !Win32DisplayTopology.Mode.TABLET_60.matches(output)){
                throw invalid("超级屏的分辨率或刷新率已改变，请重新创建超级屏。");
            }
        }else requireActiveDisplay(target,instance.supportsCanvas());
        return setting;
    }

    static String canvasSelection(List<Win32DisplayTopology.Output> outputs){
        if(outputs.size()<2||outputs.size()>8||outputs.stream().anyMatch(o->o.kind()!=Win32DisplayTopology.Kind.PHYSICAL||o.rotation()!=1))
            return "";
        var paths=outputs.stream().map(Win32DisplayTopology.Output::targetPath).sorted().distinct().toList();
        return paths.size()==outputs.size()?CANVAS_SELECTION_PREFIX+String.join("|",paths):"";
    }

    static String remainingCanvasSelection(String previous,List<Win32DisplayTopology.Output> outputs){
        if(!isCanvas(previous)||outputs.isEmpty())return "";
        var approved=List.of(previous.substring(CANVAS_SELECTION_PREFIX.length()).split("\\|",-1));
        if(outputs.size()>=approved.size()||outputs.stream().anyMatch(output->output.kind()!=Win32DisplayTopology.Kind.PHYSICAL
                ||output.rotation()!=1||!approved.contains(output.targetPath())))return "";
        return outputs.size()==1?outputs.get(0).targetPath():canvasSelection(outputs);
    }

    static Instance stage(Build inspected, Path destination, String approvedManifestSha, String bindAddress, int port,
                          SunshineSecretStore secrets, String reviewedRuntimeSha) throws IOException {
        return stage(inspected, destination, approvedManifestSha, bindAddress, port, secrets,
                List.of(guardedRuntime(reviewedRuntimeSha)), "");
    }

    private static Instance stage(Build inspected, Path destination, String approvedManifestSha, String bindAddress, int port,
                                  SunshineSecretStore secrets, List<ReviewedRuntime> reviewedRuntimes, String displayTarget)
            throws IOException {
        return stage(inspected,destination,approvedManifestSha,bindAddress,port,secrets,reviewedRuntimes,displayTarget,null);
    }

    private static Instance stage(Build inspected, Path destination, String approvedManifestSha, String bindAddress, int port,
                                  SunshineSecretStore secrets, List<ReviewedRuntime> reviewedRuntimes, String displayTarget,
                                  Instance previous) throws IOException {
        if(inspected==null||!inspected.manifestSha256().equals(approvedManifestSha))throw invalid("此构建尚未获得本机明确批准。");
        Build build=inspectBuild(inspected.manifest(), reviewedRuntimes);
        if(!build.manifestSha256().equals(approvedManifestSha))throw invalid("构建在批准后改变。");
        checkDisplayCapability(build.runtime(),displayTarget);
        String targetSetting=displayTargetSetting(displayTarget);
        if(destination==null||!destination.isAbsolute()||destination.toString().startsWith("\\\\")||Files.exists(destination,LinkOption.NOFOLLOW_LINKS))
            throw invalid("隔离运行目录必须是尚不存在的本机目录；不会覆盖已有目录。");
        Path root=destination.normalize();safeValue(root.toString());validateBind(bindAddress);
        if(port<1029||port>65514)throw invalid("基准端口需1029..65514，预留协议偏移范围。");
        Path parent=root.getParent();
        if(parent==null||!Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS))throw invalid("请先选择已存在的本机父目录。");
        // Resolve 8.3 aliases and junctions in the chosen parent once; the new child itself must not exist.
        parent=parent.toRealPath();root=parent.resolve(root.getFileName().toString()).normalize();
        if(root.toString().startsWith("\\\\")||Files.exists(root,LinkOption.NOFOLLOW_LINKS))
            throw invalid("隔离运行目录必须是尚不存在的本机目录；不会覆盖已有目录。");
        Files.createDirectory(root);secureNew(root); // Any partial preparation stays non-runnable: receipt is written last.
        for(Entry entry:build.files()){
            Path source=contained(build.root(),entry.path()),target=relative(root,entry.path());
            Files.createDirectories(target.getParent());
            if(!target.getParent().toRealPath().startsWith(root))throw invalid("运行目录出现链接。");
            Files.copy(source,target);secureNew(target);if(!digest(target).equals(entry.sha256()))throw invalid("复制后的运行文件哈希不匹配。");
        }
        String id=previous==null?UUID.randomUUID().toString():previous.id();Path cfg=root.resolve("config");Files.createDirectory(cfg);Files.createDirectory(cfg.resolve("keys"));
        Path config=cfg.resolve("sunshine.conf"),credentials=cfg.resolve("credentials.json"),secret=cfg.resolve("manager-admin.dpapi"),cert=cfg.resolve("keys/server.crt");
        writeNew(cfg.resolve("apps.json"),Json.stringify(Map.of("env",Map.of(),"apps",List.of(Map.of("name","Desktop","exclude-global-prep-cmd",true,"image-path","desktop.png")))).getBytes(StandardCharsets.UTF_8));
        if(previous==null){
            try(var seed=SunshineCredentials.generate(id,secrets)){
                writeNew(credentials,seed.credentialsJson());writeNew(secret,seed.protectedPassword());
            }
        }else{
            previous.revalidate();
            // Identity-bound DPAPI entropy is unchanged; no passwords are decrypted or regenerated.
            for(String name:List.of("credentials.json","manager-admin.dpapi","keys/server.crt","keys/server.key","sunshine-state.json","account-scope.txt")){
                Path source=previous.root().resolve("config").resolve(name);
                if(!Files.exists(source,LinkOption.NOFOLLOW_LINKS))continue;
                source=regular(source);
                Path target=cfg.resolve(name);
                Files.copy(source,target);secureNew(target);
                if(!digest(source).equals(digest(target)))throw invalid("迁移后的配对资料校验失败。");
            }
        }
        String body=configuration(cfg,bindAddress,port,id,targetSetting);
        writeNew(config,body.getBytes(StandardCharsets.UTF_8));
        var binary=SunshineExecutable.inspect(root.resolve("sunshine.exe"));
        var receipt=new LinkedHashMap<String,Object>();
        receipt.put("schema",1);receipt.put("id",id);receipt.put("sourceCommit",SOURCE_COMMIT);receipt.put("managedPatchId",PATCH_ID);receipt.put("managedPatchSha256",PATCH_SHA256);
        receipt.put("failClosedPatchId",GUARD_PATCH_ID);receipt.put("failClosedPatchSha256",build.runtime().guardSha());
        receipt.put("runtimePatches",build.runtime().patches());
        receipt.put("binarySha256",binary.sha256());receipt.put("configSha256",digest(config));receipt.put("credentialsSha256",digest(credentials));
        receipt.put("secretSha256",digest(secret));receipt.put("bindAddress",bindAddress);receipt.put("port",port);
        if (!displayTarget.isEmpty()) receipt.put("displayTarget",displayTarget);
        receipt.put("files",build.files().stream().map(e->Map.of("path",e.path(),"sha256",e.sha256())).toList());
        writeNew(root.resolve(RECEIPT),Json.stringify(receipt).getBytes(StandardCharsets.UTF_8));
        return load(root, reviewedRuntimes);
    }

    static Instance load(Path selected)throws IOException{
        return load(selected, REVIEWED_RUNTIMES);
    }

    static Instance load(Path selected, String reviewedRuntimeSha) throws IOException {
        return load(selected, List.of(guardedRuntime(reviewedRuntimeSha)));
    }

    private static Instance load(Path selected, List<ReviewedRuntime> reviewedRuntimes) throws IOException {
        if(selected==null||!selected.isAbsolute()||!Files.isDirectory(selected,LinkOption.NOFOLLOW_LINKS))throw invalid("隔离实例路径无效。");
        Path root=selected.toRealPath(); // Canonicalize 8.3 aliases once; every child must then be a regular non-link file.
        if(root.toString().startsWith("\\\\"))throw invalid("隔离实例必须位于本机目录。");
        byte[] receiptBytes=readReceipt(root.resolve(RECEIPT));
        Map<String,Object> receipt=Json.object(new String(receiptBytes,StandardCharsets.UTF_8));
        if(!Long.valueOf(1).equals(receipt.get("schema"))||!SOURCE_COMMIT.equals(receipt.get("sourceCommit"))||!PATCH_ID.equals(receipt.get("managedPatchId"))||!PATCH_SHA256.equals(receipt.get("managedPatchSha256"))
                ||!GUARD_PATCH_ID.equals(receipt.get("failClosedPatchId")))throw invalid("实例缺少已审核的受控启动信息。");
        String id=field(receipt,"id");SunshineCredentials.binding(id);
        String bind=field(receipt,"bindAddress");validateBind(bind);
        if(!(receipt.get("port") instanceof Long value)||value<1029||value>65514)throw invalid("实例端口无效。");
        var binary=SunshineExecutable.inspect(root.resolve("sunshine.exe"));
        if(!binary.sha256().equals(field(receipt,"binarySha256")))throw invalid("实例程序与批准记录不匹配。");
        if(!(receipt.get("files") instanceof List<?> files)||files.isEmpty()||files.size()>4096)throw invalid("实例文件记录缺失。");
        var entries=new ArrayList<Entry>();var seen=new HashSet<String>();
        for(Object file:files){
            if(!(file instanceof Map<?,?> row)||!(row.get("path") instanceof String path)||!(row.get("sha256") instanceof String hash)||!hash.matches("[0-9a-f]{64}"))throw invalid("实例文件记录无效。");
            contained(root,path);if(!seen.add(path.toLowerCase(java.util.Locale.ROOT)))throw invalid("重复运行文件。");entries.add(new Entry(path,hash));
        }
        ReviewedRuntime runtime = requireReviewedRuntime(entries, reviewedRuntimes);
        boolean priorReceipt = GUARD_PATCH_SHA256.equals(runtime.guardSha()) && !receipt.containsKey("runtimePatches");
        if (!runtime.guardSha().equals(receipt.get("failClosedPatchSha256"))
                || (!priorReceipt && !runtime.patches().equals(receipt.get("runtimePatches")))) {
            throw invalid("实例记录的运行时补丁与已审核的构建不匹配。");
        }
        String displayTarget=receipt.containsKey("displayTarget")?field(receipt,"displayTarget"):"";
        String physicalFallback=receipt.containsKey("physicalFallback")?field(receipt,"physicalFallback"):"";
        if(!physicalFallback.isEmpty()){
            if(!VirtualDisplayBinding.isVirtual(displayTarget)||VirtualDisplayBinding.isVirtual(physicalFallback))
                throw invalid("超级屏的原显示源记录无效。");
            checkDisplayCapability(runtime,physicalFallback);
            displayTargetSetting(physicalFallback);
        }
        String revision=receipt.containsKey("displayRevision")?field(receipt,"displayRevision"):null;
        if(revision!=null&&!revision.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw invalid("显示源配置版本无效。");
        if(revision!=null&&!runtime.supports(DISPLAY_PATCH_ID))throw invalid("实例不支持切换显示源。");
        checkDisplayCapability(runtime,displayTarget);
        boolean captureScope=!displayTarget.isEmpty()&&(!VirtualDisplayBinding.isVirtual(displayTarget)
                ||runtime.supports(VIRTUAL_PRIVACY_PATCH_ID));
        Path cfg=root.resolve("config");
        var instance=new Instance(id,root,binary,selectedConfigPath(cfg,revision),root.resolve("config/keys/server.crt"),
                root.resolve("config/manager-admin.dpapi"),bind,value.intValue(),field(receipt,"configSha256"),
                field(receipt,"credentialsSha256"),field(receipt,"secretSha256"),entries,displayTarget,physicalFallback,
                runtime.supports(DISPLAY_PATCH_ID),runtime.supports(CANVAS_PATCH_ID),runtime.supports(VIRTUAL_PATCH_ID),
                captureScope&&runtime.supports(CAPTURE_LEASE_PATCH_ID),
                captureScope&&runtime.supports(MANAGED_PRIVACY_PATCH_ID),runtime.supports(CANVAS_PICK_PATCH_ID),
                runtime.supports(DISPLAY_RECONNECT_PATCH_ID),sha256(receiptBytes));
        instance.revalidate();
        String conf=Files.readString(instance.config(),StandardCharsets.UTF_8);
        if(!conf.equals(selectedConfiguration(cfg,bind,value.intValue(),id,displayTargetSetting(displayTarget),revision)))
            throw invalid("实例配置不是当前受控模板，不会执行。");
        return instance;
    }

    private static ReviewedRuntime guardedRuntime(String digest) {
        return new ReviewedRuntime(digest, GUARD_PATCH_SHA256, List.of(
                Map.of("id", PATCH_ID, "sha256", PATCH_SHA256),
                Map.of("id", GUARD_PATCH_ID, "sha256", GUARD_PATCH_SHA256)));
    }

    private static ReviewedRuntime requireReviewedRuntime(List<Entry> files, List<ReviewedRuntime> reviewedRuntimes) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Entry entry : files.stream().sorted(Comparator.comparing(Entry::path)).toList()) {
                digest.update((entry.path() + "\t" + entry.sha256() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            String fingerprint = HexFormat.of().formatHex(digest.digest());
            for (ReviewedRuntime runtime : reviewedRuntimes) {
                if (runtime.digest().equals(fingerprint)) return runtime;
            }
            throw invalid("运行文件清单与启动器内已审核的构建摘要不一致。");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void validateRuntimeLayout(Path root, List<Entry> files) throws IOException {
        Set<Path> expected = new HashSet<>();
        for (Entry entry : files) expected.add(relative(root, entry.path()));
        expected.add(root.resolve(RECEIPT));
        Path configDirectory = root.resolve("config");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.toRealPath().equals(directory)) throw invalid("隔离实例含有链接目录。");
                return directory.equals(configDirectory) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!attributes.isRegularFile() || !expected.contains(file)) {
                    throw invalid("隔离实例含有清单以外的运行文件。");
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static String displayTargetSetting(String targetPath)throws IOException{
        if(targetPath.isEmpty())return "";
        if(VirtualDisplayBinding.isVirtual(targetPath))return VirtualDisplayBinding.parse(targetPath).setting();
        if(isCanvas(targetPath)){
            var paths=targetPath.substring(CANVAS_SELECTION_PREFIX.length()).split("\\|",-1);
            if(paths.length<2||paths.length>8)throw invalid("合并画面的显示器数量无效。");
            var encoded=new ArrayList<String>();
            String previous="";
            for(String path:paths){
                if(path.compareTo(previous)<=0)throw invalid("合并画面需要有序且独立的显示目标。");
                encoded.add(encodeDisplayPath(path));
                previous=path;
            }
            return "jrc-canvas:"+String.join("|",encoded);
        }
        return DISPLAY_TARGET_PREFIX+encodeDisplayPath(targetPath);
    }

    private static boolean isCanvas(String target){return target.startsWith(CANVAS_SELECTION_PREFIX);}

    static boolean containsCanvasDisplay(String canvas,String target){
        if(!isCanvas(canvas)||target.isEmpty())return false;
        for(String path:canvas.substring(CANVAS_SELECTION_PREFIX.length()).split("\\|",-1)){
            if(path.equals(target))return true;
        }
        return false;
    }

    private static void checkDisplayCapability(ReviewedRuntime runtime,String target)throws IOException{
        String requiredPatch=VirtualDisplayBinding.isVirtual(target)?VIRTUAL_PATCH_ID
                :isCanvas(target)?CANVAS_PATCH_ID:DISPLAY_PATCH_ID;
        if(!target.isEmpty()&&!runtime.supports(requiredPatch))
            throw invalid("受控构建不支持本实例选定的显示模式。");
    }

    private static String encodeDisplayPath(String targetPath)throws IOException{
        if(!targetPath.startsWith("\\\\?\\DISPLAY#")||targetPath.length()>=128
                ||targetPath.chars().anyMatch(c->c<33||c>126))throw invalid("显示器设备路径无效。");
        return HexFormat.of().formatHex(targetPath.getBytes(StandardCharsets.US_ASCII));
    }

    private static String configuration(Path cfg,String bind,int port,String id,String targetSetting)throws IOException{
        var values=new LinkedHashMap<String,String>();
        values.put("jrc_managed_mode","enabled");values.put("sunshine_name","JavaRemote Managed "+id.substring(0,8));
        values.put("bind_address",bind);values.put("address_family","ipv4");values.put("port",Integer.toString(port));
        values.put("origin_web_ui_allowed","pc");values.put("upnp","disabled");values.put("stream_audio","disabled");
        values.put("install_steam_audio_drivers","disabled");values.put("system_tray","disabled");values.put("dd_configuration_option","disabled");
        values.put("global_prep_cmd","[]");values.put("nvenc_opengl_vulkan_on_dxgi","disabled");values.put("nvenc_latency_over_power","disabled");
        values.put("file_apps",configPath(cfg.resolve("apps.json")));values.put("file_state",configPath(cfg.resolve("sunshine-state.json")));
        values.put("credentials_file",configPath(cfg.resolve("credentials.json")));values.put("pkey",configPath(cfg.resolve("keys/server.key")));
        values.put("cert",configPath(cfg.resolve("keys/server.crt")));values.put("log_path",configPath(cfg.resolve("sunshine.log")));
        if(!targetSetting.isEmpty())values.put("output_name",targetSetting);
        StringBuilder result=new StringBuilder("# JavaRemote owned managed instance; never reuse this file in an installed Sunshine.\n");
        for(var entry:values.entrySet())result.append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
        return result.toString();
    }

    private static Path selectedConfigPath(Path configDirectory,String revision){
        return configDirectory.resolve(revision==null?"sunshine.conf":"jrc-source-"+revision+".conf");
    }

    private static String selectedConfiguration(Path cfg,String bind,int port,String id,String targetSetting,String revision)throws IOException{
        String body=configuration(cfg,bind,port,id,targetSetting);
        return revision==null?body:body+"# JavaRemote display revision "+revision+'\n';
    }
    private static String configPath(Path path)throws IOException{return safeValue(path.toAbsolutePath().normalize().toString().replace('\\','/'));}
    private static String safeValue(String value)throws IOException{
        if(value.isBlank()||value.indexOf('#')>=0||value.chars().anyMatch(c->c<32||c==127))throw invalid("配置值含不支持的控制/注释字符。");return value;
    }
    private static void validateBind(String value)throws IOException{
        if(value==null||!value.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}"))throw invalid("只接受本机回环或Tailscale IPv4字面地址。");
        String[] bits=value.split("\\.");byte[] bytes=new byte[4];
        for(int i=0;i<4;i++){int n=Integer.parseInt(bits[i]);if(n>255)throw invalid("IPv4无效。");bytes[i]=(byte)n;}
        if(value.equals("127.0.0.1"))return;
        InetAddress address=InetAddress.getByAddress(bytes);
        NetworkInterface nic=NetworkInterface.getByInetAddress(address);
        if(!NativeVideoSdp.tailnet(address)||!DesktopLauncher.isActiveTailscaleInterface(nic))
            throw invalid("绑定必须属于本机当前启用的 Tailscale 网卡。");
    }
    private static Path relative(Path root,String name)throws IOException{
        if(name==null||name.isEmpty()||name.length()>240||name.indexOf('\\')>=0||name.indexOf(':')>=0||name.chars().anyMatch(c->c<32))throw invalid("相对运行路径无效。");
        Path p=Path.of(name);if(p.isAbsolute())throw invalid("运行路径不能是绝对地址。");
        for(Path part:p)if(part.toString().equals(".")||part.toString().equals(".."))throw invalid("运行路径不能跨目录。");
        Path target=root.resolve(p).normalize();if(!target.startsWith(root)||target.equals(root))throw invalid("运行路径越界。");return target;
    }
    private static Path contained(Path root,String name)throws IOException{return regular(relative(root,name));}
    private static Path regular(Path file)throws IOException{
        Path normalized=file.normalize();if(!Files.isRegularFile(normalized,LinkOption.NOFOLLOW_LINKS)||!normalized.toRealPath().equals(normalized))throw invalid("文件不存在或存在链接路径。");return normalized;
    }
    private static Map<String,Object> readObject(Path file,int limit)throws IOException{
        if(Files.size(file)>limit)throw invalid("元数据过大。");return Json.object(Files.readString(file,StandardCharsets.UTF_8));
    }
    private static byte[] readReceipt(Path file)throws IOException{
        try(var in=Files.newInputStream(regular(file))){
            byte[] bytes=in.readNBytes(256*1024+1);
            if(bytes.length>256*1024)throw invalid("元数据过大。");
            return bytes;
        }
    }
    private static void writeDurable(Path file,byte[] bytes)throws IOException{
        try(var channel=FileChannel.open(file,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            secureNew(file);
            var buffer=ByteBuffer.wrap(bytes);
            while(buffer.hasRemaining())channel.write(buffer);
            channel.force(true);
        }
    }
    private static String sha256(byte[] bytes){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static String field(Map<String,Object> data,String name)throws IOException{if(data.get(name) instanceof String s)return s;throw invalid("实例字段缺失。");}
    private static void writeNew(Path file,byte[] bytes)throws IOException{Files.write(file,bytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);secureNew(file);}
    static void secureNew(Path file)throws IOException{
        var acl=Files.getFileAttributeView(file,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if(acl!=null){
            var entry=AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(Files.getOwner(file,LinkOption.NOFOLLOW_LINKS))
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if(Files.isDirectory(file,LinkOption.NOFOLLOW_LINKS))entry.setFlags(AclEntryFlag.FILE_INHERIT,AclEntryFlag.DIRECTORY_INHERIT);
            acl.setAcl(List.of(entry.build()));return;
        }
        try{Files.setPosixFilePermissions(file,PosixFilePermissions.fromString(Files.isDirectory(file)?"rwx------":"rw-------"));}
        catch(UnsupportedOperationException unsupported){throw invalid("当前文件系统不能保护实例秘密，不会启动。");}
    }
    static String digest(Path file)throws IOException{
        try{var hash=MessageDigest.getInstance("SHA-256");try(InputStream in=Files.newInputStream(regular(file))){
            byte[] buffer=new byte[65536];long size=0;for(int n;(n=in.read(buffer))!=-1;){size+=n;if(size>512L*1024*1024)throw invalid("文件读取超限。");hash.update(buffer,0,n);}}
            return HexFormat.of().formatHex(hash.digest());
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static IOException invalid(String reason){return new IOException(reason);}
}
