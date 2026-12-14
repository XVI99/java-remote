# Only the publishing PC creates this current-user, non-exportable Windows CNG key.
function Open-DeviceReleaseSigner {
    $name = 'giantsRemote.Windows.DeviceRelease.v1'
    if ([Security.Cryptography.CngKey]::Exists($name)) {
        $key = [Security.Cryptography.CngKey]::Open($name)
    } else {
        $options = [Security.Cryptography.CngKeyCreationParameters]::new()
        $options.ExportPolicy = [Security.Cryptography.CngExportPolicies]::None
        $options.KeyUsage = [Security.Cryptography.CngKeyUsages]::Signing
        $options.Parameters.Add([Security.Cryptography.CngProperty]::new('Length',[BitConverter]::GetBytes([int]3072),0))
        $key = [Security.Cryptography.CngKey]::Create([Security.Cryptography.CngAlgorithm]::Rsa,$name,$options)
    }
    try {
        if ($key.KeySize -lt 3072) { throw 'Invalid device release key' }
        return [Security.Cryptography.RSACng]::new($key)
    } finally { $key.Dispose() }
}

function Publish-DeviceRelease($Signer, [string]$Version, [string]$Package) {
    $digest = (Get-FileHash -LiteralPath $Package -Algorithm SHA256).Hash.ToLowerInvariant()
    $length = (Get-Item -LiteralPath $Package).Length
    if ($Version -notmatch '^[0-9]{14}$' -or $length -gt 512MB) { throw 'Invalid release' }
    $body = "giantsRemote-windows-x64-v1|$Version|$length|$digest"
    $signature = $Signer.SignData([Text.Encoding]::ASCII.GetBytes($body),
        [Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)
    $record = @{version=$Version; length=$length; digest=$digest; signature=[Convert]::ToBase64String($signature)} | ConvertTo-Json -Compress
    $dir = Join-Path $env:LOCALAPPDATA 'JavaRemote/updates'
    [IO.Directory]::CreateDirectory($dir) | Out-Null
    $temp = Join-Path $dir ([Guid]::NewGuid().ToString('N') + '.tmp')
    # Serve the signed bytes even when this machine opened a different EXE.
    # This private staging file is never executed by the updater.
    try {
        [IO.File]::Copy($Package,$temp,$false)
        if ((Get-FileHash -LiteralPath $temp -Algorithm SHA256).Hash -ne $digest) { throw 'Release bytes changed' }
        [IO.File]::Move($temp,(Join-Path $dir 'windows.payload'),$true)
        [IO.File]::WriteAllText($temp,$record,[Text.UTF8Encoding]::new($false))
        [IO.File]::Move($temp,(Join-Path $dir 'windows.json'),$true)
    } finally { [IO.File]::Delete($temp) }
    Write-Output "Signed local device release $Version"
}
