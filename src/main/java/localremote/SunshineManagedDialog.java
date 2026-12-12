package localremote;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.Frame;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Local-only entry for the reviewed managed Sunshine runtime. Every privileged action is an explicit click. */
final class SunshineManagedDialog extends JDialog {
    private final SunshineBackend backend=new SunshineBackend();
    private final SunshinePrivacy privacy=new SunshinePrivacy(backend);
    private final JLabel buildLabel=new JLabel("未选择受控构建清单");
    private final JLabel instanceLabel=new JLabel("未创建或载入隔离实例");
    private final JLabel statusLabel=new JLabel("未配置");
    private final JLabel networkLabel=new JLabel("Tailscale · 正在检测");
    private final JButton detectNetwork=new JButton("重新检测");
    private final JButton useTailnetAddress=new JButton("使用此地址");
    private final JCheckBox consent=new JCheckBox("我了解：启动会初始化显示捕获与编码器探测，不只是监听端口");
    private final JCheckBox recoverAfterCrash=new JCheckBox("异常退出后恢复当前实例");
    private final JLabel recoveryStatus=new JLabel("恢复未启用");
    private final JButton disarmRecovery=new JButton("停用恢复");
    private final JLabel privacyStatus=new JLabel();
    private final JButton authorizePrivacy=new JButton("允许本次串流防窥");
    private final JButton revokePrivacy=new JButton("撤销并恢复显示");
    private final JPanel privacyRow=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
    private final JTextField bind=new JTextField("127.0.0.1",16);
    private final JTextField port=new JTextField("47989",6);
    private final JButton chooseBuild=new JButton("1 选择受控构建清单…");
    private final JButton create=new JButton("2 创建隔离实例…");
    private final JButton load=new JButton("载入已有实例…");
    private final JButton switchDisplay=new JButton("切换显示源…");
    private final JButton virtualScreen=new JButton("创建超级屏…");
    private final JButton verify=new JButton("3 核验接口");
    private final JButton start=new JButton("4 启动实例");
    private final JButton stop=new JButton("请求停止");
    private final JButton force=new JButton("强制停止");
    private final JButton devices=new JButton("配对设备…");
    private final JButton displays=new JButton("检测显示器");
    private final JButton close=new JButton("关闭");
    private final Timer timer=new Timer(500,event->refresh());
    private SunshineManagedProfile.Build build;
    private SunshineManagedProfile.Instance instance;
    private boolean busy;
    private long lastProbe;
    private long lastCaptureProbe;
    private SunshineBackend.CanvasPick lastCanvasPick;
    private long lastCanvasTopologyProbe;
    private boolean checkingCanvasTopology;
    private SunshineDisplaySwitch.CanvasLoss observedCanvasLoss, attemptedCanvasLoss;
    private String tailnetAddress;
    private SunshineDevicesDialog devicesDialog;
    private SunshineRecovery recovery;
    private VirtualDisplayBroker virtualDisplay;
    private boolean virtualCleanupAttempted;

    SunshineManagedDialog(Frame owner){
        super(owner,"受控 Sunshine 后端（实验）",true);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new java.awt.event.WindowAdapter(){
            @Override public void windowClosing(java.awt.event.WindowEvent event){closing();}
        });
        JPanel content=new JPanel(new GridBagLayout());
        content.setBorder(new EmptyBorder(12,14,12,14));
        JLabel intro=new JLabel("<html><b>请按 1→2→3→4 启动隔离实例。</b><br/>启动器核对已审核的运行文件及受控配置后，再执行能力检查。<br/>本页显示管理接口和配对设备状态。</html>");
        add(content,0,0,intro,2);
        add(content,0,1,buildLabel,2);
        JPanel instanceActions=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
        instanceActions.add(chooseBuild);instanceActions.add(create);instanceActions.add(load);instanceActions.add(switchDisplay);
        instanceActions.add(virtualScreen);
        add(content,0,2,instanceActions,2);
        add(content,0,3,instanceLabel,2);
        JPanel bindRow=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
        bindRow.add(new JLabel("媒体绑定地址"));bindRow.add(bind);bindRow.add(new JLabel("基准端口"));bindRow.add(port);
        bindRow.add(new JLabel("创建实例时使用；管理接口固定为 127.0.0.1:+1"));
        add(content,0,4,bindRow,2);
        JPanel networkRow=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
        networkRow.add(networkLabel);networkRow.add(detectNetwork);networkRow.add(useTailnetAddress);
        add(content,0,5,networkRow,2);
        add(content,0,6,consent,2);
        JPanel recoveryRow=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
        recoverAfterCrash.setToolTipText("由同一 Windows 登录会话中的独立守护恢复。主动停止会撤销本次授权。");
        recoveryRow.add(recoverAfterCrash);recoveryRow.add(recoveryStatus);recoveryRow.add(disarmRecovery);
        add(content,0,7,recoveryRow,2);
        authorizePrivacy.setToolTipText("仅授权当前配对会话。控制端按 F7 才会开始校验并显示本机遮罩。");
        privacyRow.add(authorizePrivacy);privacyRow.add(revokePrivacy);privacyRow.add(privacyStatus);
        privacyRow.setVisible(false);
        add(content,0,8,privacyRow,2);
        JPanel actions=new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT,6,0));
        actions.add(verify);actions.add(start);actions.add(stop);actions.add(force);actions.add(devices);actions.add(displays);actions.add(close);
        add(content,0,9,actions,2);
        statusLabel.setVerticalAlignment(SwingConstants.TOP);
        add(content,0,10,statusLabel,2);
        setContentPane(content);pack();setMinimumSize(getSize());setLocationRelativeTo(owner);
        chooseBuild.addActionListener(e->chooseBuild());
        create.addActionListener(e->createInstance());
        load.addActionListener(e->loadInstance());
        switchDisplay.addActionListener(e->switchDisplay());
        virtualScreen.addActionListener(e->toggleVirtualScreen());
        verify.addActionListener(e->verifyInterface());
        start.addActionListener(e->startInstance());
        stop.addActionListener(e->stopInstance());
        force.addActionListener(e->forceStop());
        devices.addActionListener(e->showDevices());
        displays.addActionListener(e->inspectDisplays());
        close.addActionListener(e->closing());
        consent.addActionListener(e->refresh());
        disarmRecovery.addActionListener(e->disarmWhileRunning());
        authorizePrivacy.addActionListener(e->{privacy.authorize();refresh();});
        revokePrivacy.addActionListener(e->{privacy.revoke();refresh();});
        detectNetwork.addActionListener(e->refreshNetwork());
        useTailnetAddress.addActionListener(e->{if(tailnetAddress!=null&&bind.isEnabled())bind.setText(tailnetAddress);});
        timer.start();refresh();refreshNetwork();
    }

    void restore(SunshineRecovery.Resume resume) {
        instance=resume.instance();
        recovery=resume.recovery();
        bind.setText(instance.bindAddress());
        port.setText(Integer.toString(instance.port()));
        consent.setSelected(true);
        recoverAfterCrash.setSelected(true);
        showInstance(instance,"正在恢复原受控实例…");
        busy=true;
        statusLabel.setText("正在恢复原受控实例…");
        refresh();
        DesktopLauncher.offEdt(() -> SunshineRecovery.restore(backend, resume), restored -> {
            busy=false;
            lastProbe=System.nanoTime();
            refresh();
        }, failure -> System.exit(1)); // The independent guard owns the bounded retry.
    }

    private void inspectDisplays() {
        displays.setEnabled(false);
        record Report(List<Win32DisplayTopology.Output> outputs, String topologyError, VirtualDisplayStatus.State device,
                      VirtualDisplayPackage.State driver) { }
        DesktopLauncher.offEdt(() -> {
            var device = VirtualDisplayStatus.detect();
            var driver = VirtualDisplayPackage.detect();
            try {
                return new Report(Win32DisplayTopology.inspectWithAdapters(), "", device, driver);
            } catch (IOException failure) {
                return new Report(List.of(), "当前会话中无法确认活动显示器。", device, driver);
            }
        }, report -> {
            displays.setEnabled(true);
            if (!isDisplayable()) return;
            StringBuilder result = new StringBuilder(report.driver().label).append("\n")
                    .append(report.device().label).append("\n\n");
            result.append(report.topologyError());
            for (var output : report.outputs()) {
                var screen = output.desktop();
                String type = switch (output.kind()) {
                    case PHYSICAL -> "物理屏";
                    case VIRTUAL -> "虚拟屏";
                    case UNKNOWN -> "类型未确认";
                };
                result.append(screen.deviceName()).append("   ").append(type);
                if (screen.primary()) result.append(" · 主显示器");
                if (output.adapter() == null) result.append(" · 适配器身份未确认");
                else if (output.adapter().mttVdd()) result.append(" · MttVDD");
                result.append("\n").append(screen.width()).append(" × ").append(screen.height())
                        .append("   坐标 (").append(screen.x()).append(", ").append(screen.y()).append(")\n\n");
            }
            var details = new javax.swing.JTextArea(result.toString().stripTrailing());
            details.setEditable(false);
            if (report.driver() == VirtualDisplayPackage.State.MISSING
                    && report.device() == VirtualDisplayStatus.State.MISSING && canPrepareVirtualDisplay()) {
                Object[] actions = {"导入超级屏驱动…", "关闭"};
                if (JOptionPane.showOptionDialog(this, details, "活动显示器", JOptionPane.DEFAULT_OPTION,
                        JOptionPane.INFORMATION_MESSAGE, null, actions, actions[1]) == 0) importVirtualDriver();
            } else {
                JOptionPane.showMessageDialog(this, details, "活动显示器", JOptionPane.INFORMATION_MESSAGE);
            }
        }, failure -> {
            displays.setEnabled(true);
            if (isDisplayable()) JOptionPane.showMessageDialog(this, failure.getMessage(), "显示器检测失败",
                    JOptionPane.WARNING_MESSAGE);
        });
    }

    private boolean canPrepareVirtualDisplay() {
        return !busy && !backend.status().managedProcessAlive() && virtualDisplay == null;
    }

    private void importVirtualDriver() {
        if (!canPrepareVirtualDisplay()) return;
        var chooser = new JFileChooser();
        chooser.setDialogTitle("选择 MttVDD 26.12.3 x64 驱动 ZIP");
        chooser.setFileFilter(new FileNameExtensionFilter("驱动 ZIP", "zip"));
        chooser.setAcceptAllFileFilterUsed(false);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path archive = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        prepare("正在核对超级屏驱动包…","无法核对驱动包",() -> {
            VirtualDisplayPackage.reviewedArchive(archive);
            return archive;
        }, reviewed -> {
            if (!canPrepareVirtualDisplay() || JOptionPane.showConfirmDialog(this,
                    "Windows 将请求管理员权限，把已审核的 MttVDD 26.12.3.103 加入驱动仓库。\n导入结束后可以单独创建超级屏。",
                    "导入超级屏驱动", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE) != JOptionPane.OK_OPTION) return;
            prepare("正在导入超级屏驱动…", "驱动导入失败", () -> VirtualDisplayBroker.importDriver(reviewed),
                    inf -> JOptionPane.showMessageDialog(this, "Windows 驱动仓库已核对 MttVDD（" + inf + "）。",
                            "超级屏驱动已就绪", JOptionPane.INFORMATION_MESSAGE));
        });
    }

    private void refreshNetwork() {
        detectNetwork.setEnabled(false);
        tailnetAddress=null;
        networkLabel.setText("Tailscale · 正在检测");
        refresh();
        DesktopLauncher.offEdt(TailscaleStatus::detect, result -> {
            tailnetAddress=result.address();
            networkLabel.setText("Tailscale · "+result.label());
            detectNetwork.setEnabled(true);
            refresh();
        }, failure -> {
            networkLabel.setText("Tailscale · 状态未知");
            detectNetwork.setEnabled(true);
            refresh();
        });
    }

    private void showDevices() {
        if (devicesDialog == null || !devicesDialog.isDisplayable()) devicesDialog = new SunshineDevicesDialog(this, backend);
        devicesDialog.setVisible(true);
        devicesDialog.toFront();
    }
    private static void add(JPanel panel,int x,int y,java.awt.Component component,int width){
        GridBagConstraints c=new GridBagConstraints();c.gridx=x;c.gridy=y;c.gridwidth=width;c.weightx=1;
        c.anchor=GridBagConstraints.LINE_START;c.fill=GridBagConstraints.HORIZONTAL;c.insets=new Insets(4,0,4,0);panel.add(component,c);
    }
    private boolean ensureInstance(){
        if(instance==null){JOptionPane.showMessageDialog(this,"请先选择受控构建清单并创建或载入隔离实例。","尚未配置",JOptionPane.INFORMATION_MESSAGE);return false;}
        return true;
    }
    private void chooseBuild(){
        JFileChooser chooser=new JFileChooser();chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        chooser.setFileFilter(new FileNameExtensionFilter("受控构建清单 (jrc-managed-build.json)","json"));
        if(chooser.showOpenDialog(this)!=JFileChooser.APPROVE_OPTION)return;
        Path selected=chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        prepare("正在校验构建…", "无法使用此构建", () -> SunshineManagedProfile.inspectBuild(selected), inspected -> {
            build=inspected;instance=null;
            buildLabel.setText("构建："+inspected.root()+" · "+inspected.files().size()+" 个运行文件 · sunshine.exe "+shortSha(inspected.executable().sha256()));
            instanceLabel.setText("尚未从此构建创建实例");
            statusLabel.setText("构建清单与文件哈希已核对；尚未执行任何程序。");
        });
    }
    private void createInstance(){
        if(build==null){ensureInstance();return;}
        if(!bind.getText().trim().matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")||!port.getText().trim().matches("[0-9]{4,5}")){
            JOptionPane.showMessageDialog(this,"请输入本机回环或 Tailscale IPv4 地址和 1029..65514 的端口。","参数无效",JOptionPane.ERROR_MESSAGE);return;}
        var selectedBuild=build;
        if(!selectedBuild.supportsDisplayTarget()){
            createInstance(selectedBuild,"");
            return;
        }
        prepare("正在读取活动显示器…", "无法确认显示器", Win32DisplayTopology::inspect, outputs -> {
            var choice=chooseDisplay(outputs,selectedBuild.supportsCanvas(),"","选择新实例的串流显示源");
            if(choice!=null)createInstance(selectedBuild,choice.target());
        });
    }

    private record DisplayChoice(String target,String label){
        @Override public String toString(){return label;}
    }

    private DisplayChoice chooseDisplay(java.util.List<Win32DisplayTopology.Output> outputs,boolean supportsCanvas,
                                        String current,String prompt){
        var choices=new java.util.ArrayList<DisplayChoice>();
        choices.add(new DisplayChoice("","沿用默认显示器"));
        for(var output:outputs){
            if(output.kind()!=Win32DisplayTopology.Kind.PHYSICAL||output.rotation()!=1)continue;
            var screen=output.desktop();
            choices.add(new DisplayChoice(output.targetPath(),(screen.primary()?"主显示器 ":"副显示器 ")
                    +screen.deviceName()+" · "+screen.width()+" × "+screen.height()));
        }
        String canvas=supportsCanvas?SunshineManagedProfile.canvasSelection(outputs):"";
        if(!canvas.isEmpty())choices.add(new DisplayChoice(canvas,"合并全部物理显示器（高清）"));
        var initial=choices.stream().filter(choice->choice.target().equals(current)).findFirst().orElse(null);
        return (DisplayChoice)JOptionPane.showInputDialog(this,prompt,"串流显示器",
                JOptionPane.QUESTION_MESSAGE,null,choices.toArray(),initial);
    }

    private void switchDisplay(){
        if(busy||!ensureInstance()||!instance.supportsDisplayTarget())return;
        var current=instance;
        prepare("正在读取活动显示器…","无法确认显示器",Win32DisplayTopology::inspect,outputs->{
            boolean running=backend.status().managedProcessAlive();
            DisplayChoice choice;
            busy=true;
            try{
                choice=chooseDisplay(outputs,current.supportsCanvas(),current.displayTarget(),running
                        ?"切换会中断当前串流并重启实例，控制端仍使用原配对。":"选择此实例下一次启动时的显示源。");
            }finally{
                busy=false;
            }
            if(choice==null||choice.target().equals(current.displayTarget()))return;
            applyDisplaySelection(current,choice.target(),null);
        });
    }

    private void applyDisplaySelection(SunshineManagedProfile.Instance current,String target,SunshineBackend.CanvasPick pick){
        var armed=recovery;
        beginDisplaySwitch(current,"正在切换显示源…",
                ()->pick==null?SunshineDisplaySwitch.apply(backend,privacy,current,target,armed):
                        SunshineDisplaySwitch.applyPick(backend,privacy,pick,armed));
    }

    private void beginDisplaySwitch(SunshineManagedProfile.Instance current,String progress,
                                    Callable<SunshineDisplaySwitch.Result> work){
        busy=true;
        statusLabel.setText(progress);
        refresh();
        DesktopLauncher.offEdt(work,result->{
            busy=false;
            if(result==null){
                attemptedCanvasLoss=null;
                refresh();
                return;
            }
            recovery=result.recovery();
            lastProbe=lastCaptureProbe=0;
            showInstance(result.instance(),result.restarted()?"新显示源已启动，等待控制端出画。":"新显示源已保存。");
        },failure->{
            busy=false;
            var saved=backend.profile();
            if(saved!=null&&saved!=current)showInstance(saved,"已保存新的显示源。");
            if(recovery!=null&&!recovery.armed())recovery=null;
            refresh();
            showFailure("未能完成显示源切换",unwrap(failure));
        });
    }

    private boolean canCheckCanvasTopology(SunshineBackend.Snapshot snapshot){
        return !busy&&isDisplayable()&&instance!=null&&instance.combinedDisplays()
                &&snapshot.phase()==SunshineBackend.Phase.PROCESS_RUNNING&&snapshot.managementReady();
    }

    private void checkCanvasTopology(SunshineBackend.Snapshot snapshot){
        if(!canCheckCanvasTopology(snapshot)){
            observedCanvasLoss=null;
            return;
        }
        long now=System.nanoTime();
        if(checkingCanvasTopology||now-lastCanvasTopologyProbe
                <TimeUnit.MILLISECONDS.toNanos(SunshineDisplaySwitch.CANVAS_TOPOLOGY_STABLE_MS))return;
        var current=instance;
        long owner=snapshot.ownedPid();
        checkingCanvasTopology=true;
        DesktopLauncher.offEdt(()->SunshineDisplaySwitch.observeCanvasLoss(current,owner),loss->{
            checkingCanvasTopology=false;
            lastCanvasTopologyProbe=System.nanoTime();
            var live=backend.status();
            if(!canCheckCanvasTopology(live)||instance!=current||live.ownedPid()!=owner){
                observedCanvasLoss=null;
                return;
            }
            boolean confirmed=loss!=null&&loss.equals(observedCanvasLoss);
            observedCanvasLoss=loss;
            if(loss==null)attemptedCanvasLoss=null;
            if(confirmed&&!loss.equals(attemptedCanvasLoss)){
                attemptedCanvasLoss=loss;
                var armed=recovery;
                beginDisplaySwitch(current,"物理屏已断开，正在恢复剩余画面…",
                        ()->SunshineDisplaySwitch.recoverCanvas(backend,privacy,loss,armed));
            }
        },failure->{
            checkingCanvasTopology=false;
            lastCanvasTopologyProbe=System.nanoTime();
            observedCanvasLoss=null;
        });
    }

    private void toggleVirtualScreen(){
        if(busy||!ensureInstance()||!instance.supportsVirtualDisplay())return;
        var current=instance;
        if(current.virtualDisplay()){
            if(backend.status().managedProcessAlive()){
                if(JOptionPane.showConfirmDialog(this,"关闭超级屏会停止当前串流并恢复原显示源。","关闭超级屏",
                        JOptionPane.OK_CANCEL_OPTION,JOptionPane.QUESTION_MESSAGE)==JOptionPane.OK_OPTION)stop(false);
            }else releaseVirtualScreen(false);
            return;
        }
        if(backend.status().managedProcessAlive())return;
        prepare("正在核对超级屏驱动…", "无法核对超级屏驱动", VirtualDisplayPackage::detect, state -> {
            if (state == VirtualDisplayPackage.State.MISSING) {
                if (JOptionPane.showConfirmDialog(this, "请先选择已审核的 MttVDD 26.12.3 x64 驱动 ZIP。",
                        "导入超级屏驱动", JOptionPane.OK_CANCEL_OPTION, JOptionPane.INFORMATION_MESSAGE) == JOptionPane.OK_OPTION) {
                    importVirtualDriver();
                }
            } else if (state == VirtualDisplayPackage.State.REVIEWED) {
                createVirtualScreen(current);
            } else {
                showFailure("无法创建超级屏", new IOException(state.label));
            }
        });
    }

    private void createVirtualScreen(SunshineManagedProfile.Instance current) {
        if (!canPrepareVirtualDisplay() || instance != current) return;
        if(JOptionPane.showConfirmDialog(this,"Windows 将请求管理员权限以创建 2560 × 1440、60 Hz 的扩展超级屏。结束串流时会回收这块屏幕。",
                "创建超级屏",JOptionPane.OK_CANCEL_OPTION,JOptionPane.QUESTION_MESSAGE)!=JOptionPane.OK_OPTION)return;
        record Created(VirtualDisplayBroker broker,SunshineManagedProfile.Instance profile){}
        prepare("正在创建并核验超级屏…","无法创建超级屏",()->{
            SunshineDisplaySwitch.revokePrivacy(privacy);
            var broker=VirtualDisplayBroker.open();
            try{
                var updated=backend.changeDisplay(current,broker.target().selection()).get(15,TimeUnit.SECONDS);
                return new Created(broker,updated);
            }catch(Exception failure){
                try{broker.close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}
                throw failure;
            }
        },result->{
            virtualDisplay=result.broker();
            virtualCleanupAttempted=false;
            showInstance(result.profile(),"超级屏已准备好。");
        });
    }

    private SunshineManagedProfile.Instance releaseVirtualScreen(SunshineManagedProfile.Instance current,
                                                                VirtualDisplayBroker broker)throws Exception{
        SunshineDisplaySwitch.revokePrivacy(privacy);
        if(broker!=null)broker.close();
        return backend.changeDisplay(current,current.physicalFallback()).get(15,TimeUnit.SECONDS);
    }

    private void releaseVirtualScreen(boolean closeAfter){
        var current=instance;
        var broker=virtualDisplay;
        var armed=recovery;
        prepare("正在回收超级屏并恢复原显示源…","无法恢复原显示源",()->{
            if(armed!=null)armed.disarm();
            return releaseVirtualScreen(current,broker);
        },restored->{
            recovery=null;
            virtualDisplay=null;
            showInstance(restored,"已恢复原显示源。");
            if(closeAfter)closing();
        });
    }

    private void createInstance(SunshineManagedProfile.Build selectedBuild,String displayTarget){
        JFileChooser chooser=new JFileChooser();chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);chooser.setDialogTitle("选择新隔离实例的父目录（不会覆盖已有目录）");
        if(chooser.showSaveDialog(this)!=JFileChooser.APPROVE_OPTION)return;
        Path destination=chooser.getSelectedFile().toPath().resolve("sunshine-managed-"+System.currentTimeMillis());
        String selectedBind=bind.getText().trim();
        int selectedPort=Integer.parseInt(port.getText().trim());
        prepare("正在创建隔离实例…", "无法创建隔离实例", () -> {
            var secrets=SunshineSecretStore.windows();
            var created=displayTarget.isEmpty()
                    ? SunshineManagedProfile.stage(selectedBuild,destination,selectedBuild.manifestSha256(),selectedBind,selectedPort,secrets)
                    : SunshineManagedProfile.stageWithDisplay(selectedBuild,destination,selectedBuild.manifestSha256(),
                    selectedBind,selectedPort,secrets,displayTarget);
            backend.configure(created);
            return created;
        }, created -> showInstance(created,"已创建隔离实例及本机管理凭据。"));
    }
    private void loadInstance(){
        JFileChooser chooser=new JFileChooser();chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);chooser.setDialogTitle("选择已有的 jrc 隔离实例目录");
        if(chooser.showOpenDialog(this)!=JFileChooser.APPROVE_OPTION)return;
        Path selected=chooser.getSelectedFile().toPath();
        prepare("正在核验隔离实例…", "无法载入隔离实例", () -> {
            var loaded=SunshineManagedProfile.load(selected);
            backend.configure(loaded);
            return loaded;
        }, loaded -> {
            bind.setText(loaded.bindAddress());port.setText(Integer.toString(loaded.port()));
            showInstance(loaded,"已载入隔离实例。配置、凭据和运行文件已核对。");
        });
    }

    private <T> void prepare(String progress, String failureTitle, Callable<T> work, Consumer<T> complete) {
        busy=true;
        statusLabel.setText(progress);
        refresh();
        DesktopLauncher.offEdt(work, result -> {
            busy=false;
            complete.accept(result);
            refresh();
        }, failure -> {
            busy=false;
            refresh();
            showFailure(failureTitle, failure);
        });
    }

    private void showInstance(SunshineManagedProfile.Instance selected,String message){
        instance=selected;
        recoverAfterCrash.setText(selected.virtualDisplay()?"异常退出后恢复原物理屏串流":"异常退出后恢复当前实例");
        recoverAfterCrash.setToolTipText(selected.virtualDisplay()&&selected.physicalFallback().isEmpty()
                ?"创建超级屏前需先固定物理显示源，才能授权恢复物理屏。":null);
        if(selected.virtualDisplay())recoverAfterCrash.setSelected(false);
        instanceLabel.setText("实例："+selected.root()+" · "+selected.bindAddress()+":"+selected.port()+" · "+shortSha(selected.id())
                +(selected.virtualDisplay()?(virtualDisplay==null?" · 超级屏配置":" · 超级屏 2560 × 1440 · 60 Hz")
                        :selected.combinedDisplays()?" · 合并物理显示器"
                        :selected.displayTarget().isEmpty()?"":" · 已固定物理显示器"));
        statusLabel.setText(message);
        refresh();
    }
    private void verifyInterface(){
        if(!ensureInstance()||busy)return;
        busy=true;statusLabel.setText("正在通过 --jrc-capabilities 核验受审核接口…");refresh();
        try{backend.verifyIntegration(approval(false)).whenComplete((snapshot,failure)->SwingUtilities.invokeLater(()->{
            busy=false;
            if(failure!=null)showFailure("接口核验失败",unwrap(failure));
            else statusLabel.setText(snapshot.integrationVerified()?"接口已核验：管理补丁声明与固定源码版本一致。进程尚未启动。":"接口未通过核验，不能启动。");
            refresh();
        }));}
        catch(IOException|RuntimeException failure){busy=false;showFailure("接口核验失败",failure);refresh();}
    }
    private void startInstance(){
        if(!ensureInstance()||busy)return;
        if(!consent.isSelected()){JOptionPane.showMessageDialog(this,"启动前会初始化显示捕获和编码器探测，请先确认理解这一影响。","需要明确确认",JOptionPane.WARNING_MESSAGE);return;}
        var selected=instance;
        var permission=approval(true);
        boolean armRecovery=recoverAfterCrash.isSelected();
        prepare(armRecovery?"正在启动独立守护与受控实例…":"正在启动受控实例…","启动失败",() -> {
            if(selected.virtualDisplay())SunshineManagedProfile.verifyDisplaySelection(selected,selected.displayTarget());
            SunshineRecovery armed=armRecovery?SunshineRecovery.arm(selected):null;
            boolean started=false;
            try {
                var result=backend.start(permission).get(16,TimeUnit.SECONDS);
                if(!result.managedProcessAlive()) throw new IOException("受控实例未能启动。");
                started=true;
                return armed;
            } finally {
                if(!started&&armed!=null)armed.disarm();
            }
        }, armed -> {
            recovery=armed;
            lastProbe=0;
        });
    }

    private void disarmWhileRunning() {
        var armed=recovery;
        if(armed==null||busy)return;
        prepare("正在撤销自动恢复授权…","无法停用恢复",() -> {
            armed.disarm();
            return Boolean.TRUE;
        }, ignored -> {
            recovery=null;
            recoverAfterCrash.setSelected(false);
        });
    }

    private void stopInstance(){
        if(busy||!backend.status().managedProcessAlive())return;
        stop(false);
    }
    private void forceStop(){
        if(busy||!backend.status().managedProcessAlive()||!ensureInstance())return;
        if(JOptionPane.showConfirmDialog(this,"强制结束只会作用于本管理器启动的这一个进程（及其作业内子进程）。继续？","强制停止",JOptionPane.OK_CANCEL_OPTION,JOptionPane.WARNING_MESSAGE)!=JOptionPane.OK_OPTION)return;
        stop(true);
    }

    private void stop(boolean forceNow) {
        privacy.revoke();
        var armed=recovery;
        var permission=approval(false);
        var selected=instance;
        var broker=virtualDisplay;
        prepare("正在撤销异常恢复授权并停止实例…","无法停止",() -> {
            if(armed!=null)armed.disarm();
            var snapshot=(forceNow?backend.forceStop(permission):backend.stop()).get(10,TimeUnit.SECONDS);
            if(snapshot.managedProcessAlive()) throw new IOException("尚未观察到进程退出。");
            return selected.virtualDisplay()?releaseVirtualScreen(selected,broker):selected;
        }, stopped -> {
            recovery=null;
            if(selected.virtualDisplay()){
                virtualDisplay=null;
                showInstance(stopped,"已停止串流并恢复原显示源。");
            }
        });
    }
    private SunshineBackend.Approval approval(boolean captureProbe){
        return new SunshineBackend.Approval(instance.id(),instance.executable().sha256(),captureProbe);
    }
    private void refresh(){
        var snapshot=backend.status();boolean alive=snapshot.managedProcessAlive();
        var curtain=privacy.view();
        boolean showPrivacy=instance!=null&&instance.supportsManagedPrivacy();
        if(privacyRow.isVisible()!=showPrivacy){
            privacyRow.setVisible(showPrivacy);
            pack();
        }
        authorizePrivacy.setEnabled(!busy&&curtain.canAuthorize());
        revokePrivacy.setEnabled(curtain.canRevoke());
        privacyStatus.setText(curtain.message());
        verify.setEnabled(!busy&&instance!=null&&!alive);start.setEnabled(!busy&&instance!=null&&!alive&&consent.isSelected()&&snapshot.integrationVerified());
        stop.setEnabled(!busy&&alive);force.setEnabled(!busy&&alive);close.setEnabled(!busy);
        devices.setEnabled(!busy&&alive&&snapshot.managementReady());
        recoverAfterCrash.setEnabled(!busy&&!alive&&(instance==null||!instance.virtualDisplay()
                ||virtualDisplay!=null&&!instance.physicalFallback().isEmpty()));
        boolean armed=recovery!=null&&recovery.armed();
        recoveryStatus.setText(!armed?"恢复未启用":recovery.active()?"独立守护已就绪":"恢复守护不可用");
        disarmRecovery.setVisible(armed);
        disarmRecovery.setEnabled(!busy&&armed);
        if (!alive && devicesDialog!=null && devicesDialog.isDisplayable()) devicesDialog.dispose();
        boolean virtualSelected=instance!=null&&instance.virtualDisplay();
        if(!busy&&!alive&&virtualSelected&&virtualDisplay!=null&&!virtualCleanupAttempted
                &&(snapshot.issue().equals("owned_process_exited")||snapshot.issue().equals("owned_launch_failed"))){
            virtualCleanupAttempted=true;
            releaseVirtualScreen(false);
            return;
        }
        create.setEnabled(!busy&&build!=null&&!alive&&!virtualSelected);
        chooseBuild.setEnabled(!busy&&!alive&&!virtualSelected);
        load.setEnabled(!busy&&!alive&&!virtualSelected);
        switchDisplay.setEnabled(!busy&&instance!=null&&instance.supportsDisplayTarget()&&!virtualSelected);
        virtualScreen.setEnabled(!busy&&instance!=null&&instance.supportsVirtualDisplay()&&(!alive||virtualSelected));
        virtualScreen.setText(!virtualSelected?"创建超级屏…":virtualDisplay==null?"恢复原显示源":"关闭超级屏");
        bind.setEnabled(!busy&&!alive);port.setEnabled(!busy&&!alive);
        useTailnetAddress.setEnabled(bind.isEnabled()&&tailnetAddress!=null);
        if(!busy&&instance!=null)statusLabel.setText(describe(snapshot));
        if(alive&&!busy&&snapshot.phase()==SunshineBackend.Phase.PROCESS_RUNNING&&System.nanoTime()-lastProbe>TimeUnit.SECONDS.toNanos(2)){
            lastProbe=System.nanoTime();
            try{backend.probeManagement().whenComplete((ignored,failure)->{});}
            catch(IOException|RuntimeException ignored){/* Status stays "management unconfirmed"; the next tick retries. */}
        }
        if(alive&&!busy&&snapshot.managementReady()&&instance!=null&&instance.supportsPhysicalCaptureLease()
                &&System.nanoTime()-lastCaptureProbe>=TimeUnit.MILLISECONDS.toNanos(480)){
            lastCaptureProbe=System.nanoTime();
            backend.probePhysicalCapture();
        }
        if(!busy){
            var pick=backend.canvasPick();
            if(pick==null)lastCanvasPick=null;
            else if(pick.instance()==instance&&!pick.equals(lastCanvasPick)){
                lastCanvasPick=pick;
                applyDisplaySelection(instance,pick.target(),pick);
            }
        }
        checkCanvasTopology(snapshot);
    }
    private static String describe(SunshineBackend.Snapshot s){
        String base=switch(s.phase()){
            case EMPTY -> "未配置：请选择受控构建清单。";
            case PREPARED -> "已配置隔离实例；接口尚未核验，尚未运行任何程序。";
            case PROBING -> "正在核验接口（仅 --jrc-capabilities）…";
            case VERIFIED -> "接口已核验；进程未启动。";
            case STARTING -> "正在启动自有进程…";
            case PROCESS_RUNNING -> "自有进程运行中（PID "+s.ownedPid()+"）";
            case STOPPING -> "正在停止…";
            case STOPPED -> "已停止："+s.issue();
            case CHANGING_DISPLAY -> "正在保存显示源…";
            case BLOCKED -> "已阻止："+s.issue();
            case FAILED -> "失败："+s.issue();
            case CLOSED -> "已关闭。";
        };
        if(s.phase()==SunshineBackend.Phase.PROCESS_RUNNING){
            base+=s.managementReady()?" · 本机管理接口已认证，已配对设备 "+s.pairedDevices()+" 台":" · 本机管理接口未确认（"+s.issue()+"）";
            base+=s.streamingStateKnown()?" · 捕获和视频发送正常。":" · 等待确认串流。";
        }
        return base;
    }
    private static String shortSha(String sha){return sha.length()>12?sha.substring(0,12):sha;}
    private static Throwable unwrap(Throwable failure){return failure instanceof CompletionException&&failure.getCause()!=null?failure.getCause():failure;}
    private void showFailure(String title,Throwable failure){
        String reason=failure instanceof IOException?failure.getMessage():failure.getClass().getSimpleName();
        statusLabel.setText(title+"："+(reason==null?"未知错误":reason));
        JOptionPane.showMessageDialog(this,reason==null?title:title+"："+reason,title,JOptionPane.ERROR_MESSAGE);
    }
    private void closing(){
        if(busy){statusLabel.setText("请等待当前操作完成后再关闭。");return;}
        if(backend.status().managedProcessAlive()){
            JOptionPane.showMessageDialog(this,"请先停止实例（或强制停止并观察到退出）再关闭此窗口；不会留下后台进程。","实例仍在运行",JOptionPane.WARNING_MESSAGE);return;
        }
        if(instance!=null&&instance.virtualDisplay()&&virtualDisplay!=null){
            releaseVirtualScreen(true);
            return;
        }
        try{
            if(recovery!=null)recovery.disarm();
            backend.close();
            privacy.close();
        }catch(IOException|IllegalStateException stillRunning){showFailure("无法关闭",stillRunning);return;}
        timer.stop();dispose();
    }
}
