# 测试说明

    .\test.ps1
    python .\tests\http_smoke.py

基础测试使用合成数据和隔离进程。真实串流验收入口位于 integration/sunshine-managed/verification/。

文件传输的存储和双端回环 HTTP 测试随 `test.ps1` 执行。运行后可追加以下检查。第一条使用本地稀疏文件验证超过 2 GiB 的续传偏移，第二条需要 PySide6 6.11 或更高版本，以模拟设备和剪贴板入口测试窗口操作。

    java -cp "build\classes;build\test-classes" localremote.TransferStorageTest --sparse
    python integration/moonlight-workbench/verification/transfer_ui.py
    .\integration\moonlight-workbench\verification\test-network.ps1 -Sweep -Stress
    .\integration\moonlight-workbench\verification\test-rate-recovery.ps1

文件测试只使用临时目录、一次性测试证书和本机回环。两个设备从空列表开始，一侧读取模拟的 Tailscale 在线列表后，双方必须在无需手动添加地址的情况下完成身份验证。测试分别核对两侧的本机与远端目录、双向传输的落盘内容、权限撤销、路径边界、同名冲突及 iPad 前台收件。

网络压力模型使用合成负载。标准组覆盖 20% 至 95% 的可用带宽比例。第二组使用不同的带宽、缓存、采样频率与随机种子。窄带组覆盖 10.5% 至 19.5%。每组都检查目标码率降到可用带宽内的用时、恢复到九成目标的用时、稳定阶段的丢帧和利用率。恰好处在协商下限 10% 时没有额外空间吸收流量突发，单独报告恢复数量、丢帧超过 2% 的次数及最差值。结果 CSV 保存在 `build/live-upgrade/network-test`。模拟结果无法代替真实链路的画面和输入延迟验收。

原生验证构建的 `JRC_WORKBENCH_VERIFY_ENTRY` 还会检查在没有远控会话时打开文件窗口和预选设备。真实双机步骤见[文件传输与复制说明](integration/moonlight-workbench/FILE-TRANSFER.md)。

Windows 托盘测试分为三个入口，仅验证构建包含这些入口。

- `JRC_WORKBENCH_VERIFY_TRAY` 在隔离桌面模拟系统托盘，检查关闭工作台、所有窗口隐藏后仍查询状态、任务栏关闭、二次启动唤回、资源管理器重建、最大化恢复和主动退出。
- `JRC_WORKBENCH_VERIFY_CLOSE` 覆盖没有系统托盘时的关闭确认与键盘操作。
- `JRC_WORKBENCH_VERIFY_TRAY_REGISTRATION` 在有资源管理器的桌面注册并移除实际图标，不创建可见工作台。退出码 0 表示注册和更新成功。

交付前，使用隔离测试副本执行 `integration/moonlight-workbench/verification/restart_fixture.ps1`。脚本仅强制结束自己启动的验证工作台，检查崩溃恢复和托盘主动退出。正式构建不包含测试入口。

原生窗口验证只使用隔离配置和合成画面。启用 `JRC_WORKBENCH_VERIFY_WINDOWS` 后，默认检查标签拖出、独立窗口、双向合并和输入坐标。每次只追加一个场景。

- `JRC_WORKBENCH_VERIFY_ROUTE` 检查单屏、双窗口和恢复单屏的串流选择。
- `JRC_WORKBENCH_VERIFY_TEXTURE` 检查跨进程共享纹理、窗口换帧、颜色和不掉线回退。额外设置 `JRC_WORKBENCH_VERIFY_TEXTURE_FULL` 可测试全范围色彩。

准备好主机补丁源码、Qt SDK 和 MSVC 后可运行以下验证。命令中的客户端应使用带 -Verification 的独立构建。

    .\integration\moonlight-workbench\verification\test-live.ps1
    .\integration\sunshine-managed\verification\test-clipboard.ps1 -WithQt
    python integration/moonlight-workbench/verification/clipboard_fixture.py <验证版客户端路径> --openssl <OpenSSL路径>

前两项检查实时画质切换、帧间隔、网络波动、粘贴时序和内存中的剪贴板事务。第三项用临时双向认证 HTTPS 连接传输混合样本。若无法创建独立窗口站，仅验证 Win32 文本控件，跳过系统剪贴板。

在允许本机屏幕采集的测试环境中编译 LocalStreamFixture.java 后，运行下列命令。它会临时显示标记并以观看模式采集当前桌面，接收窗口运行在隔离桌面。按会话编号、主机回执和解码帧检查切换，不保存桌面画面。接收帧率不等同显示器实际刷新率。

    python integration/moonlight-workbench/verification/loopback_media.py <验证版客户端路径> --ms 60000 --live-format
    python integration/moonlight-workbench/verification/loopback_media.py <验证版客户端路径> --ms 120000 --clean
    python integration/moonlight-workbench/verification/loopback_media.py <验证版客户端路径> --ms 105000 --packet-loss

以上三项会采集本机桌面并只通过回环串流。请使用测试桌面。第一项切换画质并注入一次模拟丢帧报告。后两项保留真实反馈，分别测试无注入和接收端主动丢弃十段各 120 毫秒的视频数据。测试不会修改系统网络配置。

账号互认另有隔离 HTTP 双向测试，覆盖时间偏差、错误密码和共享设备列表；账号面板通过了真实子进程轮询及画面稳定性检查。

真实双机自动连接、系统剪贴板操作、隐私屏效果、硬件画质与帧率、长期运行及 iPad 真机仍需验证。

## 发布前检查

    python -B packaging/check_public.py --repository
    python -B packaging/check_public.py --index
    python -B packaging/check_public.py --tree HEAD
    python -B packaging/check_public.py --history HEAD
    python -B packaging/check_public.py --windows dist/giantsRemote-Windows-x64.exe --archive dist/giantsRemote-iPad.ipa

在完整的本地仓库中，以上检查依次覆盖工作区、暂存区、指定快照、可达提交历史和最终应用包。检查不会改写或推送提交。自动检查无法识别所有隐私信息，发布前仍需核对文件清单和版本说明。
