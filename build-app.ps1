[CmdletBinding()]
param(
    [string]$OutputDirectory,
    [string]$WorkbenchDirectory,
    [string]$SunshineDirectory
)

$ErrorActionPreference = 'Stop'
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $PSScriptRoot 'build\giantsRemoteApp' }
$destination = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory)
$application = Join-Path $destination 'giantsRemote'
if (Test-Path -LiteralPath $application) { throw '输出目录已存在，请指定新的 OutputDirectory。' }
if (-not $SunshineDirectory) { $SunshineDirectory = Join-Path $PSScriptRoot 'tools\sunshine-jrc-stage-live-desktop' }
$sunshine = (Resolve-Path -LiteralPath $SunshineDirectory).Path
if (-not (Test-Path -LiteralPath (Join-Path $sunshine 'jrc-managed-build.json'))) {
    throw '缺少受控 Sunshine 构建，请指定 SunshineDirectory。'
}
if ($WorkbenchDirectory) { $WorkbenchDirectory = (Resolve-Path -LiteralPath $WorkbenchDirectory).Path }
& (Join-Path $PSScriptRoot 'build-desktop.ps1') -OutputDirectory $destination
$client = Join-Path $application 'Client'
if ($WorkbenchDirectory) {
    Copy-Item -LiteralPath $WorkbenchDirectory -Destination $client -Recurse
} else {
    & (Join-Path $PSScriptRoot 'integration\moonlight-workbench\build-client.ps1') -OutputDirectory $client
}
if (-not (Test-Path -LiteralPath (Join-Path $client 'giantsRemoteClient.exe'))) { throw '工作台构建未完成。' }
$clientBuild = Get-Content -LiteralPath (Join-Path $client 'jrc-client-build.json') -Raw | ConvertFrom-Json
if ($clientBuild.verification -ne $false) { throw '验证专用工作台不能打包为交付应用。' }
Copy-Item -LiteralPath $sunshine -Destination (Join-Path $application 'Sunshine') -Recurse
$licenses = (New-Item -ItemType Directory -Path (Join-Path $application 'licenses')).FullName
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\moonlight-workbench\ui\icons\LICENSE') -Destination (Join-Path $licenses 'Lucide-LICENSE.txt')
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\sunshine-managed\docs\UPSTREAM-LICENSE') -Destination (Join-Path $licenses 'Sunshine-LICENSE.txt')
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\sunshine-managed\docs\UPSTREAM-NOTICE') -Destination (Join-Path $licenses 'Sunshine-NOTICE.txt')
[IO.File]::WriteAllText((Join-Path $application '使用说明.txt'),
    "双击 giantsRemote.exe 即可运行，应用已包含运行组件。`r`n首次使用直接填写自定义账号和密码，其他电脑使用相同信息登录。`r`n两端 Tailscale 需保持登录且相互可达；软件会自动上线并同步设备，也可手动添加对方的 Tailscale IP。`r`n点击设备开始控制；点击观看模式可仅观看。`r`n远控窗口中点击显示屏标签可切换画面，拖出标签可独立显示。关闭其中一个窗口会将标签合并回剩余窗口。`r`n串流设置可开启网络自动码率，在远控窗口的控制中心选择「更多」可查看每屏分辨率和编码目标。`r`n隐私屏可用 Ctrl+Alt+Shift+F9 紧急解除。关闭工作台会收进系统托盘，单击图标恢复工作台，右键选择「退出」可结束应用。工作台异常退出会显示重启倒计时。`r`n源码与第三方组件说明：https://github.com/XVI99/java-remote`r`n",
    [Text.UTF8Encoding]::new($true))
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\moonlight-workbench\FILE-TRANSFER.md') -Destination (Join-Path $application '文件传输说明.md')
Write-Host ('完整应用：' + (Join-Path $application 'giantsRemote.exe'))
