<#
.SYNOPSIS
Run synthetic loss and delay traces against the shared Windows/iPad rate policy.
.DESCRIPTION
Uses GCC or Clang in C++17 mode. No Qt, devices, host service or active connection
are required. The CSV in build/live-upgrade/network-test contains one row per
observation. A failing scenario exits nonzero and leaves the trace for analysis.
Pass -Sweep for every integer capacity from 20 to 95 percent instead of four
representative links. The sweep writes its own CSV. Pass -Stress to run the
seeded variable-load model, a second grid of rates and seeds, severe bottlenecks
and delay-only reroutes. The exact bitrate floor has a separate loss report.
.EXAMPLE
.\integration\moonlight-workbench\verification\test-network.ps1 -Compiler g++
#>
[CmdletBinding()]
param(
    [string]$ToolsDirectory = $env:JRC_TOOLS_DIR,
    [string]$Compiler,
    [switch]$Sweep,
    [switch]$Stress
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath "$PSScriptRoot/../../..").Path
$target = (New-Item -ItemType Directory -Force -Path "$root/build/live-upgrade/network-test").FullName
$binary = Join-Path $target 'NetworkScenarios.exe'
$csv = Join-Path $target $(if ($Sweep) { 'capacity-sweep.csv' } else { 'scenarios.csv' })
if (!$Compiler) {
    if (!$ToolsDirectory -and $env:LOCALAPPDATA) {
        $ToolsDirectory = Join-Path $env:LOCALAPPDATA 'giantsRemote-build'
    }
    if ($ToolsDirectory -and (Test-Path -LiteralPath "$ToolsDirectory/msys64/ucrt64/bin/g++.exe")) {
        $Compiler = "$ToolsDirectory/msys64/ucrt64/bin/g++.exe"
    } else { $Compiler = 'g++' }
}
$exe = (Get-Command -Name $Compiler -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$oldPath = $env:PATH
try {
    $env:PATH = (Split-Path -Parent $exe) + [IO.Path]::PathSeparator + $oldPath
    & $exe -std=c++17 -O2 -Wall -Wextra -Wpedantic -Wno-missing-field-initializers `
        "$PSScriptRoot/NetworkScenarios.cpp" -o $binary
    if ($LASTEXITCODE) { throw 'Network scenario compilation failed.' }
    if ($Sweep) { & $binary $csv --sweep } else { & $binary $csv }
    if ($LASTEXITCODE) { throw "Network scenario verification failed. See $csv" }
    Write-Host "Trace saved to $csv"
    if ($Stress) {
        $stressBinary = Join-Path $target 'NetworkStress.exe'
        $stressCsv = Join-Path $target 'network-stress.csv'
        & $exe -std=c++17 -O2 -Wall -Wextra -Wpedantic -Wno-missing-field-initializers `
            "$PSScriptRoot/NetworkStress.cpp" -o $stressBinary
        if ($LASTEXITCODE) { throw 'Network stress compilation failed.' }
        & $stressBinary $stressCsv
        if ($LASTEXITCODE) { throw "Network stress verification failed. See $stressCsv" }
        Write-Host "Stress summary saved to $stressCsv"
        foreach ($series in @('validation', 'narrow')) {
            $csvPath = Join-Path $target "network-$series.csv"
            & $stressBinary $csvPath $series
            if ($LASTEXITCODE) { throw "Network $series verification failed. See $csvPath" }
            Write-Host "Results saved to $csvPath"
        }
    }
} finally {
    $env:PATH = $oldPath
}
