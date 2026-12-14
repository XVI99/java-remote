param([string]$ApplicationJar)
$ErrorActionPreference = 'Stop'
if ($ApplicationJar) {
    $classes = (Resolve-Path -LiteralPath $ApplicationJar).ProviderPath
} else {
    & (Join-Path $PSScriptRoot 'build.ps1')
    if ($LASTEXITCODE -ne 0) { throw 'Build failed.' }
    $classes = Join-Path $PSScriptRoot 'build\classes'
}
$tests = Join-Path $PSScriptRoot 'build\test-classes'
New-Item -ItemType Directory -Force $tests | Out-Null
$suites = @('CoreTest', 'NetworkBridgeTest', 'PrivacyControllerTest', 'TailnetRtcCandidatesTest', 'NativeVideoCheckTest', 'DesktopVideoProfileTest', 'DesktopVideoSessionTest', 'CaptureModeLifecycleTest', 'TailscaleStatusTest', 'SunshineCredentialsTest', 'SunshineManagedProfileTest', 'SunshineBackendTest', 'SunshineDevicesTest', 'SunshineWindowsJobTest')
$suites += @('VirtualDisplaySessionTest', 'VirtualDisplayChannelTest', 'VirtualDisplayModeTest', 'VirtualDisplayHeadlessTest',
    'VirtualDisplayPrivacyTest', 'SunshineUpgradeTest', 'UserAccountTest', 'AccountPeersTest', 'WorkbenchSupervisorTest', 'DeviceUpdatesTest')
$suites += @('TransferStorageTest', 'FileTransfersTest', 'TabletTransferTest', 'TransferClipboardTest')
$suites += @('BrowserTransferTest', 'ControlPairHistoryTest')
$compileSuites = $suites + @('SunshineTestFixture','FileIdentityFixture') # shared fixture, no main()
$testSources = $compileSuites | ForEach-Object { Join-Path $PSScriptRoot ('src\test\java\localremote\' + $_ + '.java') }
& javac -encoding UTF-8 --release 17 -cp $classes -d $tests @testSources
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }
foreach ($test in $suites) {
    & java '-Dfile.encoding=UTF-8' -cp "$classes;$tests" ('localremote.' + $test)
    if ($LASTEXITCODE -ne 0) { throw ($test + ' failed.') }
}
& node --check (Join-Path $PSScriptRoot 'src\main\resources\web\app.js')
if ($LASTEXITCODE -ne 0) { throw 'JS syntax check failed.' }
$webSuites = @('native_video_viewer.cjs','desktop_video_viewer.cjs','viewer_overlays.cjs','webrtc_probe.cjs') | ForEach-Object {
    Join-Path $PSScriptRoot ('tests\' + $_)
}
& node --test @webSuites
if ($LASTEXITCODE -ne 0) { throw 'Viewer mock tests failed.' }
& python -B (Join-Path $PSScriptRoot 'tests\check_public_test.py')
if ($LASTEXITCODE -ne 0) { throw 'Package privacy tests failed.' }
Write-Host 'Tests finished. Synthetic frames only; no real desktop was captured or controlled.'
