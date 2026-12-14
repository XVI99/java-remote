<#
.SYNOPSIS
Build and run isolated clipboard tests against the prepared Sunshine source.
.DESCRIPTION
Run with PowerShell 7 after preparing the managed Windows source tree.
The native UCRT64 test exercises the format codec and host protocol. Add
-WithQt to also run the actual Qt exchange and shortcut state machine in
memory with MSVC. The suite uses no real clipboard, peer or keyboard input.
Set JRC_TOOLS_DIR to the build tools root or pass -ToolsDirectory.
.EXAMPLE
.\integration\sunshine-managed\verification\test-clipboard.ps1 -WithQt
#>
[CmdletBinding()]
param(
    [string]$ToolsDirectory = $env:JRC_TOOLS_DIR,
    [string]$VcVars = $env:JRC_VCVARS,
    [switch]$WithQt
)

$ErrorActionPreference = 'Stop'
if (!$ToolsDirectory) { $ToolsDirectory = Join-Path $env:LOCALAPPDATA 'giantsRemote-build' }
$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../../..").Path
$src = Join-Path $PSScriptRoot 'clipboard_test.cpp'
$headers = Join-Path $root 'tools/sunshine-build-src/src'
$target = (New-Item -ItemType Directory -Force -Path "$root/build/live-upgrade/clip-tests").FullName
$ucrt = (Resolve-Path -LiteralPath "$ToolsDirectory/msys64/ucrt64").Path
$shared = Get-FileHash -LiteralPath "$PSScriptRoot/../desktop-services/jrc_clipboard.hpp"
if ((Get-FileHash -LiteralPath "$headers/jrc_clipboard.hpp").Hash -ne $shared.Hash) {
    throw 'Prepare the managed source with the current shared clipboard header first.'
}

function Invoke-ClipboardFixture([string]$Name) {
    $imports = & "$ucrt/bin/objdump.exe" -p $Name
    if ($LASTEXITCODE -or ($imports -match 'USER32\.dll|[A-Za-z]+Clipboard|CreateWindowEx|DestroyWindow')) {
        throw "Could not verify that $Name has no direct window or clipboard imports."
    }
    & ".\$Name"
    if ($LASTEXITCODE) { throw "$Name failed with exit code $LASTEXITCODE." }
}

$originalPath = $env:PATH
$originalTemp = $env:TEMP
$originalTmp = $env:TMP
Push-Location -LiteralPath $target
try {
    $env:TEMP = $target
    $env:TMP = $target
    $env:PATH = "$ucrt\bin;$originalPath"
    # Only use the host's headers for quoted includes. Its process.h must
    # never take precedence over the compiler's standard system header.
    & "$ucrt/bin/g++.exe" -std=c++20 -Wextra -Wall -Wpedantic -O1 -iquote $headers $src -o clipboard_test.exe
    if ($LASTEXITCODE) { throw 'UCRT64 clipboard test did not compile.' }
    Invoke-ClipboardFixture 'clipboard_test.exe'
    if ($WithQt) {
        $qt = (Resolve-Path -LiteralPath "$root/tools/qt-msvc/sdk").Path
        $ui = Join-Path $root 'integration/moonlight-workbench/ui'
        if (!$VcVars) { $VcVars = "$ToolsDirectory/VS2022BuildTools/VC/Auxiliary/Build/vcvars64.bat" }
        $VcVars = (Resolve-Path -LiteralPath $VcVars).Path
        $env:PATH = "$qt\bin;$originalPath"
        # Keep both toolchains' system headers separate.
        $inc = (New-Item -ItemType Directory -Force -Path "$target/inc").FullName
        foreach ($name in @('jrc_clipboard.hpp','jrc_clipboard_slot.hpp','jrc_clipboard_service.hpp',
                            'jrc_session_access.hpp','jrc_desktop_services.hpp')) {
            Copy-Item -LiteralPath "$headers/$name" -Destination $inc -Force
        }
        Copy-Item -LiteralPath "$ucrt/include/nlohmann" -Destination $inc -Recurse -Force
        foreach ($path in @($VcVars,$qt,$ui,$src,$inc)) {
            if ($path -match '[%"\r\n]') { throw 'Unsupported build path.' }
        }
        $build = @"
@echo off
setlocal
call "$VcVars" >nul
if errorlevel 1 exit /b 1
cl /nologo /MD /EHsc /std:c++20 /utf-8 /O2 /W4 /permissive- /Zc:__cplusplus /DJRC_CLIP_QT /I"$inc" /I"$ui" /I"$qt\include" /I"$qt\include\QtCore" "$src" /Fe:clipboard_qt_test.exe /link /LIBPATH:"$qt\lib" Qt6Core.lib
exit /b %ERRORLEVEL%
"@
        $runner = Join-Path $target 'build-clipboard-test.cmd'
        [IO.File]::WriteAllText($runner,$build,[Text.Encoding]::Default)
        & $runner
        if ($LASTEXITCODE) { throw 'Qt clipboard test did not compile.' }
        Invoke-ClipboardFixture 'clipboard_qt_test.exe'
    }
} finally {
    $env:PATH = $originalPath
    $env:TEMP = $originalTemp
    $env:TMP = $originalTmp
    Pop-Location
}
