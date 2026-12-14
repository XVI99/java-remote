# giantsRemote

Windows 与 iPad 远程桌面应用。支持控制和观看、显示屏切换、剪贴板同步和网络自适应码率。

## 下载 [预览版 4](https://github.com/XVI99/java-remote/releases/tag/v0.2.0-preview.4)

| 平台 | 下载 | 使用说明 |
| --- | --- | --- |
| Windows x64 | [单文件 EXE](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-Windows-x64.exe) · [SHA-256](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-Windows-x64.exe.sha256) | 双击运行，无需安装 JDK 或手动解压。升级前请从托盘退出旧版。 |
| iPadOS 15 及以上 | [未签名 IPA](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-iPad.ipa) · [SHA-256](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-iPad.ipa.sha256) | 需要自行签名后安装。当前用于控制或观看 Windows 设备。 |

上方下载对应预览版 4。下文介绍当前源码构建的功能，使用新功能请同时更新两端。

## 开始使用

1. 在两台设备上登录 Tailscale，确认能够互相访问。两台 Windows 使用同一个 EXE，各自都能发起和接受连接。
2. 在自己的设备上填写相同的账号和密码，后续自动登录。Windows 启动后自动同步同账号设备，也可手动刷新或添加地址。iPad 首次需添加一台电脑的 Tailscale IPv4，之后在前台同步。
3. 选择在线设备，默认进入控制模式。只需查看画面时，选择观看模式。

Windows 远控窗口一次显示一块屏幕。将显示屏标签拖到窗口外，即可分别移动、最小化或全屏。关闭任意一侧，标签会回到保留的窗口。iPad 通过菜单切换屏幕。

在 Windows 工作台打开[文件传输](integration/moonlight-workbench/FILE-TRANSFER.md)，左侧为「本机」，右侧为「远端」。两台已配对的电脑均可浏览对方的普通目录，向选定位置发送或取回文件及文件夹。iPad 可在前台共享收件目录，支持单个文件。

新版 Windows 主机可在串流中切换分辨率和帧率。控制模式支持同步文本、图片和富文本，iPad 需在控制中心开启。关闭 Windows 工作台会收进系统托盘，右键单击托盘图标并选择「退出」可结束应用。

当前构建已通过本机回环串流与模拟网络测试。实际画质和帧率取决于显示器、编解码能力和网络环境。双机长测及 iPad 真机验证尚未完成。

## 构建与测试

各平台的依赖和构建步骤见下方说明。Windows 源码构建需要 JDK 17 和原生工具链，测试还需 Node.js 和 Python。

    .\build-release.ps1
    .\test.ps1
    python .\tests\http_smoke.py

## 组件

- [Windows 应用](integration/moonlight-workbench/README.md)
- [iPad 应用](integration/moonlight-ipad/README.md)
- [主机集成](integration/sunshine-managed/README.md)
- [测试说明](TESTING.md)
- [第三方许可](THIRD-PARTY-NOTICES.md)
