# 测试说明

    .\test.ps1
    python .\tests\http_smoke.py

基础测试使用合成数据和隔离进程。真实串流验收入口位于 integration/sunshine-managed/verification/。

Windows 单文件入口已通过全新缓存启动及移除 JDK 环境变量后的原生窗口检查。手动添加远端设备、移除确认及取消流程已验证。完整双机串流需要在两端完成配对后验收。

Windows 已验证配对、2K60 本机串流、多屏控制、显示源切换和异常恢复。全屏隐私、物理热插拔、虚拟屏、跨设备长期运行和 iPad 真机仍需进一步验证。
