<#
.SYNOPSIS
    Build and verify the Windows app, then publish dist\giantsRemote-Windows-x64.exe.
.EXAMPLE
    .\build-release.ps1
.EXAMPLE
    .\build-release.ps1 -WorkbenchDirectory .\build\client -SunshineDirectory .\build\sunshine
#>
[CmdletBinding()]
param(
    [string]$WorkbenchDirectory,
    [string]$SunshineDirectory,
    [switch]$PublishToDevices
)

$ErrorActionPreference = 'Stop'
$build = [IO.Directory]::CreateDirectory((Join-Path $PSScriptRoot 'build'))
if ($build.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Expected a local build directory.' }
$stage = Join-Path $build.FullName ('release-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    $buildArgs = @{} + $PSBoundParameters
    $buildArgs.Remove('PublishToDevices')
    if ($PublishToDevices) {
        . (Join-Path $PSScriptRoot 'packaging/DeviceRelease.ps1')
        $signer = Open-DeviceReleaseSigner
        $version = [DateTime]::UtcNow.ToString('yyyyMMddHHmmss',[Globalization.CultureInfo]::InvariantCulture)
        $env:GIANTSREMOTE_RELEASE_INFO = @{version=$version; key=[Convert]::ToBase64String($signer.ExportSubjectPublicKeyInfo())} | ConvertTo-Json -Compress
    }
    & (Join-Path $PSScriptRoot 'build-app.ps1') -OutputDirectory $stage @buildArgs
    $app = Join-Path $stage 'giantsRemote'
    $verify = Start-Process -FilePath (Join-Path $app 'giantsRemote.exe') -ArgumentList '--verify-runtime' -WindowStyle Hidden -PassThru -Wait
    if ($verify.ExitCode -ne 0) { throw 'Windows runtime verification failed.' }
    & (Join-Path $PSScriptRoot 'package-app.ps1') -AppDirectory $app
    if ($PublishToDevices) {
        Publish-DeviceRelease $signer $version (Join-Path $PSScriptRoot 'dist/giantsRemote-Windows-x64.exe')
    }
} finally {
    if ($PublishToDevices) {
        $env:GIANTSREMOTE_RELEASE_INFO = $null
        if ($signer) { $signer.Dispose() }
    }
    # Only remove this invocation's fresh app image, never an input or a release.
    try {
        $resolved = (Resolve-Path -LiteralPath $stage).ProviderPath
        if ($resolved -ne $stage -or [IO.Path]::GetDirectoryName($resolved) -ne $build.FullName -or
                ([IO.File]::GetAttributes($resolved) -band [IO.FileAttributes]::ReparsePoint) -or
                ([IO.File]::GetAttributes($build.FullName) -band [IO.FileAttributes]::ReparsePoint)) {
            throw 'Unexpected release staging path.'
        }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    } catch {
        Write-Warning "Could not clean temporary release directory $stage. $_"
    }
}
