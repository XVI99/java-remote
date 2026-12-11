# JavaRemote

面向 Windows 与 iPad 的远程桌面项目，提供设备配对、高清串流、多屏查看与键鼠控制。

## 当前状态

Windows 预览版已加入账号登录、独立远控窗口、显示屏标签切换与分离、文本剪贴板同步和隐私屏状态反馈。真实双机联测与长期稳定性仍待验收，iPad 版本仍在完善。

## 构建与测试

Windows 用户可从 [Releases](https://github.com/XVI99/java-remote/releases) 下载 JavaRemote-Windows-x64.exe，双击进入原生工作台。运行组件随文件提供，无需安装 JDK，也无需手动解压。

两台 Windows 使用同一个应用，无需注册，首次填写自定义账号和密码。其他电脑使用相同信息登录，并保持 Tailscale 登录且相互可达，即可自动上线、同步设备列表；也可以手动添加对方的 Tailscale IP。

默认连接为控制模式，也可选择观看模式。每个远控窗口只显示当前选中的屏幕；拖出标签可独立显示，关闭其中一个窗口会将标签合并回剩余窗口。

下列命令用于源码构建，需要 JDK 17。测试还需要 Node.js 和 Python。

    .\build-app.ps1
    .\package-app.ps1 -AppDirectory .\dist\JavaRemoteApp\JavaRemote
    .\test.ps1
    python .\tests\http_smoke.py

原生组件需要各自的工具链，参见组件构建说明。

## 组件

- [Windows 应用](integration/moonlight-workbench/README.md)
- [iPad 应用](integration/moonlight-ipad/README.md)
- [主机集成](integration/sunshine-managed/README.md)
- [测试说明](TESTING.md)
- [第三方许可](THIRD-PARTY-NOTICES.md)

两端均需更新到同一预览版。使用前请在自己的设备和网络上验证。
