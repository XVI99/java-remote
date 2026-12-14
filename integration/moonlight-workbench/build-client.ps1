[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$VcVars = $env:JRC_VCVARS,
    [string]$MsvcRedist = $env:JRC_MSVC_REDIST,
    [switch]$Verification
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$shadow = Join-Path $root $(if ($Verification) { 'tools/moonlight-workbench-clean-qa' } else { 'tools/moonlight-workbench-clean-release' })
$source = Join-Path $root 'tools/moonlight-qt-build-src'
$qt = Join-Path $root 'tools/qt-msvc/sdk/bin'
if (-not $VcVars) {
    $vsRoot = $env:VSINSTALLDIR
    if (-not $vsRoot -and $env:JRC_TOOLS_DIR) { $vsRoot = Join-Path $env:JRC_TOOLS_DIR 'VS2022BuildTools' }
    if (-not $vsRoot) {
        $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
        if (Test-Path -LiteralPath $vswhere) {
            $vsRoot = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
        }
    }
    if (-not $vsRoot) { throw 'Set JRC_VCVARS or provide -VcVars.' }
    $VcVars = Join-Path $vsRoot 'VC\Auxiliary\Build\vcvars64.bat'
}
$vcEnvironment = (Resolve-Path -LiteralPath $VcVars).Path
if (-not $MsvcRedist) {
    $vcHome = [IO.Path]::GetFullPath((Join-Path (Split-Path $vcEnvironment) '..\..'))
    $MsvcRedist = Get-ChildItem -Path (Join-Path $vcHome 'Redist\MSVC\*\x64\Microsoft.VC14*.CRT') -Directory |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $MsvcRedist) { throw 'Set JRC_MSVC_REDIST or provide -MsvcRedist.' }
$runtime = (Resolve-Path -LiteralPath $MsvcRedist).Path
$destination = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory)
if (Test-Path -LiteralPath $destination) { throw 'Choose a new output directory.' }
foreach ($path in @($root, $shadow, $source, $qt, $vcEnvironment)) {
    if ($path -match '[%"\r\n]') { throw 'Build paths cannot contain quotes, percent signs, or newlines.' }
}

$flags = @()
if ($Verification) { $flags += '--verify' }
& python.exe -B (Join-Path $PSScriptRoot 'prepare.py') @flags
if ($LASTEXITCODE -ne 0) { throw 'Workbench source preparation failed.' }

[IO.Directory]::CreateDirectory($shadow) | Out-Null
$runner = Join-Path $shadow ('workbench-build-' + [Guid]::NewGuid().ToString('N') + '.cmd')
$log = Join-Path $shadow 'workbench-build.log'
$project = Join-Path $source 'moonlight-qt.pro'
$commands = @"
@echo off
setlocal
call "$vcEnvironment"
if errorlevel 1 exit /b 1
set "PATH=$qt;%PATH%"
set "CL=/utf-8 /FS /experimental:deterministic /pathmap:"$root=.""
set "_LINK_=/PDBALTPATH:giantsRemoteClient.pdb"
cd /d "$shadow"
"$qt\qmake.exe" "$project" "CONFIG+=release" "CONFIG-=debug_and_release"
if errorlevel 1 exit /b 1
nmake /nologo > "$log" 2>&1
exit /b %ERRORLEVEL%
"@
[IO.File]::WriteAllText($runner, $commands, [Text.Encoding]::Default)
try {
    & $runner
    if ($LASTEXITCODE -ne 0) {
        if (Test-Path -LiteralPath $log) { Get-Content -LiteralPath $log -Tail 30 }
        throw 'Qt workbench compilation failed.'
    }
} finally {
    Remove-Item -LiteralPath $runner -ErrorAction SilentlyContinue
}

[IO.Directory]::CreateDirectory($destination) | Out-Null
Copy-Item -LiteralPath (Join-Path $shadow 'app/release/giantsRemoteClient.exe') -Destination $destination
Copy-Item -LiteralPath (Join-Path $shadow 'AntiHooking/release/AntiHooking.dll') -Destination $destination
$libs = Get-ChildItem -LiteralPath (Join-Path $source 'libs/windows/lib/x64') -File -Filter '*.dll'
foreach ($lib in $libs) { Copy-Item -LiteralPath $lib.FullName -Destination $destination }
$crt = Get-ChildItem -LiteralPath $runtime -File -Filter '*.dll'
foreach ($lib in $crt) { Copy-Item -LiteralPath $lib.FullName -Destination $destination }
Copy-Item -LiteralPath (Join-Path $source 'LICENSE') -Destination (Join-Path $destination 'LICENSE-Moonlight.txt')
$exe = Join-Path $destination 'giantsRemoteClient.exe'
& (Join-Path $qt 'windeployqt.exe') --verbose 0 --release --no-compiler-runtime --no-ffmpeg --qmldir (Join-Path $source 'app/workbench') --qmldir (Join-Path $source 'app/gui') $exe
if ($LASTEXITCODE -ne 0) { throw 'Qt runtime deployment failed.' }
# windeployqt omits Qt's OpenSSL plugin on Windows even with the paired
# client's libssl and libcrypto present. Ship the matching SDK plugin so
# mutual TLS uses the same libraries as the existing desktop identity.
foreach ($name in @('libssl-3-x64.dll','libcrypto-3-x64.dll')) {
    if (!(Test-Path -LiteralPath (Join-Path $destination $name) -PathType Leaf)) { throw "Missing TLS dependency $name" }
}
$tls = [IO.Directory]::CreateDirectory((Join-Path $destination 'tls'))
Copy-Item -LiteralPath (Join-Path $qt '../plugins/tls/qopensslbackend.dll') -Destination $tls.FullName -Force
if (-not $Verification) {
    $binaryText = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($exe))
    if ($binaryText.Contains('JRC_WORKBENCH_VERIFY_')) {
        throw '正式工作台含有验证入口；请使用隔离的干净构建目录。'
    }
}
$metadata = [ordered]@{ schema = 1; verification = [bool]$Verification; clientSha256 = (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash.ToLowerInvariant() }
[IO.File]::WriteAllText((Join-Path $destination 'jrc-client-build.json'),($metadata | ConvertTo-Json),[Text.UTF8Encoding]::new($false))
Write-Output "WORKBENCH=$exe"
