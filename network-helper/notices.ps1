# Local-only artifact generator. Run after official module download / verification.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$lines = [IO.File]::ReadAllLines((Join-Path $PSScriptRoot 'linked-modules.txt'))
$out = [Text.StringBuilder]::new()
[void]$out.AppendLine(@'
# Third-party notices — network-helper

This file inventories the Windows amd64 helper's linked Go modules (go list -deps), preserves their available LICENSE/COPYING/NOTICE/COPYRIGHT files, and includes the Go runtime license. It intentionally includes nested licenses even where their code may not be linked. Tailscale is BSD-3-Clause, NOT a license for all of its dependencies.

**Redistribution limitation:** This is a best-effort source-module notice bundle, not a complete license clearance. Embedded web-client assets and source-file-only copyright notices may need additional attribution/license review. No claim is made that this EXE or the surrounding application is cleared for public redistribution. Keep use private until a full embedded-asset/source-header review is completed. No external Tailscale, WireGuard or Wintun executables/DLLs are shipped by this component; a Go import does not imply any service/TUN is installed or used. SDK and caches are build tools, not release contents. Other Java/JDK components have their own obligations outside this helper inventory.

Versions and checksum provenance: see [component audit](network-helper/AUDIT.md), [module lock](network-helper/go.mod), and [checksums](network-helper/go.sum). No third-party source was modified.

## Linked module inventory

'@)
foreach ($line in $lines) { $parts=$line.Split('|'); [void]$out.AppendLine(('* ' + $parts[0] + ' ' + $parts[1])) }
$missing = [Collections.Generic.List[string]]::new()
foreach ($line in $lines) {
    $parts=$line.Split('|'); $name=$parts[0]; $version=$parts[1]; $dir=$parts[2]
    [void]$out.AppendLine("`n## $name $version`n")
    $files = @(Get-ChildItem -LiteralPath $dir -File -Recurse | Where-Object {$_.Name -match '^(LICENSE|COPYING|NOTICE|COPYRIGHT)([.\-_].*)?$'} | Sort-Object FullName)
    if ($files.Count -eq 0) { $missing.Add("$name $version"); [void]$out.AppendLine('**NO STANDALONE LICENSE FOUND: redistribution blocked pending review.**'); continue }
    foreach ($file in $files) { $relative=$file.FullName.Substring($dir.Length+1).Replace('\','/'); [void]$out.AppendLine("### $relative`n"); [void]$out.AppendLine('````text');[void]$out.AppendLine([IO.File]::ReadAllText($file.FullName));[void]$out.AppendLine('````') }
}
[void]$out.AppendLine("`n## Go 1.27.4 runtime / standard library`n")
[void]$out.AppendLine('````text');[void]$out.AppendLine([IO.File]::ReadAllText((Join-Path $root 'tools\go1.27.4\go\LICENSE')));[void]$out.AppendLine('````')
[IO.File]::WriteAllText((Join-Path $root 'THIRD-PARTY-NOTICES.md'),$out.ToString(),[Text.UTF8Encoding]::new($false))
Write-Output "Inventoried $($lines.Count) linked modules; missing standalone licenses: $($missing.Count)"
$missing
