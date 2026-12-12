#Requires -Version 5.1
[CmdletBinding()]
param([Parameter(Mandatory)][ValidatePattern('^\d+$')][string]$RunId)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
$dist = Join-Path $root 'dist'
$stage = Join-Path $root ("build\ipad-" + $RunId)
$ipa = 'giantsRemote-iPad.ipa'
Push-Location -LiteralPath $root
try {
    $result = gh run view $RunId --json headSha,headBranch,event,jobs,workflowName,conclusion
    if ($LASTEXITCODE -ne 0) { throw 'Cannot read the build run.' }
    $run = $result | ConvertFrom-Json
    $jobs = @($run.jobs | Where-Object { $_.name -eq 'ipad' -and $_.conclusion -eq 'success' })
    $simulators = @($run.jobs | Where-Object { $_.name -eq 'simulator' -and $_.conclusion -eq 'success' })
    if ($run.conclusion -ne 'success' -or $simulators.Count -ne 1 -or $run.event -ne 'push' -or $run.headBranch -notlike 'ipad-build-*' -or
        $run.workflowName -notin @('giantsRemote iPad','JavaRemote iPad') -or $jobs.Count -ne 1) {
        throw 'Both the iPad device package and simulator checks must succeed.'
    }
    $tip = git ls-remote origin ("refs/heads/" + $run.headBranch)
    if ($LASTEXITCODE -ne 0 -or !$tip -or ($tip -split '\s+')[0] -ne $run.headSha) {
        throw 'The branch has changed. Collect its latest successful device build.'
    }
    $null = New-Item -ItemType Directory -Force -Path $stage, $dist
    $artifact = if ($run.workflowName -eq 'JavaRemote iPad') { 'JavaRemote-iPad' } else { 'giantsRemote-iPad' }
    gh run download $RunId --name $artifact -D $stage
    if ($LASTEXITCODE -ne 0) { throw 'Cannot download the package.' }
    $source = Join-Path $stage "$artifact.ipa"
    $digest = (Get-Content -LiteralPath "$source.sha256" -Raw).Trim()
    if ($digest -notmatch ('^([a-fA-F0-9]{64})  ' + [regex]::Escape("$artifact.ipa") + '$')) { throw 'Invalid digest file.' }
    $expected = $Matches[1]
    if ((Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash -ne $expected) { throw 'Checksum mismatch.' }
    if ($artifact -ne 'giantsRemote-iPad') {
        $renamed = Join-Path $stage $ipa
        Move-Item -LiteralPath $source -Destination $renamed -Force
        $source = $renamed
    }
    python -B (Join-Path $PSScriptRoot 'verify-ipa.py') $source
    if ($LASTEXITCODE -ne 0) { throw 'Device package did not pass verification.' }
    python -B (Join-Path $PSScriptRoot '../../packaging/check_public.py') --archive $source
    if ($LASTEXITCODE -ne 0) { throw 'Package blocked by final payload review.' }
    $target = Join-Path $dist $ipa
    Move-Item -LiteralPath $source -Destination $target -Force
    Move-Item -LiteralPath "$source.sha256" -Destination "$target.sha256" -Force
    if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $expected) { throw 'Delivery failed.' }
    Get-Item -LiteralPath $target | Select-Object -Property FullName, Length, LastWriteTime
} finally {
    Pop-Location
}
