# Qt offscreen IPC test. No peer, account, captured screen or real network.
[CmdletBinding()]
param([string]$ToolsDirectory = $env:JRC_TOOLS_DIR, [string]$VcVars = $env:JRC_VCVARS)

$ErrorActionPreference = 'Stop'
if (!$ToolsDirectory) { $ToolsDirectory = Join-Path $env:LOCALAPPDATA 'giantsRemote-build' }
if (!$VcVars) { $VcVars = "$ToolsDirectory/VS2022BuildTools/VC/Auxiliary/Build/vcvars64.bat" }
$VcVars = (Resolve-Path -LiteralPath $VcVars).Path
$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../../..").Path
$qt = (Resolve-Path -LiteralPath "$root/tools/qt-msvc/sdk").Path
$ui = (Resolve-Path -LiteralPath "$PSScriptRoot/../ui").Path
$target = (New-Item -ItemType Directory -Force -Path "$root/build/live-upgrade/network-test/recovery").FullName
foreach ($path in @($VcVars,$qt,$ui,$PSScriptRoot)) {
    if ($path -match '[%"\r\n]') { throw 'Unsupported build path.' }
}
$runner = Join-Path $target 'verify-recovery.cmd'
$build = @"
@echo off
setlocal
call "$VcVars" >nul
if errorlevel 1 exit /b 1
set "PATH=$qt\bin;%PATH%"
set "QT_PLUGIN_PATH=$qt\plugins"
set "QT_QPA_PLATFORM=offscreen"
set "QSG_RHI_BACKEND=software"
set INCLUDES=/I"$qt\include" /I"$qt\include\QtCore" /I"$qt\include\QtGui" /I"$qt\include\QtQuick" /I"$qt\include\QtQml" /I"$qt\include\QtNetwork" /I"$qt\include\QtMultimedia"
"$qt\bin\moc.exe" -DWIN32 -DWIN64 -I"$qt\include" -I"$qt\include\QtCore" "$ui\FrameSource.hpp" -o moc_FrameSource.cpp
if errorlevel 1 exit /b 1
"$qt\bin\moc.exe" -DWIN32 -DWIN64 -I"$qt\include" -I"$qt\include\QtCore" "$ui\RemoteSession.hpp" -o moc_RemoteSession.cpp
if errorlevel 1 exit /b 1
cl /nologo /MD /utf-8 /std:c++17 /Zc:__cplusplus /permissive- /O1 /EHsc /DWIN32 /DWIN64 /DUNICODE /D_UNICODE /DQT_NO_DEBUG /DNDEBUG %INCLUDES% "$PSScriptRoot\RateRecoveryTest.cpp" moc_FrameSource.cpp moc_RemoteSession.cpp /link /LIBPATH:"$qt\lib" Qt6Core.lib Qt6Gui.lib Qt6Quick.lib Qt6Qml.lib Qt6Multimedia.lib
if errorlevel 1 exit /b 1
RateRecoveryTest.exe
exit /b %ERRORLEVEL%
"@
[IO.File]::WriteAllText($runner,$build,[Text.Encoding]::Default)
Push-Location -LiteralPath $target
try {
    & $runner
    if ($LASTEXITCODE) { throw 'Adaptive-rate recovery verification failed.' }
} finally { Pop-Location }
