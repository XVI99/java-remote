[CmdletBinding()]
param(
    [string]$OutputDirectory,
    [string]$WorkbenchDirectory,
    [string]$SunshineDirectory
)

$ErrorActionPreference = 'Stop'
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $PSScriptRoot 'dist\JavaRemoteApp' }
$destination = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory)
$application = Join-Path $destination 'JavaRemote'
if (Test-Path -LiteralPath $application) { throw '输出目录已存在，请指定新的 OutputDirectory。' }
if (-not $SunshineDirectory) { $SunshineDirectory = Join-Path $PSScriptRoot 'tools\sunshine-jrc-stage-display-reconnect' }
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
if (-not (Test-Path -LiteralPath (Join-Path $client 'JavaRemoteClient.exe'))) { throw '工作台构建未完成。' }
Copy-Item -LiteralPath $sunshine -Destination (Join-Path $application 'Sunshine') -Recurse
$licenses = (New-Item -ItemType Directory -Path (Join-Path $application 'licenses')).FullName
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\sunshine-managed\docs\UPSTREAM-LICENSE') -Destination (Join-Path $licenses 'Sunshine-LICENSE.txt')
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'integration\sunshine-managed\docs\UPSTREAM-NOTICE') -Destination (Join-Path $licenses 'Sunshine-NOTICE.txt')
[IO.File]::WriteAllText((Join-Path $application '使用说明.txt'),
    "双击 JavaRemote.exe 打开原生工作台，应用已包含运行组件。`r`n两台 Windows 均运行此应用。`r`n被连接的一方打开“允许本机被连接”，填写本机 Tailscale IP 并允许连接。`r`n另一方添加对端 IP，配对码在被连接的一方确认。`r`n源码与第三方组件说明：https://github.com/XVI99/java-remote`r`n",
    [Text.UTF8Encoding]::new($true))
Write-Host ('完整应用：' + (Join-Path $application 'JavaRemote.exe'))
