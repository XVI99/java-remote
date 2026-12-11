param(
    [string]$BindAddress = '127.0.0.1',
    [ValidateRange(1024,65535)][int]$Port = 17880,
    [ValidateRange(1,15)][int]$Fps = 8,
    [switch]$Demo,
    [switch]$Online,
    [switch]$AllowPublic,
    [string]$OnlineProxy = 'http://127.0.0.1:7890',
    [string]$Token = '',
    [switch]$NoLockout,
    [switch]$LegacyWeb,
    [string]$AppDirectory
)
$ErrorActionPreference = 'Stop'
if (-not $LegacyWeb -and @($PSBoundParameters.Keys | Where-Object { $_ -ne 'AppDirectory' }).Count -eq 0) {
    if (-not $AppDirectory) { $AppDirectory = Join-Path $PSScriptRoot 'dist\JavaRemoteApp\JavaRemote' }
    $application = Join-Path $AppDirectory 'JavaRemote.exe'
    if (-not (Test-Path -LiteralPath $application)) { throw '请先运行 build-app.ps1 构建完整应用。' }
    Start-Process -FilePath $application -WorkingDirectory $AppDirectory -WindowStyle Normal
    exit 0
}
if ([bool]$Online -ne [bool]$AllowPublic) { throw 'Online mode requires -Online and -AllowPublic together.' }
if ($Online -and $BindAddress -ne '127.0.0.1') { throw 'Online mode backend must bind 127.0.0.1.' }
if ($Online -and -not (Test-Path (Join-Path $PSScriptRoot 'dist\network-helper.exe'))) { throw 'Missing network helper. Run build.ps1 -WithNetwork first.' }
$jar = Join-Path $PSScriptRoot 'dist\java-remote.jar'
if (-not (Test-Path $jar)) { & (Join-Path $PSScriptRoot 'build.ps1') }
$options = @('-Dfile.encoding=UTF-8','-Dsun.java2d.uiScale=1.0','-jar',$jar,'--bind',$BindAddress,'--port',"$Port",'--fps',"$Fps")
if ($Demo) { $options += '--demo' }
if ($Token) { $options += @('--token', $Token) }
if ($NoLockout) { $options += '--no-lockout' }
if ($Online) { $options += @('--online','--allow-public','--online-proxy',$OnlineProxy) }
& java @options
exit $LASTEXITCODE
