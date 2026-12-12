[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DesktopImage,
    [Parameter(Mandatory)][string]$VerificationClient
)
# Use a fresh build-desktop.ps1 output, without a Client or a streaming host.
$ErrorActionPreference = 'Stop'
$app = (Resolve-Path -LiteralPath $DesktopImage).Path
$client = Join-Path $app 'Client'
if ((Test-Path -LiteralPath $client) -or (Test-Path -LiteralPath (Join-Path $app 'Sunshine'))) {
    throw 'Supply a fresh standalone desktop image reserved for this test.'
}
$source = (Resolve-Path -LiteralPath $VerificationClient).Path
$build = Get-Content -LiteralPath (Join-Path $source 'jrc-client-build.json') | ConvertFrom-Json
if (-not $build.verification) { throw 'A dedicated verification build is required.' }
Copy-Item -LiteralPath $source -Destination $client -Recurse
$meta = Get-Content -LiteralPath (Join-Path $client 'jrc-client-build.json') | ConvertFrom-Json
if (-not $meta.verification) { throw 'Expected QA-only client' }
$target = Join-Path $client 'giantsRemoteClient.exe'
if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $meta.clientSha256) { throw 'Unexpected client file' }
$work = (New-Item -ItemType Directory -Path (Join-Path $env:TEMP ('JavaRemote-workbench-qa-restart-'+[guid]::NewGuid().ToString('N')))).FullName
New-Item -ItemType File -Path (Join-Path $client 'portable.dat') -Force | Out-Null
function Find-DisposableWorkbench([int]$ownerId, [int]$oldId) {
    $deadline = [datetime]::UtcNow.AddSeconds(38)
    while ([datetime]::UtcNow -lt $deadline) {
        $children = Get-CimInstance Win32_Process -Filter "ParentProcessId=$ownerId AND Name='giantsRemote.exe'" | Where-Object { $_.ExecutablePath -eq (Join-Path $app 'giantsRemote.exe') }
        $parents = @($ownerId) + @($children | ForEach-Object ProcessId)
        $ours = Get-CimInstance Win32_Process -Filter "Name='giantsRemoteClient.exe'" | Where-Object { $parents -contains $_.ParentProcessId -and $_.ExecutablePath -eq $target -and $_.ProcessId -ne $oldId }
        if ($ours) {
            $process = [Diagnostics.Process]::GetProcessById([int]$ours.ProcessId)
            $null = $process.Handle
            $process.EnableRaisingEvents = $true
            return $process
        }
        Start-Sleep -Milliseconds 250
    }
    throw 'Timed out waiting for the isolated workbench child'
}
$start = [Diagnostics.ProcessStartInfo]::new((Join-Path $app 'giantsRemote.exe'))
$start.UseShellExecute = $false
$start.WorkingDirectory = $app
$start.WindowStyle = [Diagnostics.ProcessWindowStyle]::Hidden
$start.EnvironmentVariables['JRC_WORKBENCH_VERIFY_TRAY'] = '1'
$start.EnvironmentVariables['JRC_WORKBENCH_VERIFY_DIR'] = $work
$start.EnvironmentVariables['LOCALAPPDATA'] = $work
$start.EnvironmentVariables['APPDATA'] = $work
$start.EnvironmentVariables['QT_MEDIA_BACKEND'] = 'windows'
$wrapper = [Diagnostics.Process]::Start($start)
$first = Find-DisposableWorkbench $wrapper.Id 0
$deadline = [DateTime]::UtcNow.AddSeconds(25)
while (-not $first.HasExited -and $first.MainWindowHandle -eq 0 -and [DateTime]::UtcNow -lt $deadline) {
    Start-Sleep -Milliseconds 80
    $first.Refresh()
}
if ($first.MainWindowHandle -eq 0) { throw 'The disposable workbench did not open' }
if ($first.HasExited -or $first.Path -ne $target) { throw 'Wrong GUI process' }
$clock = [Diagnostics.Stopwatch]::StartNew()
$first.Kill()
if (-not $first.WaitForExit(3000)) { throw 'QA child did not exit' }
Write-Output "Terminated disposable native workbench exit=$($first.ExitCode)"
$second = Find-DisposableWorkbench $wrapper.Id $first.Id
Write-Output "New native workbench observed after $($clock.ElapsedMilliseconds) ms"
if (-not $second.WaitForExit(55000)) { throw 'Explicit Qt close did not exit' }
if ($second.ExitCode -ne 0x4a52) { throw "Qt close failed, code $($second.ExitCode)" }
if (-not $wrapper.WaitForExit(8500) -or $wrapper.ExitCode -ne 0) { throw 'Supervisor did not exit cleanly' }
Write-Output 'PASS packaged launcher, forced native main exit, restart, explicit UI quit and supervisor shutdown'
