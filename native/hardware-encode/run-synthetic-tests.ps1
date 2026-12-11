param(
    [Parameter(Mandatory=$true)][string]$ProbePath,
    [Parameter(Mandatory=$true)][ValidatePattern('^[0-9A-Fa-f]{1,16}$')][string]$AdapterLuidHex,
    [Parameter(Mandatory=$true)][string]$OutputDirectory,
    [ValidateRange(1,60)][int]$SustainedSeconds = 10
)
$ErrorActionPreference = 'Stop'
$probe = (Resolve-Path -LiteralPath $ProbePath).Path
$out = [IO.Path]::GetFullPath($OutputDirectory)
[IO.Directory]::CreateDirectory($out) | Out-Null
$matrix = @(
    @{ Name='720p30'; Width=1280; Height=720; Fps=30; Level=31 },
    @{ Name='720p60'; Width=1280; Height=720; Fps=60; Level=32 },
    @{ Name='720p90'; Width=1280; Height=720; Fps=90; Level=42 },
    @{ Name='720p144'; Width=1280; Height=720; Fps=144; Level=42 },
    @{ Name='1152x720p30'; Width=1152; Height=720; Fps=30; Level=31 },
    @{ Name='1152x720p60'; Width=1152; Height=720; Fps=60; Level=32 },
    @{ Name='1152x720p90'; Width=1152; Height=720; Fps=90; Level=42 },
    @{ Name='1152x720p144'; Width=1152; Height=720; Fps=144; Level=42 }
)
$results = @()
function Run-Probe([string]$name, [string[]]$arguments, [int]$expectedExit) {
    $stdout = Join-Path $out ($name + '.stdout.txt')
    $stderr = Join-Path $out ($name + '.stderr.txt')
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $process = Start-Process -FilePath $probe -ArgumentList $arguments -WorkingDirectory $out -NoNewWindow -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    # Retain the process handle before exit; Windows PowerShell otherwise loses ExitCode.
    $retainedHandle = $process.Handle
    $timedOut = -not $process.WaitForExit(120000)
    if ($timedOut) { $process.Kill(); $process.WaitForExit() }
    $process.Refresh()
    $code = $process.ExitCode
    $timer.Stop()
    $result = [pscustomobject]@{ name=$name; arguments=($arguments -join ' '); exitCode=$code; expectedExit=$expectedExit; timedOut=$timedOut; wallSeconds=$timer.Elapsed.TotalSeconds; passed=(!$timedOut -and $code -eq $expectedExit); stdout=$stdout; stderr=$stderr }
    Write-Host ($name + ' exit=' + $code + ' expected=' + $expectedExit + ' timeout=' + $timedOut)
    return $result
}
:hardwareCases foreach ($case in $matrix) {
    foreach ($mode in @('throughput', 'sustained')) {
        $duration = 3
        $paced = 0
        if ($mode -eq 'sustained') { $duration = $SustainedSeconds; $paced = 1 }
        $arguments = @('--run', $case.Width, $case.Height, $case.Fps, '8000000', $case.Level, $AdapterLuidHex, $duration, $paced) | ForEach-Object { [string]$_ }
        $results += Run-Probe ($case.Name + '-' + $mode) $arguments 0
        if (-not $results[-1].passed) {
            Write-Warning 'Stopping all further hardware cases after first unexpected failure; do not repeatedly re-enter a hung/removed device path.'
            break hardwareCases
        }
    }
}
# 1080p30/60 are intentionally rejected by the library safety envelope BEFORE activation.
# Do not remove that guard and repeat the previously observed 1080p driver-hang path.
$rejects = @(
    @{ Name='reject-640x480p30-hardware-safety'; Args=@('--run','640','480','30','8000000','31',$AdapterLuidHex,'1','0') },
    @{ Name='reject-640x480p60-hardware-safety'; Args=@('--run','640','480','60','8000000','31',$AdapterLuidHex,'1','0') },
    @{ Name='reject-1080p30-hardware-safety'; Args=@('--run','1920','1080','30','8000000','40',$AdapterLuidHex,'1','0') },
    @{ Name='reject-1080p60-hardware-safety'; Args=@('--run','1920','1080','60','8000000','42',$AdapterLuidHex,'1','0') },
    @{ Name='reject-1080p90-level42'; Args=@('--run','1920','1080','90','8000000','42',$AdapterLuidHex,'1','0') },
    @{ Name='reject-1080p144-level42'; Args=@('--run','1920','1080','144','8000000','42',$AdapterLuidHex,'1','0') },
    @{ Name='reject-720p60-level31'; Args=@('--run','1280','720','60','8000000','31',$AdapterLuidHex,'1','0') },
    @{ Name='reject-500Mbps'; Args=@('--run','1280','720','30','500000000','42',$AdapterLuidHex,'1','0') },
    @{ Name='reject-odd-width'; Args=@('--run','1279','720','30','8000000','31',$AdapterLuidHex,'1','0') },
    @{ Name='reject-unknown-luid'; Args=@('--run','1280','720','30','8000000','31','123456789ABCDEF0','1','0') }
)
foreach ($case in $rejects) { $results += Run-Probe $case.Name $case.Args 1 }
$results | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $out 'matrix-results.json') -Encoding UTF8
$failed = @($results | Where-Object { -not $_.passed })
Write-Host ('Synthetic local matrix: ' + ($results.Count - $failed.Count) + '/' + $results.Count + ' passed. Not capture/receiver/panel/end-to-end acceptance.')
if ($failed.Count) { exit 1 }
exit 0
