# Phase B1: fetch official MSYS2 base archive and native Node.js LTS, verify, then extract.
# No system PATH change, no service, no installer execution. Existing directories are never overwritten.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent         # integration/sunshine-managed
$dev = 'D:\DevTools'
$downloads = Join-Path $dev '_downloads'
[IO.Directory]::CreateDirectory($downloads) | Out-Null

$msys2 = @{
  Version = '2026-11-20'
  Base = 'https://github.com/msys2/msys2-installer/releases/download/2026-11-20/msys2-base-x86_64-20261120.tar.xz'
  Sha256 = 'bd267f65e3656706d5e3b27d4f7d6c498e8ee3a54fcc3be200b7079bfc01f74a'   # GitHub release asset digest
  Sha256Url = 'https://github.com/msys2/msys2-installer/releases/download/2026-11-20/msys2-base-x86_64-20261120.tar.xz.sha256'
  Target = Join-Path $dev 'msys64'
}
$node = @{
  Version = 'v24.24.0'
  Base = 'https://nodejs.org/dist/v24.24.0/node-v24.24.0-win-x64.zip'
  Sums = 'https://nodejs.org/dist/v24.24.0/SHASUMS256.txt'
  Target = Join-Path $dev 'node-v24.24.0-win-x64'
}

function Get-Proxy {
  param([string[]]$Candidates = @('http://127.0.0.1:7890','http://127.0.0.1:7897'))
  foreach ($candidate in $Candidates) {
    & curl.exe --proxy $candidate --silent --show-error --fail --location --head --connect-timeout 5 --max-time 15 'https://github.com/msys2/msys2-installer/releases/tag/2026-11-20' 2>$null | Out-Null
    if ($LASTEXITCODE -eq 0) { return $candidate }
  }
  return ''
}
$proxy = Get-Proxy
if (-not $proxy) { throw 'No configured local proxy can reach GitHub; refusing to guess another network route.' }
$proxyArgs = @('--proxy', $proxy)

function Fetch([string]$Url, [string]$Path) {
  if (Test-Path -LiteralPath $Path) { Write-Host "exists: $Path"; return }
  $tmp = "$Path.part-$([Guid]::NewGuid().ToString('N'))"
  & curl.exe @proxyArgs --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --connect-timeout 20 --max-time 900 --retry 2 --output $tmp $Url
  if ($LASTEXITCODE -ne 0) { throw "download failed: $Url" }
  [IO.File]::Move($tmp, $Path)
}
function Sha256([string]$Path) { (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant() }

# --- MSYS2 base archive ---
$archive = Join-Path $downloads 'msys2-base-x86_64-20261120.tar.xz'
$sumFile = Join-Path $downloads 'msys2-base-x86_64-20261120.tar.xz.sha256'
Fetch $msys2.Base $archive
Fetch $msys2.Sha256Url $sumFile
$published = ((Get-Content -LiteralPath $sumFile -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
$actual = Sha256 $archive
if ($published -ne $msys2.Sha256 -or $actual -ne $msys2.Sha256) { throw "MSYS2 archive hash mismatch: published=$published actual=$actual" }
Write-Host "MSYS2 base archive verified: $actual"

# --- Node.js LTS ---
$nodeZip = Join-Path $downloads 'node-v24.24.0-win-x64.zip'
$nodeSums = Join-Path $downloads 'node-v24.24.0-SHASUMS256.txt'
Fetch $node.Base $nodeZip
Fetch $node.Sums $nodeSums
$nodeLine = Get-Content -LiteralPath $nodeSums | Where-Object { $_ -match '\snode-v24\.24\.0-win-x64\.zip$' } | Select-Object -First 1
if (-not $nodeLine) { throw 'Node.js SHASUMS256.txt lacks the win-x64 zip entry' }
$nodeExpected = ($nodeLine -split '\s+')[0].ToLowerInvariant()
$nodeActual = Sha256 $nodeZip
if ($nodeExpected -ne $nodeActual) { throw "Node.js zip hash mismatch: expected=$nodeExpected actual=$nodeActual" }
Write-Host "Node.js archive verified: $nodeActual"

# --- Extract (never overwrite) ---
# The archive's top-level entry is msys64/. Windows tar.exe has no xz filter, so Python's stdlib
# (lzma) expands the already-verified tar.xz to a plain .tar first; tar.exe then unpacks it.
if (-not (Test-Path -LiteralPath (Join-Path $msys2.Target 'usr\bin\bash.exe'))) {
  if ((Test-Path -LiteralPath $msys2.Target) -and (Get-ChildItem -LiteralPath $msys2.Target -Force | Select-Object -First 1)) {
    throw "MSYS2 target exists but is incomplete; inspect manually: $($msys2.Target)"
  }
  $plainTar = Join-Path $downloads 'msys2-base-x86_64-20261120.tar'
  if (-not (Test-Path -LiteralPath $plainTar)) {
    & python -B (Join-Path $PSScriptRoot 'msys2_detar.py')
    if ($LASTEXITCODE -ne 0) { throw 'MSYS2 lzma decompression failed' }
  }
  [IO.Directory]::CreateDirectory($dev) | Out-Null
  & tar.exe -xf $plainTar -C $dev
  if ($LASTEXITCODE -ne 0) { throw 'MSYS2 tar extraction failed' }
  Remove-Item -LiteralPath $plainTar -Force
  if (-not (Test-Path -LiteralPath (Join-Path $msys2.Target 'usr\bin\bash.exe'))) { throw 'MSYS2 extraction did not produce usr\bin\bash.exe' }
  Write-Host "MSYS2 extracted to $($msys2.Target)"
} else { Write-Host "MSYS2 already present: $($msys2.Target)" }
if (-not (Test-Path -LiteralPath $node.Target)) {
  Expand-Archive -LiteralPath $nodeZip -DestinationPath $dev
  if (-not (Test-Path -LiteralPath (Join-Path $node.Target 'node.exe'))) { throw 'Node.js extraction did not produce the expected directory' }
  Write-Host "Node.js extracted to $($node.Target)"
} elseif (-not (Test-Path -LiteralPath (Join-Path $node.Target 'npm.cmd'))) {
  throw "Node.js target exists but is incomplete: $($node.Target)"
} else { Write-Host "Node.js already present: $($node.Target)" }

$record = [ordered]@{
  fetchedAt = (Get-Date).ToString('o')
  proxy = 'existing local proxy (address only, no credentials)'
  msys2 = [ordered]@{ version = $msys2.Version; url = $msys2.Base; sha256 = $actual; target = $msys2.Target; bytes = (Get-Item $archive).Length }
  node = [ordered]@{ version = $node.Version; url = $node.Base; sha256 = $nodeActual; target = $node.Target; bytes = (Get-Item $nodeZip).Length }
  systemPathModified = $false
}
$record | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $PSScriptRoot 'tools-manifest.json') -Encoding UTF8
Write-Host 'PASS downloads verified and extracted; no system PATH, service or installer changes'
