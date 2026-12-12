# Report only aggregate diagnostics. Never output command lines, addresses, or log contents.
$processes = @(Get-Process -Name sunshine -ErrorAction SilentlyContinue)
"Sunshine process count = $($processes.Count)"
foreach ($process in $processes) {
    $tcp = @(Get-NetTCPConnection -OwningProcess $process.Id -State Listen -ErrorAction SilentlyContinue)
    $udp = @(Get-NetUDPEndpoint -OwningProcess $process.Id -ErrorAction SilentlyContinue)
    "TCP listeners = $($tcp.Count), UDP endpoints = $($udp.Count)"
}
