# 测试说明

    .\test.ps1
    python .\tests\http_smoke.py

基础测试使用合成数据和隔离进程。真实串流验收入口位于 integration/sunshine-managed/verification/。

当前预览版通过了独立窗口、显示屏标签切换与分离合并、关闭确认、登录保存、长文本传输及免安装 JDK 的运行检查。窗口与传输测试使用隔离环境，不代表真实双机验收。

真实双机自动连接、系统剪贴板操作、隐私屏效果、硬件画质与帧率、长期运行及 iPad 真机仍需验证。
