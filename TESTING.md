# 测试说明

    .\test.ps1
    python .\tests\http_smoke.py

基础测试使用合成数据和隔离进程。真实串流验收入口位于 integration/sunshine-managed/verification/。

文件传输的存储和双端回环 HTTP 测试随 `test.ps1` 执行。运行后可追加以下检查。第一条使用本地稀疏文件验证超过 2 GiB 的续传偏移，第二条需要 PySide6 6.11 或更高版本，以模拟设备和剪贴板入口测试窗口操作。

    java -cp "build\classes;build\test-classes" localremote.TransferStorageTest --sparse
    python integration/moonlight-workbench/verification/transfer_ui.py

原生验证构建的 `JRC_WORKBENCH_VERIFY_ENTRY` 还会检查在没有远控会话时打开文件窗口和预选设备。真实双机步骤见[文件传输与复制说明](integration/moonlight-workbench/FILE-TRANSFER.md)。

Windows 托盘测试分为三个入口，仅验证构建包含这些入口。

- `JRC_WORKBENCH_VERIFY_TRAY` 在隔离桌面模拟系统托盘，检查关闭工作台、所有窗口隐藏后仍查询状态、任务栏关闭、二次启动唤回、资源管理器重建、最大化恢复和主动退出。
- `JRC_WORKBENCH_VERIFY_CLOSE` 覆盖没有系统托盘时的关闭确认与键盘操作。
- `JRC_WORKBENCH_VERIFY_TRAY_REGISTRATION` 在有资源管理器的桌面注册并移除实际图标，不创建可见工作台。退出码 0 表示注册和更新成功。

交付前，使用隔离测试副本执行 `integration/moonlight-workbench/verification/restart_fixture.ps1`。脚本仅强制结束自己启动的验证工作台，检查崩溃恢复和托盘主动退出。正式构建不包含测试入口。

原生窗口验证只使用隔离配置和合成画面。启用 `JRC_WORKBENCH_VERIFY_WINDOWS` 后，默认检查标签拖出、独立窗口、双向合并和输入坐标。每次只追加一个场景。

- `JRC_WORKBENCH_VERIFY_ROUTE` 检查单屏、双窗口和恢复单屏的串流选择。
- `JRC_WORKBENCH_VERIFY_TEXTURE` 检查跨进程共享纹理、窗口换帧、颜色和不掉线回退。额外设置 `JRC_WORKBENCH_VERIFY_TEXTURE_FULL` 可测试全范围色彩。

`LiveRateTest.cpp` 覆盖帧间隔、网络波动和手动码率切换。统计流畅度时区分网络接收、解码交付和窗口实际换帧，并记录长间隔次数。

账号互认另有隔离 HTTP 双向测试，覆盖时间偏差、错误密码和共享设备列表；账号面板通过了真实子进程轮询及画面稳定性检查。

真实双机自动连接、系统剪贴板操作、隐私屏效果、硬件画质与帧率、长期运行及 iPad 真机仍需验证。

## 发布前检查

    python -B packaging/check_public.py --repository
    python -B packaging/check_public.py --index
    python -B packaging/check_public.py --tree HEAD
    python -B packaging/check_public.py --history HEAD
    python -B packaging/check_public.py --windows dist/giantsRemote-Windows-x64.exe --archive dist/giantsRemote-iPad.ipa

在完整的本地仓库中，以上检查依次覆盖工作区、暂存区、指定快照、可达提交历史和最终应用包。检查不会改写或推送提交。自动检查无法识别所有隐私信息，发布前仍需核对文件清单和版本说明。
