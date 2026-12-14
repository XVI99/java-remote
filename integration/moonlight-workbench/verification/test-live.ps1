# Builds against the Qt SDK and the prepared, patched capture service.
[CmdletBinding()]
param([string]$ToolsDirectory = $env:JRC_TOOLS_DIR, [string]$VcVars = $env:JRC_VCVARS)

$ErrorActionPreference = 'Stop'
if (!$ToolsDirectory) { $ToolsDirectory = Join-Path $env:LOCALAPPDATA 'giantsRemote-build' }
if (!$VcVars) { $VcVars = "$ToolsDirectory/VS2022BuildTools/VC/Auxiliary/Build/vcvars64.bat" }
$VcVars = (Resolve-Path -LiteralPath $VcVars).Path
$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../../..").Path
$qt = (Resolve-Path -LiteralPath "$root/tools/qt-msvc/sdk").Path
$headers = (Resolve-Path -LiteralPath "$root/tools/sunshine-build-src/src").Path
$service = Join-Path $root 'integration/sunshine-managed/verification/live_format_test.cpp'
$target = (New-Item -ItemType Directory -Force -Path "$root/build/live-upgrade/format-tests").FullName
foreach ($path in @($VcVars,$qt,$root,$PSScriptRoot)) {
    if ($path -match '[%"\r\n]') { throw 'Unsupported build path.' }
}
$runner = Join-Path $target 'verify-live.cmd'
Copy-Item -LiteralPath "$headers/jrc_live_format.hpp","$headers/jrc_adaptive_rate.hpp" -Destination $target -Force
$build = @"
@echo off
setlocal
call "$VcVars" >nul
if errorlevel 1 exit /b 1
set "PATH=$qt\bin;%PATH%"
cl /nologo /MD /utf-8 /std:c++20 /O1 /EHsc /permissive- /I"$target" "$service"
if errorlevel 1 exit /b 1
live_format_test.exe
if errorlevel 1 exit /b 1
cl /nologo /MD /utf-8 /std:c++17 /Zc:__cplusplus /permissive- /O1 /EHsc /DWIN32 /DWIN64 /DUNICODE /D_UNICODE /DQT_NO_DEBUG /DNDEBUG /I"$qt\include" /I"$qt\include\QtCore" "$PSScriptRoot\LiveRateTest.cpp" /link /LIBPATH:"$qt\lib" Qt6Core.lib
if errorlevel 1 exit /b 1
LiveRateTest.exe
exit /b %ERRORLEVEL%
"@
[IO.File]::WriteAllText($runner,$build,[Text.Encoding]::Default)
Push-Location -LiteralPath $target
try {
    & $runner
    if ($LASTEXITCODE) { throw 'Live format verification failed.' }
} finally { Pop-Location }
