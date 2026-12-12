param([switch]$Test)
$ErrorActionPreference = 'Stop'
$workspace = Split-Path $PSScriptRoot -Parent
$tools = Join-Path $workspace 'tools'
$go = Join-Path $tools 'go1.27.4\go\bin\go.exe'
$archive = Join-Path $tools 'go1.27.4.windows-amd64.zip'
$expected = '178ab98950ac69ab25069307dc6ade79f3816e414cce95b4da166a115cde1e7e'
if (!(Test-Path $go) -or !(Test-Path $archive)) { throw 'Verified Go 1.27.4 SDK is required under tools. See network-helper/AUDIT.md for official bootstrap and checksum. This build never downloads SDKs.' }
if ((Get-FileHash $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected) { throw 'Official Go SDK archive SHA256 mismatch' }
$settings = @{
    GOCACHE = (Join-Path $tools 'gocache'); GOMODCACHE = (Join-Path $tools 'gomodcache'); GOPATH = (Join-Path $tools 'gopath')
    GOPROXY = 'off'; GOSUMDB = 'off'; GOTOOLCHAIN = 'local'; GOOS = 'windows'; GOARCH = 'amd64'; CGO_ENABLED = '0'
    GOENV = 'off'; GOFLAGS = ''; GOWORK = 'off'; GOROOT = (Join-Path $tools 'go1.27.4\go'); GOAMD64 = 'v1'; GOEXPERIMENT = ''
}
$old = @{}
try {
    foreach ($key in $settings.Keys) { $old[$key] = [Environment]::GetEnvironmentVariable($key,'Process'); [Environment]::SetEnvironmentVariable($key,$settings[$key],'Process') }
    Push-Location $PSScriptRoot
    try {
        & $go mod verify
        if ($LASTEXITCODE -ne 0) { throw 'Go module cache verification failed' }
        if ($Test) { & $go test -mod=readonly -count=1 -v ./...; if ($LASTEXITCODE -ne 0) { throw 'Offline unit tests failed' } }
        $target = Join-Path $workspace 'build\legacy\network-helper.exe'
        New-Item -ItemType Directory -Force (Split-Path $target -Parent) | Out-Null
        & $go build -mod=readonly -trimpath -buildvcs=false -ldflags='-s -w' -o $target .
        if ($LASTEXITCODE -ne 0) { throw 'Helper build failed' }
        & $target --self-test
        if ($LASTEXITCODE -ne 0) { throw 'Offline executable self-test failed' }
        Get-FileHash $target -Algorithm SHA256
    } finally { Pop-Location }
} finally {
    foreach ($key in $old.Keys) { [Environment]::SetEnvironmentVariable($key,$old[$key],'Process') }
}
