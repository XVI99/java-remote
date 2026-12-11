# Read-only: is Sunshine still running, with what command line, and what is it listening on?
$p = @(Get-Process -Name sunshine -ErrorAction SilentlyContinue)
"sunshine processes: $($p.Count)"
foreach ($x in $p) {
  $c = Get-CimInstance Win32_Process -Filter "ProcessId=$($x.Id)"
  "pid=$($x.Id) started=$($x.StartTime.ToString('HH:mm:ss')) path=$($x.Path)"
  "cmdline=$($c.CommandLine)"
}
"--- TCP listeners on Sunshine's port range (47984-48010) ---"
Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
  Where-Object { $_.LocalPort -ge 47984 -and $_.LocalPort -le 48010 } |
  Select-Object LocalAddress, LocalPort, OwningProcess | Sort-Object LocalPort | Format-Table -AutoSize | Out-String -Width 160
"--- UDP endpoints in the same range ---"
Get-NetUDPEndpoint -ErrorAction SilentlyContinue |
  Where-Object { $_.LocalPort -ge 47984 -and $_.LocalPort -le 48010 } |
  Select-Object LocalAddress, LocalPort, OwningProcess | Sort-Object LocalPort | Format-Table -AutoSize | Out-String -Width 160
"--- log tail ---"
$log = 'F:\remoteConnect\java-remote\tools\sunshine-jrc-stage\config\sunshine.log'
if (Test-Path $log) { "size=$((Get-Item $log).Length) modified=$((Get-Item $log).LastWriteTime.ToString('HH:mm:ss'))"; Get-Content $log -Tail 12 }
"--- firewall rules for this program ---"
$rules = @(Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue | Where-Object { $_.Program -match 'sunshine' })
"program rules: $($rules.Count)"
foreach ($r in $rules) { $rule = $r | Get-NetFirewallRule; "$($rule.DisplayName) | $($rule.Enabled) | $($rule.Direction) | $($rule.Action) | $($rule.Profile) | $($r.Program)" }
