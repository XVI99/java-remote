# giantsRemote

Windows 与 iPad 远程桌面应用。支持控制和观看、显示屏切换、文本剪贴板和网络自适应码率。

## 下载 [预览版 4](https://github.com/XVI99/java-remote/releases/tag/v0.2.0-preview.4)

| 平台 | 下载 | 使用说明 |
| --- | --- | --- |
| Windows x64 | [单文件 EXE](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-Windows-x64.exe) · [SHA-256](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-Windows-x64.exe.sha256) | 双击运行，无需安装 JDK 或手动解压。升级前请从托盘退出旧版。 |
| iPadOS 15 及以上 | [未签名 IPA](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-iPad.ipa) · [SHA-256](https://github.com/XVI99/java-remote/releases/download/v0.2.0-preview.4/giantsRemote-iPad.ipa.sha256) | 需要自行签名后安装。当前用于控制或观看 Windows 设备。 |

## 开始使用

1. 在两台设备上登录 Tailscale，确认能够互相访问。两台 Windows 使用同一个 EXE，各自都能发起和接受连接。
2. 首次打开时，在自己的设备上填写相同的账号和密码。下次打开会自动登录。未找到设备时，可手动添加对方的 Tailscale IP。
3. 选择在线设备，默认进入控制模式。只需查看画面时，选择观看模式。

Windows 远控窗口一次显示一块屏幕。将显示屏标签拖到窗口外，即可分别移动、最小化或全屏。关闭任意一侧，标签会回到保留的窗口。iPad 通过菜单切换屏幕。

Windows 工作台可直接[传输文件和文件夹](integration/moonlight-workbench/FILE-TRANSFER.md)。关闭工作台会收进系统托盘，右键单击托盘图标并选择「退出」可结束应用。

本版已完成本机合成画面测试。实际画质和帧率取决于显示器、编解码能力和网络环境。双机长测及 iPad 真机验证尚未完成。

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
