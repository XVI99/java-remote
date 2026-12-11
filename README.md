# JavaRemote

面向 Windows 与 iPad 的远程桌面项目，提供设备配对、高清串流、多屏查看与键鼠控制。

## 当前状态

Windows 已验证配对、2K60 本机串流、多屏控制和异常恢复。跨设备长期运行、完整隐私屏、虚拟显示器及 iPad 真机体验仍在完善。

## 构建与测试

需要 JDK 17 或更新版本。测试还需要 Node.js 和 Python。

    .\build-desktop.ps1
    .\test.ps1
    python .\tests\http_smoke.py

原生组件需要各自的工具链，参见组件构建说明。

## 组件

- [Windows 客户端](integration/moonlight-workbench/README.md)
- [iPad 客户端](integration/moonlight-ipad/README.md)
- [主机集成](integration/sunshine-managed/README.md)
- [测试说明](TESTING.md)
- [第三方许可](THIRD-PARTY-NOTICES.md)

首次连接需在主机确认配对。使用前请在自己的设备和网络上验证。
