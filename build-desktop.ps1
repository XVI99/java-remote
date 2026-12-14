<#
.SYNOPSIS
    Build a portable giantsRemote app-image using a Windows JDK 17.
.EXAMPLE
    .\build-desktop.ps1 -Zip
.EXAMPLE
    .\build-desktop.ps1 -OutputDirectory .\build\desktop-next -Zip
.DESCRIPTION
    The default output is build\desktop-image\giantsRemote\giantsRemote.exe with its app and runtime
    directories. Keep the whole folder. Existing outputs are never replaced.
    The script does not install or launch the app, or build the network helper.
    Supply already built Windows x64 native senders with -NativeVideoSender (synthetic diagnostic)
    and/or -DesktopVideoSender (authenticated DXGI preview). A regular build ships neither.
#>
[CmdletBinding()]
param(
    [ValidateNotNullOrEmpty()][string]$OutputDirectory,
    [string]$NativeVideoSender,
    [string]$DesktopVideoSender,
    [string]$NativeVideoDependencies,
    [string]$MsvcRedist = $env:JRC_MSVC_REDIST,
    [switch]$Zip
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'Run this script on Windows with a Windows JDK 17.' }

function Invoke-JdkTool([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw ((Split-Path -Leaf $Executable) + " failed with exit code $LASTEXITCODE.")
    }
}

# Use all tools and modules from the same JDK. JAVA_HOME takes precedence over PATH shims.
if ($env:JAVA_HOME) {
    $jdk = (Resolve-Path -LiteralPath $env:JAVA_HOME).ProviderPath
} else {
    $compiler = (Get-Command javac.exe -CommandType Application | Select-Object -First 1).Source
    $jdk = Split-Path -Parent (Split-Path -Parent $compiler)
}
$jdkRelease = Join-Path $jdk 'release'
if (-not (Test-Path -LiteralPath $jdkRelease -PathType Leaf) -or
    -not (Select-String -LiteralPath $jdkRelease -Pattern '^JAVA_VERSION="17(?:[.+-]|")' -Quiet)) {
    throw 'A complete Windows JDK 17 is required. Set JAVA_HOME to its root directory.'
}
$javac = Join-Path $jdk 'bin\javac.exe'
$jar = Join-Path $jdk 'bin\jar.exe'
$jlink = Join-Path $jdk 'bin\jlink.exe'
$jpackage = Join-Path $jdk 'bin\jpackage.exe'
$jmods = Join-Path $jdk 'jmods'
foreach ($tool in @($javac, $jar, $jlink, $jpackage)) {
    if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) {
        throw ('Missing JDK tool: ' + (Split-Path -Leaf $tool) + '. Set JAVA_HOME to a full Windows JDK 17.')
    }
}
if (-not (Test-Path -LiteralPath $jmods -PathType Container)) { throw 'The JDK 17 jmods directory is missing.' }

function Assert-X64Image([string]$path) {
    $file = [IO.File]::OpenRead($path)
    try {
        $reader = [IO.BinaryReader]::new($file)
        if ($file.Length -lt 256 -or $reader.ReadUInt16() -ne 0x5a4d) { throw ('Not a PE image: ' + $path) }
        $file.Position = 60
        $offset = $reader.ReadUInt32()
        if ($offset -lt 64 -or $offset -gt ($file.Length - 24)) { throw ('Invalid PE header: ' + $path) }
        $file.Position = $offset
        if ($reader.ReadUInt32() -ne 0x4550 -or $reader.ReadUInt16() -ne 0x8664) { throw ('Native video requires AMD64: ' + $path) }
    } finally { $file.Dispose() }
}

$root = $PSScriptRoot
if ($NativeVideoSender -or $DesktopVideoSender) {
    if (-not $MsvcRedist -and $env:VCToolsRedistDir) {
        $MsvcRedist = Get-ChildItem -Path (Join-Path $env:VCToolsRedistDir 'x64\Microsoft.VC14*.CRT') -Directory |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $MsvcRedist) { throw 'Set JRC_MSVC_REDIST or provide -MsvcRedist for native video.' }
    if (-not $NativeVideoDependencies) { $NativeVideoDependencies = Join-Path $root 'tools\vcpkg-2026.10.16\installed\x64-windows' }
    $nativeVideoFiles = [ordered]@{}
    if ($NativeVideoSender) { $nativeVideoFiles['rtc-synthetic.exe'] = (Resolve-Path -LiteralPath $NativeVideoSender).ProviderPath }
    if ($DesktopVideoSender) { $nativeVideoFiles['rtc-desktop.exe'] = (Resolve-Path -LiteralPath $DesktopVideoSender).ProviderPath }
    foreach ($dll in @('datachannel.dll','juice.dll','srtp2.dll','libcrypto-3-x64.dll','libssl-3-x64.dll')) {
        $nativeVideoFiles[$dll] = Join-Path $NativeVideoDependencies ('bin\' + $dll)
    }
    foreach ($dll in @('msvcp140.dll','vcruntime140.dll','vcruntime140_1.dll')) {
        $nativeVideoFiles[$dll] = Join-Path $MsvcRedist $dll
    }
    if ($DesktopVideoSender) { $nativeVideoFiles['msvcp140_atomic_wait.dll'] = Join-Path $MsvcRedist 'msvcp140_atomic_wait.dll' }
    foreach ($file in $nativeVideoFiles.Values) { Assert-X64Image $file }
}
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $root 'build\desktop-image' }
$jnaName = 'jna-5.17.0.jar'
$jna = Join-Path $root ('lib\' + $jnaName)
if (-not (Test-Path -LiteralPath $jna -PathType Leaf)) { throw ('Missing dependency: lib\' + $jnaName) }
$sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src\main\java') -File -Recurse -Filter '*.java' |
    Sort-Object FullName | ForEach-Object FullName)
if ($sources.Count -eq 0) { throw 'No Java sources found.' }

$provider = $null
$drive = $null
$destination = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory, [ref]$provider, [ref]$drive)
if ($provider.Name -ne 'FileSystem') { throw 'OutputDirectory must be a filesystem path.' }
$appPath = Join-Path $destination 'giantsRemote'
$zipPath = Join-Path $destination 'giantsRemote.zip'
if ((Test-Path -LiteralPath $appPath) -or ($Zip -and (Test-Path -LiteralPath $zipPath))) {
    throw 'Desktop output already exists. Keep it and use -OutputDirectory to select a new destination.'
}
[IO.Directory]::CreateDirectory($destination) | Out-Null

# Stage in the destination filesystem so a successful image can be renamed into place.
# Only this freshly created, unique directory is removed, even on failure.
$stage = (New-Item -ItemType Directory -Path (Join-Path $destination ('.java-remote-build-' + [Guid]::NewGuid().ToString('N')))).FullName
try {
    $classes = Join-Path $stage 'classes'
    $inputDir = Join-Path $stage 'input'
    $runtime = Join-Path $stage 'runtime'
    $packageOut = Join-Path $stage 'package'
    [IO.Directory]::CreateDirectory($classes) | Out-Null
    [IO.Directory]::CreateDirectory($inputDir) | Out-Null
    [IO.Directory]::CreateDirectory($packageOut) | Out-Null

    $javacArgs = @('-encoding', 'UTF-8', '--release', '17', '-cp', $jna, '-d', $classes) + $sources
    Invoke-JdkTool $javac $javacArgs
    Copy-Item -LiteralPath (Join-Path $root 'src\main\resources\web') -Destination $classes -Recurse

    if ($env:GIANTSREMOTE_RELEASE_INFO) {
        [IO.File]::WriteAllText((Join-Path $classes 'windows-update.json'), $env:GIANTSREMOTE_RELEASE_INFO, [Text.UTF8Encoding]::new($false))
    }

    # Keep the original JNA jar (including licenses); its relative manifest entry is
    # resolved both by the app launcher and by the worker started with java.class.path.
    Copy-Item -LiteralPath $jna -Destination $inputDir
    $manifest = Join-Path $stage 'manifest.mf'
    [IO.File]::WriteAllText($manifest, "Manifest-Version: 1.0`r`nClass-Path: $jnaName`r`n`r`n", [Text.Encoding]::ASCII)
    $mainJarName = 'java-remote-desktop.jar'
    Invoke-JdkTool $jar @('--create', '--file', (Join-Path $inputDir $mainJarName),
        '--manifest', $manifest, '--main-class', 'localremote.DesktopLauncher', '-C', $classes, '.')

    # Swing/AWT/ImageIO, JNA logging, embedded HTTP, and extended Windows encodings.
    # Keep native commands: WorkerBridge needs runtime\bin\java.exe. jpackage's default
    # runtime generation would remove it, so link a runtime explicitly and pass it in.
    Invoke-JdkTool $jlink @('--module-path', $jmods, '--add-modules', 'java.desktop,java.logging,jdk.httpserver,jdk.charsets',
        '--strip-debug', '--no-header-files', '--no-man-pages', '--compress=2', '--output', $runtime)
    Invoke-JdkTool $jpackage @('--type', 'app-image', '--name', 'giantsRemote', '--dest', $packageOut,
        '--input', $inputDir, '--main-jar', $mainJarName, '--main-class', 'localremote.DesktopLauncher',
        '--runtime-image', $runtime, '--java-options', '-Dfile.encoding=UTF-8',
        '--icon', (Join-Path $root 'packaging\assets\JavaRemote.ico'))

    $image = Join-Path $packageOut 'giantsRemote'
    foreach ($required in @('giantsRemote.exe', 'runtime\bin\java.exe', 'runtime\bin\javaw.exe', "app\$mainJarName", "app\$jnaName")) {
        if (-not (Test-Path -LiteralPath (Join-Path $image $required) -PathType Leaf)) {
            throw ('Incomplete app-image: missing ' + $required)
        }
    }

    if ($NativeVideoSender -or $DesktopVideoSender) {
        $nativeDir = Join-Path $image 'app\native-video'
        $notices = Join-Path $nativeDir 'licenses'
        [IO.Directory]::CreateDirectory($notices) | Out-Null
        foreach ($name in $nativeVideoFiles.Keys) {
            Copy-Item -LiteralPath $nativeVideoFiles[$name] -Destination (Join-Path $nativeDir $name)
        }
        foreach ($dep in @('libdatachannel','libjuice','libsrtp','openssl','usrsctp','plog','nlohmann-json')) {
            Copy-Item -LiteralPath (Join-Path $NativeVideoDependencies ('share\' + $dep + '\copyright')) -Destination (Join-Path $notices ($dep + '.txt'))
        }
        Copy-Item -LiteralPath (Join-Path $root 'NATIVE-VIDEO-NOTICES.md') -Destination $nativeDir
        if ($DesktopVideoSender) {
            Copy-Item -LiteralPath (Join-Path $root 'VIDEO-PROFILES-README.md') -Destination (Join-Path $image 'VIDEO-PROFILES-README.md')
        }
    }

    if ($Zip) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $stagedZip = Join-Path $stage 'giantsRemote.zip'
        [IO.Compression.ZipFile]::CreateFromDirectory($image, $stagedZip, [IO.Compression.CompressionLevel]::Optimal, $true)
    }

    # Unlike Move-Item, these exact-path moves cannot merge into an existing directory
    # or overwrite a concurrent build's output if one appeared after the preflight.
    # Windows may briefly retain a handle to the newly packaged launcher.
    # Keep the original atomic rename and never replace another build's output.
    if ((Resolve-Path -LiteralPath $image).ProviderPath -ne (Join-Path $stage 'package\giantsRemote') -or
        [IO.Path]::GetFullPath($appPath) -ne (Join-Path $destination 'giantsRemote')) {
        throw 'Unexpected app-image staging path.'
    }
    for ($attempt = 0; ; $attempt++) {
        try {
            [IO.Directory]::Move($image, $appPath)
            break
        } catch [UnauthorizedAccessException], [IO.IOException] {
            if ($attempt -ge 12 -or (Test-Path -LiteralPath $appPath)) { throw }
            Start-Sleep -Milliseconds 300
        }
    }
    if ($Zip) { [IO.File]::Move($stagedZip, $zipPath) }
    Write-Host ('App image: ' + (Join-Path $appPath 'giantsRemote.exe'))
    if ($Zip) { Write-Host ('ZIP: ' + $zipPath) }
} finally {
    try {
        $resolvedStage = (Resolve-Path -LiteralPath $stage).ProviderPath
        if ((Split-Path $resolvedStage -Parent) -ne (Resolve-Path -LiteralPath $destination).ProviderPath.TrimEnd('\') -or
            (Split-Path $resolvedStage -Leaf) -notmatch '^\.java-remote-build-[a-f0-9]{32}$') {
            throw 'Unexpected temporary directory.'
        }
        [IO.Directory]::Delete($resolvedStage, $true)
    } catch {
        Write-Warning ('Could not clean temporary build directory: ' + $stage)
    }
}
