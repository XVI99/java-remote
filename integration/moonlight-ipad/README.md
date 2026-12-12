# giantsRemote · iPad

使用 iPadOS 15 或更新系统。在 iPad 和 Windows 电脑上打开 Tailscale，登录同一个 giantsRemote 账号。第一次点「添加设备」，输入其中一台在线电脑的 Tailscale IPv4。设备同步由在线电脑完成。

工作台可选控制或观看。默认请求 2560 × 1440、60 FPS。串流时点悬浮按钮打开控制中心，可调码率、查看网络状态、切换显示器和请求隐私屏。分辨率和帧率在下次连接时生效。自动接收新复制的文本需要在「更多」中开启，仅本次控制有效。

当前 iPad 作为控制端使用，多个显示器一次查看一个。隐私屏需 Windows 主机支持并授权。

## 构建

在仓库根目录使用 Python 3.11+、Git、Xcode 26 和 iOS SDK 26 或更新版本。

```sh
python3 integration/moonlight-ipad/fetch-upstream.py
python3 integration/moonlight-ipad/prepare.py
bash tools/moonlight-ipad-build-src/build-ios.sh --unsigned build-ipad
```

脚本使用固定版本的 Moonlight iOS 和子模块，输出目录应为新目录。安装到真机前需要签名。使用仓库的 iPad 工作流构建时，可在 Windows 仓库根目录运行以下命令，将通过校验的最新构建放入 `dist`。将占位符替换为实际运行编号。

```powershell
.\integration\moonlight-ipad\collect-ipad.ps1 -RunId <运行编号>
```
