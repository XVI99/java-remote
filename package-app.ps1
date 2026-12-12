[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AppDirectory,
    [ValidateNotNullOrEmpty()][string]$OutputFile
)

$ErrorActionPreference = 'Stop'
$application = (Resolve-Path -LiteralPath $AppDirectory).Path
$clientBuild = Get-Content -LiteralPath (Join-Path $application 'Client/jrc-client-build.json') -Raw | ConvertFrom-Json
if ($clientBuild.verification -ne $false -or $clientBuild.clientSha256 -ne (Get-FileHash -LiteralPath (Join-Path $application 'Client/giantsRemoteClient.exe') -Algorithm SHA256).Hash.ToLowerInvariant()) {
    throw '只能打包完整且经过核对的正式工作台，验证构建不可用于交付。'
}
foreach ($relative in 'giantsRemote.exe','runtime\bin\javaw.exe','Client\giantsRemoteClient.exe','Sunshine\jrc-managed-build.json') {
    if (-not (Test-Path -LiteralPath (Join-Path $application $relative))) { throw "应用包缺少 $relative" }
}
$review = Join-Path $PSScriptRoot 'packaging/check_public.py'
& python.exe -B $review --image $application
if ($LASTEXITCODE -ne 0) { throw 'Package blocked. Rebuild from a clean application directory.' }
$publishDefault = -not $PSBoundParameters.ContainsKey('OutputFile')
if ($publishDefault) { $OutputFile = Join-Path $PSScriptRoot 'dist\giantsRemote-Windows-x64.exe' }
$output = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputFile)
if (-not $publishDefault -and (Test-Path -LiteralPath $output)) { throw '输出文件已存在，请指定新的 OutputFile。' }
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($output)) | Out-Null
$framework = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$compiler = Join-Path $framework 'csc.exe'
if (-not (Test-Path -LiteralPath $compiler)) { throw '构建单文件入口需要 Windows .NET Framework 编译器。' }
$stage = (New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot ('build\single-file-' + [guid]::NewGuid().ToString('N')))).FullName
function Remove-VerifiedPackageStage {
    $resolved = (Resolve-Path -LiteralPath $stage).ProviderPath
    $build = Join-Path $PSScriptRoot 'build'
    if ($resolved -ne $stage -or [IO.Path]::GetDirectoryName($resolved) -ne $build -or
            [IO.Path]::GetFileName($resolved) -notmatch '^single-file-[0-9a-f]{32}$' -or
            ([IO.File]::GetAttributes($build) -band [IO.FileAttributes]::ReparsePoint) -or
            ([IO.File]::GetAttributes($resolved) -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Unexpected package staging path.'
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
$archive = Join-Path $stage 'payload.zip'
Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::CreateFromDirectory($application,$archive,[IO.Compression.CompressionLevel]::Optimal,$false)
$hash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
$inventory = Get-ChildItem -LiteralPath $application -Recurse -File | Sort-Object FullName | ForEach-Object {
    $relative = $_.FullName.Substring($application.Length + 1).Replace('\','/')
    (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() + "`t" + $relative
}
$manifest = Join-Path $stage 'payload.sha256'
[IO.File]::WriteAllLines($manifest,$inventory,[Text.UTF8Encoding]::new($false))
$source = Join-Path $stage 'PortableLauncher.cs'
$template = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'packaging\PortableLauncher.cs') -Raw
[IO.File]::WriteAllText($source,$template.Replace('__PAYLOAD_SHA256__',$hash),[Text.UTF8Encoding]::new($false))
$icon = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'packaging\assets\JavaRemote.ico')).Path
$executable = Join-Path $stage 'giantsRemote-Windows-x64.exe'
& $compiler /nologo /target:winexe /platform:x64 /optimize+ /utf8output "/win32icon:$icon" "/out:$executable" /reference:System.Windows.Forms.dll /reference:System.Drawing.dll "/reference:$framework\System.IO.Compression.dll" "/reference:$framework\System.IO.Compression.FileSystem.dll" "/resource:$archive,payload.zip" "/resource:$manifest,payload.sha256" $source
if ($LASTEXITCODE -ne 0) { throw '单文件 EXE 构建失败。' }
& python.exe -B $review --windows $executable
if ($LASTEXITCODE -ne 0) { throw 'Package blocked by final payload review.' }
$verify = Start-Process -FilePath $executable -ArgumentList '--verify-payload' -WindowStyle Hidden -PassThru -Wait
if ($verify.ExitCode -ne 0) { throw '内嵌应用包校验失败。' }
if (-not $publishDefault) {
    # Refuse a concurrent writer even if the explicit path was free at preflight.
    [IO.File]::Move($executable, $output)
    Get-FileHash -LiteralPath $output -Algorithm SHA256
    Remove-VerifiedPackageStage
    return
}

$checksum = "$output.sha256"
$digest = (Get-FileHash -LiteralPath $executable -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$executable.sha256", "$digest  $([IO.Path]::GetFileName($output))`n", [Text.Encoding]::ASCII)
$previousChecksum = Join-Path $stage 'previous.sha256'
$previousExe = Join-Path $stage 'previous.exe'

# Serialize both renames. Commit the EXE last so a checksum error leaves it untouched.
$lockPath = Join-Path $PSScriptRoot 'build\publish-windows.lock'
$publicationLock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'Write', 'None')
try {
    $checksumPublished = $false
    try {
        if ([IO.File]::Exists($checksum)) {
            [IO.File]::Replace("$executable.sha256", $checksum, $previousChecksum)
        } else {
            [IO.File]::Move("$executable.sha256", $checksum)
        }
        $checksumPublished = $true
        if ([IO.File]::Exists($output)) {
            [IO.File]::Replace($executable, $output, $previousExe)
        } else {
            [IO.File]::Move($executable, $output)
        }
    } catch {
        # ReplaceFile can fail after moving the original to the backup path.
        if ([IO.File]::Exists($previousExe) -and -not [IO.File]::Exists($output)) {
            [IO.File]::Move($previousExe, $output)
        }
        if ([IO.File]::Exists($previousChecksum)) {
            if ([IO.File]::Exists($checksum)) {
                [IO.File]::Replace($previousChecksum, $checksum, "$executable.sha256")
            } else {
                [IO.File]::Move($previousChecksum, $checksum)
            }
        } elseif ($checksumPublished) {
            [IO.File]::Move($checksum, "$executable.sha256")
        }
        throw
    }
    Get-FileHash -LiteralPath $output -Algorithm SHA256
} finally {
    $publicationLock.Dispose()
}
Remove-VerifiedPackageStage
