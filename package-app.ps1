[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AppDirectory,
    [string]$OutputFile
)

$ErrorActionPreference = 'Stop'
$application = (Resolve-Path -LiteralPath $AppDirectory).Path
$clientBuild = Get-Content -LiteralPath (Join-Path $application 'Client/jrc-client-build.json') -Raw | ConvertFrom-Json
if ($clientBuild.verification -ne $false -or $clientBuild.clientSha256 -ne (Get-FileHash -LiteralPath (Join-Path $application 'Client/JavaRemoteClient.exe') -Algorithm SHA256).Hash.ToLowerInvariant()) {
    throw '只能打包完整且经过核对的正式工作台，验证构建不可用于交付。'
}
foreach ($relative in 'JavaRemote.exe','runtime\bin\javaw.exe','Client\JavaRemoteClient.exe','Sunshine\jrc-managed-build.json') {
    if (-not (Test-Path -LiteralPath (Join-Path $application $relative))) { throw "应用包缺少 $relative" }
}
if (-not $OutputFile) { $OutputFile = Join-Path $PSScriptRoot 'dist\JavaRemote-Windows-x64.exe' }
$output = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputFile)
if (Test-Path -LiteralPath $output) { throw '输出文件已存在，请指定新的 OutputFile。' }
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($output)) | Out-Null
$framework = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$compiler = Join-Path $framework 'csc.exe'
if (-not (Test-Path -LiteralPath $compiler)) { throw '构建单文件入口需要 Windows .NET Framework 编译器。' }
$stage = (New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot ('build\single-file-' + [guid]::NewGuid().ToString('N')))).FullName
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
& $compiler /nologo /target:winexe /platform:x64 /optimize+ /utf8output "/win32icon:$icon" "/out:$output" /reference:System.Windows.Forms.dll /reference:System.Drawing.dll "/reference:$framework\System.IO.Compression.dll" "/reference:$framework\System.IO.Compression.FileSystem.dll" "/resource:$archive,payload.zip" "/resource:$manifest,payload.sha256" $source
if ($LASTEXITCODE -ne 0) { throw '单文件 EXE 构建失败。' }
$verify = Start-Process -FilePath $output -ArgumentList '--verify-payload' -WindowStyle Hidden -PassThru -Wait
if ($verify.ExitCode -ne 0) { throw '内嵌应用包校验失败。' }
Get-FileHash -LiteralPath $output -Algorithm SHA256
