package localremote;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.UIManager;
import javax.swing.WindowConstants;

/** Interactive, private-only launcher. Opening the window never starts a listener. */
public final class DesktopLauncher {
    private static final int PORT = 17880;
    private static final int FPS = 8;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String NO_TAILSCALE = "未检测到唯一的 Tailscale IPv4；请连接 Tailscale 后重试，或选用本机演示。";
    private static final Pattern TAILSCALE_NAME = Pattern.compile("tailscale(?:[0-9]+|[ _-].*)?", Pattern.CASE_INSENSITIVE);

    private final JFrame window = new JFrame("Java Remote");
    private final JTextField phone = new JTextField(24);
    private final JPasswordField password = new JPasswordField(24);
    private final JPasswordField confirmation = new JPasswordField(24);
    private final JCheckBox demo = new JCheckBox("本机演示（仅回环地址，不采集或操作桌面）");
    private final JCheckBox compatibleCapture = new JCheckBox("兼容抓屏（GDI / Robot，可能闪烁）");
    private final JCheckBox allowPrivacy = new JCheckBox("允许已登录的控制端开启隐私屏");
    private final JLabel profileHint = new JLabel("正在读取本机凭据…");
    private final JPanel credentials = new JPanel(new BorderLayout());
    private final JPanel firstRunForm = new JPanel(new GridBagLayout());
    private final JLabel address = new JLabel("正在检测 Tailscale…");
    private final JTextField url = new JTextField(24);
    private final JTextArea status = new JTextArea(2, 32);
    private final JButton detect = new JButton("重新检测");
    private final JButton changePasswordButton = new JButton("修改密码");
    private final JButton privacyProbeButton = new JButton("防窥自检");
    private final JButton sunshineButton = new JButton("受控Sunshine…");
    private final JButton nativeVideoButton = new JButton("原生视频自检");
    private final JLabel nativeVideoState = new JLabel("启动私网远控后可用");
    private final javax.swing.Timer nativeVideoRefresh = new javax.swing.Timer(500, event -> refreshNativeVideo());
    private final JButton start = new JButton("启动");
    private final JButton stop = new JButton("停止");
    private final JButton copy = new JButton("复制网址");

    // The EDT owns service lifecycle; the local probe child coordinates closure with its SwingWorker.
    private volatile Process privacyProbeProcess;
    private Path profilePath;
    private LoginProfile profile;
    private RemoteServer server;
    private boolean busy;
    private volatile boolean closing;

    public static void main(String[] args) {
        if(args.length==1&&"--workbench-local-access".equals(args[0])){
            WorkbenchLocalAccess.run();
            return;
        }
        if (args.length > 0 && (VirtualDisplayBroker.OPTION.equals(args[0]) || VirtualDisplayBroker.STAGE_OPTION.equals(args[0]))) {
            System.exit(VirtualDisplayBroker.runHelper(args));
            return;
        }
        if (args.length == 1 && "--tailscale-status".equals(args[0])) {
            System.out.println(TailscaleStatus.detect().json());
            return;
        }
        if (args.length == 1 && "--verify-runtime".equals(args[0])) {
            System.exit(verifyRuntime() ? 0 : 1);
            return;
        }
        final SunshineRecovery.Resume resume;
        if (args.length > 0 && SunshineRecovery.RESUME_OPTION.equals(args[0])) {
            try {
                if (args.length != 3) throw new IOException("恢复参数无效。");
                resume = SunshineRecovery.accept(args[1], args[2]);
            } catch (IOException | RuntimeException refused) {
                System.exit(1);
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                System.exit(1);
                return;
            }
        } else {
            resume = null;
        }
        boolean hostMode=args.length==1&&"--host".equals(args[0]);
        boolean legacyMode=args.length==1&&"--legacy-launcher".equals(args[0]);
        if(resume==null&&!hostMode&&!legacyMode){
            try{
                launchWorkbench();
            }catch(IOException failure){
                JOptionPane.showMessageDialog(null,failure.getMessage(),"JavaRemote",JOptionPane.ERROR_MESSAGE);
            }
            return;
        }
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException ignored) {
                // Keep Swing's default look and feel.
            }
            if(hostMode){
                new SunshineManagedDialog((java.awt.Frame)null).setVisible(true);
                return;
            }
            DesktopLauncher launcher = new DesktopLauncher();
            launcher.loadProfile();
            launcher.window.setVisible(true);
            if (resume != null) {
                var dialog = new SunshineManagedDialog(launcher.window);
                dialog.restore(resume);
                dialog.setVisible(true);
            }
        });
    }

    private static void launchWorkbench()throws IOException{
        Path application=SunshineRecovery.AppImage.locate().launcher().getParent();
        Path client=application.resolve("Client/JavaRemoteClient.exe");
        if(!Files.isRegularFile(client))client=application.getParent().resolve("Client/JavaRemoteClient.exe");
        if(!Files.isRegularFile(client))throw new IOException("工作台文件缺失，请使用完整应用包，或运行 build-app.ps1 构建。");
        new ProcessBuilder(client.toString()).directory(client.getParent().toFile()).start();
    }

    private DesktopLauncher() {
        window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        window.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) { closeWindow(); }
        });

        url.setEditable(false);
        status.setEditable(false);
        status.setFocusable(false);
        status.setOpaque(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        status.setFont(profileHint.getFont());

        JPanel content = new JPanel(new GridBagLayout());
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        addWide(content, 0, new JLabel("仅使用已有的 Tailscale 私网，不开放公网入口。"));
        addField(firstRunForm, 0, "手机号", phone);
        addField(firstRunForm, 1, "独立密码", password);
        addField(firstRunForm, 2, "确认密码", confirmation);
        credentials.add(profileHint);
        addWide(content, 1, credentials);
        addWide(content, 2, demo);
        compatibleCapture.setToolTipText("默认使用 DXGI，不自动回退。只有 DXGI 不兼容时才勾选。");
        addField(content, 3, "采集方式", compatibleCapture);
        allowPrivacy.setToolTipText("启动前后都能修改。勾选只授权，不自动开隐私；取消会退出隐私。仅限 DXGI 与单屏或双扩展物理屏。紧急键 Ctrl+Alt+Shift+F9。");
        addField(content, 4, "隐私屏", allowPrivacy);
        addWide(content, 5, withButton(address, detect));
        addField(content, 6, "访问网址", withButton(url, copy)).setLabelFor(url);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        changePasswordButton.setVisible(false);
        privacyProbeButton.setToolTipText("本机 GDI 遮罩自检，不开启远程防窥，也不验证 DXGI 隐私功能");
        actions.add(privacyProbeButton);
        sunshineButton.setToolTipText("实验：只运行带受审核补丁的独立Sunshine构建；不接管已安装服务、Tailscale或驱动。");
        actions.add(sunshineButton);
        actions.add(changePasswordButton);
        actions.add(start);
        actions.add(stop);
        JPanel nativeVideoPanel = new JPanel(new BorderLayout(8, 0));
        nativeVideoPanel.add(nativeVideoButton, BorderLayout.LINE_START);
        nativeVideoPanel.add(nativeVideoState, BorderLayout.CENTER);
        nativeVideoButton.setToolTipText("只向输入一次性码的私网浏览器发送合成视频，不采桌面或声音。");
        addWide(content, 7, nativeVideoPanel);
        addWide(content, 8, actions);
        addWide(content, 9, status);
        window.setContentPane(content);
        window.pack();
        window.setMinimumSize(window.getSize());
        window.setLocationByPlatform(true);

        detect.addActionListener(event -> detectAgain());
        demo.addActionListener(event -> updateControls());
        compatibleCapture.addActionListener(event -> updateControls());
        allowPrivacy.addActionListener(event -> updatePrivacyPermission());
        privacyProbeButton.addActionListener(event -> runPrivacyProbe());
        sunshineButton.addActionListener(event -> {
            if (!busy && !closing && server == null) new SunshineManagedDialog(window).setVisible(true);
        });
        nativeVideoButton.addActionListener(event -> toggleNativeVideo());
        changePasswordButton.addActionListener(event -> changePassword());
        start.addActionListener(event -> startFromSettings());
        stop.addActionListener(event -> stopServer());
        copy.addActionListener(event -> copyUrl());
    }

    private static JPanel withButton(java.awt.Component field, JButton button) {
        JPanel row = new JPanel(new BorderLayout(6, 0));
        row.add(field, BorderLayout.CENTER);
        row.add(button, BorderLayout.LINE_END);
        return row;
    }

    private static JLabel addField(JPanel panel, int row, String text, java.awt.Component field) {
        JLabel label = new JLabel(text);
        label.setLabelFor(field);
        panel.add(label, cell(0, row, 1, 0));
        panel.add(field, cell(1, row, 1, 1));
        return label;
    }

    private static void addWide(JPanel panel, int row, java.awt.Component field) {
        panel.add(field, cell(0, row, 2, 1));
    }

    private static GridBagConstraints cell(int x, int y, int span, double weight) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y;
        c.gridwidth = span;
        c.weightx = weight;
        c.anchor = GridBagConstraints.LINE_START;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.insets = new Insets(3, 3, 3, 3);
        return c;
    }

    private record InitialSettings(Path path, LoginProfile profile, TailscaleStatus.Result tailscale) { }
    private record Launch(RemoteServer server, String bind, String message) { }

    private void loadProfile() {
        begin("正在读取设置…");
        offEdt(() -> {
            Path path = LoginProfile.defaultPath();
            LoginProfile saved = Files.notExists(path, LinkOption.NOFOLLOW_LINKS) ? null : LoginProfile.load(path);
            return new InitialSettings(path, saved, TailscaleStatus.detect());
        }, settings -> {
            profilePath = settings.path();
            showProfile(settings.profile());
            showTailscale(settings.tailscale());
            finish(profile == null ? "首次使用：请设置手机号及独立密码。" : "已保存登录设置，直接点击「启动」。");
        }, error -> {
            profileHint.setText("无法读取本机凭据，未修改原有文件。");
            showAddress(null);
            finish("请检查本机凭据文件后重新打开程序。");
        });
    }

    private void showProfile(LoginProfile saved) {
        profile = saved;
        java.awt.Component view = saved == null ? firstRunForm : profileHint;
        profileHint.setText("已保存登录设置 · 启动无需输入密码");
        start.setText(saved == null ? "保存并启动" : "启动");
        changePasswordButton.setVisible(saved != null);
        if (saved != null) phone.setText("");
        if (view.getParent() != credentials) {
            credentials.removeAll();
            credentials.add(view);
            window.setMinimumSize(null);
            window.pack();
            window.setMinimumSize(window.getSize());
        }
    }

    private void detectAgain() {
        if (busy || closing || server != null) return;
        begin("正在检测 Tailscale…");
        offEdt(TailscaleStatus::detect, result -> {
            showTailscale(result);
            finish(result.state() == TailscaleStatus.State.LOGIN_REQUIRED ? "请在 Tailscale 中登录后重新检测。" : "");
        }, error -> {
            address.setText("Tailscale · 状态未知");
            finish("");
        });
    }

    private void showTailscale(TailscaleStatus.Result result) {
        address.setText("Tailscale · " + result.label());
    }

    private void showAddress(String bind) {
        address.setText(bind == null ? "Tailscale IPv4：未检测到唯一地址" : "Tailscale IPv4：" + bind);
    }

    private void startFromSettings() {
        if (busy || closing || server != null || profilePath == null) return;
        if (profile != null) {
            startServer(); // Read and reuse the saved profile, without ever creating a new pairing generation.
            return;
        }
        String identity = phone.getText();
        char[] entered = password.getPassword();
        char[] repeated = confirmation.getPassword();
        clearPasswordFields();
        boolean confirmed = Arrays.equals(entered, repeated);
        Arrays.fill(repeated, '\0');
        if (!confirmed) {
            Arrays.fill(entered, '\0');
            status.setText("两次输入的密码不一致，请重新输入。");
            password.requestFocusInWindow();
            return;
        }
        if (entered.length == 0) {
            status.setText("请设置并确认独立密码。");
            password.requestFocusInWindow();
            return;
        }

        Path path = profilePath;
        begin("正在保存本机凭据…");
        offEdt(() -> {
            LoginProfile replacement;
            try {
                replacement = LoginProfile.create(identity, entered);
            } finally {
                Arrays.fill(entered, '\0');
            }
            replacement.save(path);
            return replacement;
        }, replacement -> {
            showProfile(replacement);
            if (!closing) startServer();
            else finish("本机凭据已保存；尚未启动。");
        }, error -> finish(error instanceof IllegalArgumentException
                ? "手机号须为 8–15 位数字（可选 +）；密码须为 8–128 个字符且不能等于手机号。"
                : "无法保存本机凭据；未启动服务。"));
    }

    private void changePassword() {
        if (busy || closing || server != null || profile == null || profilePath == null) return;
        JPasswordField currentField = new JPasswordField(20);
        JPasswordField replacementField = new JPasswordField(20);
        JPasswordField confirmField = new JPasswordField(20);
        JPanel form = new JPanel(new GridBagLayout());
        addField(form, 0, "当前密码", currentField);
        addField(form, 1, "新密码", replacementField);
        addField(form, 2, "确认新密码", confirmField);
        addWide(form, 3, new JLabel("修改后，已配对的浏览器需要重新登录一次。"));
        int choice = JOptionPane.showConfirmDialog(window, form, "修改密码",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            currentField.setText("");
            replacementField.setText("");
            confirmField.setText("");
            return;
        }
        char[] current = currentField.getPassword();
        char[] replacement = replacementField.getPassword();
        char[] confirmation = confirmField.getPassword();
        currentField.setText("");
        replacementField.setText("");
        confirmField.setText("");
        boolean confirmed = Arrays.equals(replacement, confirmation);
        Arrays.fill(confirmation, '\0');
        if (!confirmed) {
            Arrays.fill(current, '\0');
            Arrays.fill(replacement, '\0');
            status.setText("两次新密码不一致，未保存。");
            return;
        }
        Path path = profilePath;
        begin("正在修改本机密码…");
        offEdt(() -> {
            try {
                LoginProfile updated = LoginProfile.load(path).withNewPassword(current, replacement);
                updated.save(path);
                return updated;
            } finally {
                Arrays.fill(current, '\0');
                Arrays.fill(replacement, '\0');
            }
        }, updated -> {
            showProfile(updated);
            finish("密码已修改。点击「启动」后，iPad 需用新密码登录一次。");
        }, error -> finish(error instanceof IllegalArgumentException ? error.getMessage() : "无法保存新密码，请重试。"));
    }

    private void startServer() {
        boolean synthetic = demo.isSelected();
        CaptureMode mode = compatibleCapture.isSelected() ? CaptureMode.COMPATIBILITY : CaptureMode.DXGI;
        boolean privacyAllowed = !synthetic && mode == CaptureMode.DXGI && allowPrivacy.isSelected();
        Path path = profilePath;
        begin("正在启动…");
        offEdt(() -> {
            // Enumerate again on each Start; never bind to a stale address or another adapter.
            String bind = synthetic ? LOOPBACK : findTailscaleAddress();
            if (bind == null) return new Launch(null, null, NO_TAILSCALE);
            if (closing) return new Launch(null, bind, "");
            try {
                RemoteServer started = RemoteServer.startPrivate(bind, PORT, FPS, synthetic, LoginProfile.load(path), mode, privacyAllowed);
                String selected = mode == CaptureMode.DXGI ? "DXGI" : "兼容抓屏";
                return new Launch(started, bind, synthetic ? "本机演示已就绪；没有采集桌面。"
                        : selected + " 已就绪；认证的浏览器连接时才采集桌面。"
                            + (started.supportsLivePrivacy() ? " 可随时改隐私屏授权；本机紧急键 Ctrl+Alt+Shift+F9。" : ""));
            } catch (BindException ignored) {
                return new Launch(null, bind, "无法绑定端口 " + PORT + "；请检查是否已有实例运行以及 Tailscale 是否在线。");
            }
        }, launch -> {
            if (!synthetic) showAddress(launch.bind());
            server = launch.server();
            if (server != null && !closing) {
                url.setText("http://" + launch.bind() + ":" + PORT + "/");
                if (server.nativeVideoCheck() != null) nativeVideoRefresh.start();
            }
            finish(launch.message());
        }, error -> finish("启动失败；请检查网络和端口后重试。"));
    }

    private void updatePrivacyPermission() {
        RemoteServer running = server;
        if (busy || closing || running == null || !running.supportsLivePrivacy()) return;
        boolean allowed = allowPrivacy.isSelected();
        begin("正在更新隐私屏授权…");
        offEdt(() -> running.setHostPrivacyAllowed(allowed), value -> {
            if (allowed && Boolean.TRUE.equals(value.get("allowed"))) {
                finish("已授权。请在 iPad 的「更多 → 隐私屏」按需开启；不会自动黑屏。");
            } else if (allowed) {
                allowPrivacy.setSelected(false);
                finish("本机紧急退出后已锁定隐私屏。需要时可停止并重新启动远控。");
            } else if ("stopping".equals(value.get("state"))) {
                finish("已撤销隐私屏授权，正在恢复本机画面；远控服务保持运行。");
            } else {
                finish("已撤销隐私屏授权；远控服务保持运行。");
            }
        }, error -> {
            allowPrivacy.setSelected(!allowed);
            finish("未能确认隐私屏授权已修改，请重试。");
        });
    }

    private void toggleNativeVideo() {
        if (busy || closing || server == null || server.nativeVideoCheck() == null) return;
        NativeVideoCheck probe = server.nativeVideoCheck();
        var current = probe.localView();
        if (current.code() != null || current.active()) {
            probe.stopLocal();
            refreshNativeVideo();
            return;
        }
        if (probe.arm() == null) {
            status.setText("上一轮原生发送端正在退出，请稍后点击重试。");
            return;
        }
        status.setText("iPad：打开原网址「更多 → 原生视频自检」，输入一次性码后点「开始接收」。");
        refreshNativeVideo();
    }

    private void refreshNativeVideo() {
        NativeVideoCheck probe = server == null ? null : server.nativeVideoCheck();
        nativeVideoButton.setEnabled(!busy && !closing && probe != null);
        var current = probe == null ? null : probe.localView();
        boolean active = current != null && (current.code() != null || current.active());
        nativeVideoButton.setText(active ? "停止视频自检" : "原生视频自检");
        if (current == null) {
            nativeVideoState.setText(server == null ? "启动私网远控后可用" : "包内无发送端，或当前是本机演示");
        } else if (current.code() != null) {
            nativeVideoState.setText("一次性码：" + current.code() + "（剩 " + current.seconds() + " 秒）");
        } else {
            String counters = " · 编码 " + current.encoded() + " / 交给发送器 " + current.submitted() + " 帧";
            nativeVideoState.setText(switch (current.state()) {
                case "starting" -> "正在启动无声测试发送端…";
                case "connecting" -> "等待 iPad 媒体连接…";
                case "connected" -> "媒体已连接" + counters;
                case "disconnected" -> "媒体连接中断" + counters;
                case "finished" -> "自检已结束" + counters;
                case "failed" -> "自检未完成，请查看 iPad 的诊断";
                default -> "仅发送合成动画，不抓桌面";
            });
        }
    }

    private void stopServer() {
        if (busy || server == null) return;
        RemoteServer running = server;
        url.setText("");
        begin("正在停止…");
        offEdt(() -> {
            running.close();
            return null;
        }, ignored -> {
            server = null;
            nativeVideoRefresh.stop();
            finish("已停止。");
        }, error -> {
            // Keep the instance and Stop action available instead of claiming it stopped.
            closing = false;
            finish("未能确认服务已停止；请再次点击「停止」。");
        });
    }

    private void runPrivacyProbe() {
        if (busy || closing || server != null) return;
        begin("防窥自检已打开；请按测试窗口提示操作。");
        offEdt(() -> {
            if (closing) return 0;
            String java = Path.of(System.getProperty("java.home"), "bin", "javaw.exe").toString();
            Process child = new ProcessBuilder(java, "-Dfile.encoding=UTF-8", "-Dsun.java2d.uiScale=1.0",
                    "-cp", System.getProperty("java.class.path"), "localremote.PrivacyProbe")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            privacyProbeProcess = child;
            try {
                if (closing) return 0;
                return child.waitFor(2, TimeUnit.MINUTES) ? child.exitValue() : -1;
            } finally {
                if (child.isAlive()) child.destroyForcibly();
                privacyProbeProcess = null;
            }
        }, code -> finish(code == 0 ? "防窥自检已关闭；结果以测试窗口显示为准。"
                : code == -1 ? "防窥自检超时，已关闭。" : "防窥自检未正常退出。"),
                error -> finish("无法打开本机防窥自检；请检查便携包是否完整。"));
    }

    private void closeWindow() {
        closing = true;
        Process child = privacyProbeProcess;
        if (child != null && child.isAlive()) child.destroyForcibly();
        clearPasswordFields();
        if (busy) {
            status.setText("正在退出，等待当前操作完成…");
            updateControls();
        } else {
            finish("");
        }
    }

    private void clearPasswordFields() {
        password.setText("");
        confirmation.setText("");
    }

    private void copyUrl() {
        String value = url.getText();
        if (busy || closing || server == null || value.isEmpty()) return;
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(value), null);
            status.setText("已复制访问网址（不含凭据）。");
        } catch (IllegalStateException | SecurityException ignored) {
            status.setText("剪贴板不可用；可选中网址后手动复制。");
        }
    }

    private void begin(String message) {
        busy = true;
        status.setText(message);
        updateControls();
    }

    private void finish(String message) {
        busy = false;
        if (closing) {
            if (server == null) window.dispose();
            else stopServer();
            return;
        }
        status.setText(message);
        updateControls();
    }

    private void updateControls() {
        boolean idle = !busy && !closing;
        boolean stopped = idle && server == null;
        boolean ready = stopped && profilePath != null;
        boolean setup = ready && profile == null;
        phone.setEnabled(setup);
        password.setEnabled(setup);
        confirmation.setEnabled(setup);
        demo.setEnabled(stopped);
        compatibleCapture.setEnabled(stopped && !demo.isSelected());
        allowPrivacy.setEnabled(idle && (server == null
                ? !demo.isSelected() && !compatibleCapture.isSelected() : server.supportsLivePrivacy()));
        detect.setEnabled(stopped);
        privacyProbeButton.setEnabled(stopped);
        sunshineButton.setEnabled(stopped);
        changePasswordButton.setEnabled(ready && profile != null);
        changePasswordButton.setToolTipText(server != null ? "请先停止远控，再修改密码" : null);
        start.setEnabled(ready);
        stop.setEnabled(idle && server != null);
        copy.setEnabled(idle && server != null && !url.getText().isEmpty());
        refreshNativeVideo();
    }

    static <T> void offEdt(Callable<T> work, Consumer<T> success, Consumer<Throwable> failure) {
        new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception { return work.call(); }
            @Override protected void done() {
                T result;
                try {
                    result = get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    failure.accept(ex);
                    return;
                } catch (ExecutionException ex) {
                    failure.accept(ex.getCause());
                    return;
                }
                success.accept(result);
            }
        }.execute();
    }

    static String findTailscaleAddress() {
        try {
            String result = null;
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nic = interfaces.nextElement();
                if (!isActiveTailscaleInterface(nic)) continue;
                for (Enumeration<InetAddress> candidates = nic.getInetAddresses(); candidates.hasMoreElements();) {
                    InetAddress candidate = candidates.nextElement();
                    if (!(candidate instanceof Inet4Address)) continue;
                    byte[] bytes = candidate.getAddress();
                    if ((bytes[0] & 255) != 100 || (bytes[1] & 0xc0) != 64) continue;
                    String numeric = candidate.getHostAddress();
                    if (result != null && !result.equals(numeric)) return null;
                    result = numeric;
                }
            }
            return result;
        } catch (SocketException | SecurityException ignored) {
            return null;
        }
    }

    static boolean isActiveTailscaleInterface(NetworkInterface nic) throws SocketException {
        return nic != null && (isTailscale(nic.getName()) || isTailscale(nic.getDisplayName()))
                && nic.isUp() && !nic.isLoopback();
    }

    private static boolean isTailscale(String name) {
        return name != null && TAILSCALE_NAME.matcher(name).matches();
    }

    /** Opt-in packaging smoke check: no window, profile IO, network listener or real capture. */
    private static boolean verifyRuntime() {
        try (WorkerBridge worker = new WorkerBridge(FPS, true)) {
            worker.requestCapture(true); // This check intentionally requests only the synthetic source.
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            do {
                if (worker.healthy()) return DxgiDesktopCapture.syntheticPixelCheck() && PrivacyGuard.syntheticLayoutCheck();
                Thread.sleep(50);
            } while (System.nanoTime() - deadline < 0);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError ignored) {
            // Report only via the exit code.
        }
        return false;
    }
}
