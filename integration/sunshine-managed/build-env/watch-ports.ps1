# Read-only watcher for the next managed run: records which local addresses the owned Sunshine process listens on.
# Usage: powershell -File watch-ports.ps1 [-Seconds 600]. Start it BEFORE clicking "4 启动实例"; it exits when the process exits.
param([int]$Seconds = 600)
$ErrorActionPreference = 'SilentlyContinue'
$out = Join-Path $PSScriptRoot ('logs\watch-ports-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.txt')
New-Item -ItemType Directory -Force (Split-Path $out) | Out-Null
$pd = Join-Path $env:ProgramData 'Sunshine'
function Pd-State { if (Test-Path $pd) { (Get-ChildItem $pd -Force | ForEach-Object { "$($_.Name)|$($_.Length)|$($_.LastWriteTimeUtc.Ticks)" }) -join ';' } else { 'absent' } }
$pdBefore = Pd-State
"watch started $(Get-Date -Format o); max ${Seconds}s" | Tee-Object -FilePath $out
"ProgramData\Sunshine before: $pdBefore" | Tee-Object -FilePath $out -Append
$seen = @{}
$deadline = (Get-Date).AddSeconds($Seconds)
$found = $null
while ((Get-Date) -lt $deadline) {
    $p = Get-Process -Name sunshine -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($p) {
        if (-not $found) {
            $found = $p
            $c = Get-CimInstance Win32_Process -Filter "ProcessId=$($p.Id)"
            "process pid=$($p.Id) started=$($p.StartTime.ToString('o')) path=$($p.Path)" | Tee-Object -FilePath $out -Append
            "cmdline=$($c.CommandLine)" | Tee-Object -FilePath $out -Append
        }
        $rows = @()
        $rows += Get-NetTCPConnection -State Listen | Where-Object { $_.OwningProcess -eq $p.Id } | ForEach-Object { "TCP $($_.LocalAddress):$($_.LocalPort)" }
        $rows += Get-NetUDPEndpoint | Where-Object { $_.OwningProcess -eq $p.Id } | ForEach-Object { "UDP $($_.LocalAddress):$($_.LocalPort)" }
        foreach ($r in $rows) { if (-not $seen.ContainsKey($r)) { $seen[$r] = (Get-Date -Format 'HH:mm:ss.fff'); "listen +$($seen[$r]) $r" | Tee-Object -FilePath $out -Append } }
        $alive = $true
    } elseif ($found) {
        "process exited $(Get-Date -Format o)" | Tee-Object -FilePath $out -Append
        break
    }
    Start-Sleep -Milliseconds 500
}
if (-not $found) { "no sunshine process observed within ${Seconds}s" | Tee-Object -FilePath $out -Append }
$pdAfter = Pd-State
"ProgramData\Sunshine after:  $pdAfter" | Tee-Object -FilePath $out -Append
"ProgramData unchanged by this run: $($pdBefore -eq $pdAfter)" | Tee-Object -FilePath $out -Append
"distinct endpoints: $($seen.Count)" | Tee-Object -FilePath $out -Append
"saved: $out" | Tee-Object -FilePath $out -Append
