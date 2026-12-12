[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AppImage,
    [Parameter(Mandatory)][string]$Manifest,
    [string]$WorkbenchImage,
    [switch]$VerifyInput,
    [switch]$VerifyCanvasControl,
    [switch]$VerifyCanvasDrag,
    [ValidateRange(1,6)][int]$CanvasDragCount = 1,
    [switch]$VerifyCanvasPointSelection,
    [switch]$VerifyCanvasPointBaseline,
    [switch]$VerifyPairedRecoveryReadiness,
    [switch]$VerifySingleCapabilityProbe,
    [switch]$VerifyCanvasRetirement,
    [switch]$VerifyHeldCanvasInput,
    [ValidateRange(0.5,10.0)][double]$MaximumCanvasReleaseSeconds,
    [switch]$VerifyPrivacySample,
    [switch]$VerifyCaptureLease,
    [switch]$VerifyManagedPrivacy,
    [switch]$VerifyPrivacyDisplaySwitch,
    [switch]$VerifyPrivacyOwnerRecovery,
    [switch]$VerifyDisplaySwitch,
    [switch]$VerifyDisplayReconnect,
    [switch]$VerifyArmedDisplaySwitch,
    [switch]$VerifySwitchHeldInput,
    [switch]$VerifyVersionedRecovery,
    [switch]$VerifyMissingCanvasRecovery,
    [ValidateSet('OLD_SOURCE_STOPPED','NEW_SOURCE_COMMITTED')][string]$DisplaySwitchCrash,
    [switch]$VerifyVirtualFallback,
    [ValidateSet('Extended','Headless')][string]$VirtualDisplay,
    [switch]$VerifyVirtualRecovery,
    [switch]$VerifySelectedSource,
    [switch]$UseFullCurtains,
    [switch]$VerifyEmergencyCurtainRelease,
    [ValidateSet('Primary','Secondary','Canvas')][string]$BindPhysicalDisplay,
    [ValidateSet('720p30','720p60','1080p30','1080p60','1440p30','1440p60')][string]$Quality,
    [ValidateRange(1,60)][int]$TargetMbps = 12,
    [ValidateRange(10,75)][int]$SampleSeconds = 10
)

$ErrorActionPreference = 'Stop'
$imagePath = (Resolve-Path -LiteralPath $AppImage).Path
$manifestPath = (Resolve-Path -LiteralPath $Manifest).Path
if ($VerifyMissingCanvasRecovery) {
    $VerifyVersionedRecovery = $true
}
if ($VirtualDisplay) {
    if (-not $WorkbenchImage -or $BindPhysicalDisplay -or ($Quality -and $Quality -ne '1440p60') -or
            $VerifySelectedSource -or $VerifyCaptureLease -or $VerifyDisplaySwitch -or $VerifyVersionedRecovery -or
            $VerifyVirtualFallback -or $VerifyCanvasControl -or $VerifyCanvasDrag -or $VerifyCanvasPointSelection -or
            $VerifyCanvasPointBaseline -or $VerifyCanvasRetirement -or $VerifyPrivacySample) {
        throw 'The virtual display check requires a disposable Workbench and its own 1440p60 sample.'
    }
    if ($VirtualDisplay -eq 'Headless' -and ($VerifyManagedPrivacy -or $VerifyVirtualRecovery)) {
        throw 'Virtual fallback and physical curtains require a physical desktop.'
    }
    $Quality = '1440p60'
    if (-not $PSBoundParameters.ContainsKey('TargetMbps')) { $TargetMbps = 32 }
}
if ($VerifyVirtualRecovery -and ($VirtualDisplay -ne 'Extended' -or $VerifyManagedPrivacy)) {
    throw 'Virtual recovery requires a separate extended virtual display run.'
}
if ($VerifySelectedSource -and ($BindPhysicalDisplay -notin @('Primary','Secondary') -or -not $Quality -or
        $VerifyDisplaySwitch -or $VerifyCaptureLease -or $VerifyManagedPrivacy)) {
    throw 'Selected-source proof requires a separate fixed physical display sample.'
}
$singleSource = $VerifySelectedSource -or [bool]$VirtualDisplay
if ($VerifyInput -and -not $WorkbenchImage) { throw 'Input verification requires the disposable Workbench build.' }
if ($Quality -and (-not $WorkbenchImage -or $VerifyInput)) {
    throw 'The quality-only check requires a disposable Workbench build and runs in viewing mode.'
}
if (-not $Quality -and $PSBoundParameters.ContainsKey('TargetMbps')) { throw 'Specify a quality profile with TargetMbps.' }
if ($BindPhysicalDisplay -and -not $Quality -and ($BindPhysicalDisplay -ne 'Canvas' -or -not $WorkbenchImage -or $VerifyInput)) {
    throw 'Recovery with display binding requires the disposable Workbench in combined desktop viewing mode.'
}
if ($VerifyCanvasControl -and ($BindPhysicalDisplay -ne 'Canvas' -or -not $Quality)) {
    throw 'Canvas input verification requires a combined desktop quality sample.'
}
if ($VerifyCanvasDrag -and ($BindPhysicalDisplay -ne 'Canvas' -or -not $Quality -or $VerifyCanvasControl -or
        $VerifyCanvasRetirement -or $VerifyPrivacySample -or $VerifyCaptureLease -or $VerifyManagedPrivacy)) {
    throw 'Canvas drag verification requires a separate two-display quality sample.'
}
if ($PSBoundParameters.ContainsKey('CanvasDragCount') -and -not $VerifyCanvasDrag) {
    throw 'Set the drag count only for the cross-display drag verification.'
}
if ($VerifyCanvasPointSelection -and ($BindPhysicalDisplay -ne 'Canvas' -or $Quality -ne '1440p60' -or
        $VerifyCanvasControl -or $VerifyCanvasDrag -or $VerifyCanvasRetirement -or $VerifyPrivacySample -or
        $VerifyCaptureLease -or $VerifyManagedPrivacy -or $VerifyInput)) {
    throw 'Canvas point selection requires its own combined desktop 1440p60 sample.'
}
if ($VerifyCanvasPointBaseline -and ($BindPhysicalDisplay -ne 'Secondary' -or $Quality -ne '1440p60' -or
        $VerifySelectedSource -or $VerifyDisplaySwitch -or $VerifyManagedPrivacy -or $VerifyInput)) {
    throw 'The point-selection baseline requires a direct secondary 1440p60 sample with both motion windows.'
}
if ($VerifyPairedRecoveryReadiness -and (-not $WorkbenchImage -or $VerifyVirtualFallback -or
        ($Quality -and -not $VerifyCanvasPointSelection))) {
    throw 'Paired readiness requires point selection or a Workbench recovery run.'
}
if ($VerifySingleCapabilityProbe -and -not ($VerifyCanvasPointSelection -or $VerifyDisplaySwitch)) {
    throw 'Capability reuse verification requires a physical display switch.'
}
if ($VerifyHeldCanvasInput -and -not $VerifyCanvasRetirement) {
    throw 'Held canvas input requires the canvas retirement sample.'
}
if ($PSBoundParameters.ContainsKey('MaximumCanvasReleaseSeconds') -and -not $VerifyHeldCanvasInput) {
    throw 'The release deadline requires the held keyboard and mouse sample.'
}
if ($VerifyPrivacySample -and ($BindPhysicalDisplay -ne 'Canvas' -or -not $Quality -or $VerifyCanvasControl)) {
    throw 'Privacy sampling requires a combined desktop quality sample in viewing mode.'
}
if ($VerifyCaptureLease -and (-not $BindPhysicalDisplay -or -not $Quality -or $VerifyCanvasControl -or $VerifyPrivacySample)) {
    throw 'Capture lease verification requires a selected physical source in viewing mode.'
}
if ($VerifyManagedPrivacy -and ((-not $BindPhysicalDisplay -and -not $VirtualDisplay) -or -not $Quality -or
        $VerifyCanvasControl -or $VerifyPrivacySample -or $VerifyCaptureLease)) {
    throw 'Managed privacy verification requires its own display sample.'
}
if ($UseFullCurtains -and (-not $VerifyManagedPrivacy -or ($BindPhysicalDisplay -ne 'Canvas' -and $VirtualDisplay -ne 'Extended'))) {
    throw 'Full-screen curtains require the managed privacy check on a combined physical or extended virtual desktop.'
}
if ($VerifyEmergencyCurtainRelease -and -not $UseFullCurtains) {
    throw 'The emergency hotkey check requires the real full-screen curtain guard.'
}
$switchStart = if ($VerifyPrivacyDisplaySwitch) { 'Canvas' } else { 'Primary' }
if ($VerifyDisplaySwitch -and ($BindPhysicalDisplay -ne $switchStart -or -not $Quality -or $VerifyCanvasControl -or
        $VerifyPrivacySample -or $VerifyCaptureLease -or $VerifyManagedPrivacy)) {
    throw "Display switching requires its own quality sample starting on $switchStart."
}
if ($VerifyPrivacyDisplaySwitch -and (-not $VerifyDisplaySwitch -or -not $VerifyDisplayReconnect -or $VerifySwitchHeldInput)) {
    throw 'Privacy during display switching requires the reconnecting canvas sample with its privacy keys.'
}
if ($VerifyPrivacyOwnerRecovery -and ($BindPhysicalDisplay -ne 'Canvas' -or $Quality -or -not $WorkbenchImage -or
        $VerifyInput -or $DisplaySwitchCrash -or $VerifyVirtualFallback -or $VerifyMissingCanvasRecovery)) {
    throw 'Privacy owner recovery requires its own combined physical recovery sample.'
}
$usePrivacyFixture = $VerifyManagedPrivacy -or $VerifyPrivacyDisplaySwitch -or $VerifyPrivacyOwnerRecovery
if ($VerifyArmedDisplaySwitch -and -not $VerifyDisplaySwitch) {
    throw 'Armed display switching requires the physical display switch sample.'
}
if ($VerifyDisplayReconnect -and -not $VerifyDisplaySwitch) {
    throw 'Display reconnection requires the physical display switch sample.'
}
if ($VerifyVersionedRecovery -and ($BindPhysicalDisplay -ne 'Canvas' -or $Quality -or -not $WorkbenchImage -or $VerifyInput)) {
    throw 'Versioned recovery requires the combined physical desktop recovery sample.'
}
if ($DisplaySwitchCrash -and ($BindPhysicalDisplay -ne 'Canvas' -or $Quality -or -not $WorkbenchImage -or
        $VerifyInput -or $VerifyVersionedRecovery -or $VerifyVirtualFallback -or $VerifyCanvasPointSelection)) {
    throw 'The display-switch crash test requires its own combined physical desktop recovery sample.'
}
if ($VerifyVirtualFallback -and ($BindPhysicalDisplay -ne 'Canvas' -or $Quality -or -not $WorkbenchImage -or
        $VerifyInput -or $VerifyVersionedRecovery)) {
    throw 'Virtual fallback requires its own combined physical recovery check.'
}
if($VerifySwitchHeldInput -and -not $VerifyDisplaySwitch){throw 'Held input requires the display switch test.'}
if ($VerifyCanvasRetirement -and ($BindPhysicalDisplay -ne 'Canvas' -or -not $Quality -or
        $VerifyCanvasControl -or $VerifyPrivacySample -or $VerifyManagedPrivacy -or $VerifyCaptureLease)) {
    throw 'Canvas retirement requires its own combined desktop quality sample.'
}
if ($VerifyCanvasRetirement) {
    Add-Type -Namespace JavaRemote.Verification -Name Keys -MemberDefinition @'
        [System.Runtime.InteropServices.DllImport("user32.dll")]
        public static extern short GetAsyncKeyState(int key);
        [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
        private struct Point { public int X; public int Y; }
        [System.Runtime.InteropServices.DllImport("user32.dll")]
        private static extern bool GetPhysicalCursorPos(out Point point);
        [System.Runtime.InteropServices.DllImport("user32.dll")]
        private static extern bool SetPhysicalCursorPos(int x, int y);
        public static void RestorePointer(int x, int y, int lastX, int lastY) {
            if (GetPhysicalCursorPos(out Point point) && point.X == lastX && point.Y == lastY)
                SetPhysicalCursorPos(x, y);
        }
'@
}
$root = (New-Item -ItemType Directory -Path (Join-Path $env:TEMP ('JavaRemote-proof-' + [Guid]::NewGuid().ToString('N')))).FullName
if ($WorkbenchImage) {
    $viewerExe = (Resolve-Path -LiteralPath $WorkbenchImage).Path
    if ($singleSource -and -not ([Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($viewerExe)).
            Contains('JavaRemote single display marker reached the decoder'))) {
        throw 'Use a verification client with the single-display decoding probe.'
    }
    $viewerDir = (New-Item -ItemType Directory -Path (Join-Path $root 'JavaRemote-workbench-qa-client')).FullName
    New-Item -ItemType File -Path (Join-Path $viewerDir 'portable.dat') | Out-Null
    $viewerLog = Join-Path $viewerDir 'workbench.log'
}
$image = Join-Path $root 'JavaRemote'
Copy-Item -LiteralPath $imagePath -Destination $image -Recurse
$configPath = Join-Path $image 'app/JavaRemote.cfg'
$config = [IO.File]::ReadAllText($configPath)
$expected = 'app.mainclass=localremote.DesktopLauncher'
if (-not $config.Contains($expected)) { throw 'Expected an unmodified JavaRemote launcher configuration.' }
[IO.File]::WriteAllText($configPath, $config.Replace($expected, 'app.mainclass=localremote.RecoveryFixture'), [Text.UTF8Encoding]::new($false))
$classes = Join-Path $root 'classes'
New-Item -ItemType Directory -Path $classes | Out-Null
$jar = Join-Path $image 'app/java-remote-desktop.jar'
$jna = Join-Path $image 'app/jna-5.17.0.jar'
& javac.exe -encoding UTF-8 --release 17 -cp "$jar;$jna" -d $classes `
    (Join-Path $PSScriptRoot 'RecoveryFixture.java') (Join-Path $PSScriptRoot 'CanvasPrivacyFixture.java') `
    (Join-Path $PSScriptRoot 'ManagedPrivacyFixture.java')
if ($LASTEXITCODE -ne 0) { throw 'The fixture failed to compile.' }
& jar.exe --update --file $jar -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'Could not install the fixture into the isolated image.' }

function Wait-Record([string]$Name, [int]$Seconds) {
    $marker = Join-Path $root $Name
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        $errorFile = Join-Path $root 'fixture-error.txt'
        if (Test-Path -LiteralPath $errorFile) { throw (Get-Content -LiteralPath $errorFile -Raw) }
        if (Test-Path -LiteralPath $marker) {
            try { return (Get-Content -LiteralPath $marker -Raw | ConvertFrom-Json) }
            catch { }
        }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    $restoreError = Join-Path $root 'restore-error.txt'
    if (Test-Path -LiteralPath $restoreError) { throw (Get-Content -LiteralPath $restoreError -Raw) }
    throw "Timeout awaiting $Name under $root"
}

function Wait-StreamLog([string]$Message, [int]$Count, [int]$Seconds, [string]$LogPath = $viewerLog) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        foreach ($name in 'fixture-error.txt','restore-error.txt') {
            $errorFile = Join-Path $root $name
            if (Test-Path -LiteralPath $errorFile) { throw (Get-Content -LiteralPath $errorFile -Raw) }
        }
        $matches = @(Select-String -LiteralPath $LogPath -SimpleMatch $Message -ErrorAction SilentlyContinue)
        if ($matches.Count -ge $Count) { return $matches[$Count - 1].Line }
        if ($viewer.HasExited) { throw "The verification viewer exited. See $viewerLog" }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Expected $Count occurrences of '$Message'. See $LogPath"
}

function Assert-PairedRecoveryReadiness {
    # Inspect the log in memory because launch URLs contain per-session credentials.
    $lines = @(Get-Content -LiteralPath $viewerLog)
    $probes = @($lines | Select-String -SimpleMatch 'JavaRemote verified paired host readiness for recovery')
    $launches = @($lines | Select-String -Pattern 'Executing request:.*(/launch|/resume)\?')
    if ($probes.Count -ne 1 -or $launches.Count -ne 2 -or $probes[0].LineNumber -le $launches[0].LineNumber -or
            $probes[0].LineNumber -ge $launches[1].LineNumber) {
        throw 'Expected authenticated readiness between the original request and the single recovery request.'
    }
    Write-Output 'PASS the viewer waited for the paired host before its only recovery launch'
}

function Send-PrivacyKey([int]$Sequence,[string]$Action) {
    $key = "privacy-key-$Sequence"
    New-Item -ItemType File -Path (Join-Path $viewerDir "$key-$Action") | Out-Null
    $deadline = [DateTime]::UtcNow.AddSeconds(5)
    do {
        if (Test-Path -LiteralPath (Join-Path $viewerDir "$key.sent")) { return }
        if ($viewer.HasExited) { throw 'The verification viewer exited before sending the privacy request.' }
        Start-Sleep -Milliseconds 120
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "The viewer did not dispatch $key."
}

function Wait-PrivacyState([scriptblock]$Check,[int]$Seconds,[string]$Description) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        $observed = Wait-Record 'managed-privacy.json' 2
        if (& $Check $observed) { return }
        Start-Sleep -Milliseconds 150
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Managed privacy did not reach $Description. Last state: $($observed | ConvertTo-Json -Compress)"
}

$exe = Join-Path $image 'JavaRemote.exe'
$fixtureMode = if ($Quality) { '--test-quality' } else { '--test-recovery' }
if ($BindPhysicalDisplay) { $fixtureMode += '-' + $BindPhysicalDisplay.ToLowerInvariant() }
$profileName = if ($Quality) { $Quality } else { '1080p30' }
$height, $frameRate = $profileName -split 'p'
$width = @{'720'=1280; '1080'=1920; '1440'=2560}[$height]
$arguments = '{0} "{1}" "{2}"' -f $fixtureMode, $manifestPath, $root
if ($VerifyPrivacySample) { New-Item -ItemType File -Path (Join-Path $root 'privacy-sample.request') | Out-Null }
if ($VerifyCaptureLease) { New-Item -ItemType File -Path (Join-Path $root 'capture-lease.request') | Out-Null }
if ($usePrivacyFixture) { New-Item -ItemType File -Path (Join-Path $root 'managed-privacy.request') | Out-Null }
if ($UseFullCurtains) { New-Item -ItemType File -Path (Join-Path $root 'full-curtains.request') | Out-Null }
if ($VerifyDisplaySwitch) { New-Item -ItemType File -Path (Join-Path $root 'display-switch.request') | Out-Null }
if ($VerifyArmedDisplaySwitch) { New-Item -ItemType File -Path (Join-Path $root 'armed-display-switch.request') | Out-Null }
if ($VerifySwitchHeldInput) { New-Item -ItemType File -Path (Join-Path $root 'display-switch-key.request') | Out-Null }
if ($VerifyVersionedRecovery) { New-Item -ItemType File -Path (Join-Path $root 'versioned-recovery.request') | Out-Null }
if ($VerifyMissingCanvasRecovery) { New-Item -ItemType File -Path (Join-Path $root 'missing-canvas.request') | Out-Null }
if ($VerifyVirtualFallback) { New-Item -ItemType File -Path (Join-Path $root 'virtual-fallback.request') | Out-Null }
if ($singleSource) { New-Item -ItemType File -Path (Join-Path $root 'single-source.request') | Out-Null }
if ($VirtualDisplay) { Set-Content -LiteralPath (Join-Path $root 'live-virtual.request') -Value $VirtualDisplay -Encoding ascii }
if ($VerifyVirtualRecovery) { New-Item -ItemType File -Path (Join-Path $root 'verify-live-virtual-recovery.request') | Out-Null }
if ($VerifyCanvasDrag) { New-Item -ItemType File -Path (Join-Path $root 'canvas-drag.request') | Out-Null }
if ($VerifyCanvasPointSelection -or $DisplaySwitchCrash) { New-Item -ItemType File -Path (Join-Path $root 'canvas-pick.request') | Out-Null }
if ($DisplaySwitchCrash) { Set-Content -LiteralPath (Join-Path $root 'switch-crash.request') -Value $DisplaySwitchCrash -Encoding ascii }
if ($VerifyCanvasPointBaseline) { New-Item -ItemType File -Path (Join-Path $root 'canvas-pick-baseline.request') | Out-Null }
$initialProcess = Start-Process -FilePath $exe -WorkingDirectory $image -WindowStyle Hidden -PassThru -ArgumentList $arguments
$viewer = $null
$inputProblem = $null
$firstFrame = 'JavaRemote first video frame reached the renderer'
$videoFormat = 'Video stream is {0}x{1}x{2}' -f $width, $height, $frameRate
Write-Output "RECOVERY_TEST=$root"
try {
    $initial = Wait-Record 'initial.json' $(if($VirtualDisplay){90}else{55})
    $owner = Get-CimInstance Win32_Process -Filter "ProcessId = $($initial.javaPid)"
    if (-not $owner -or $owner.ExecutablePath -ne $exe -or
        ($initial.javaPid -ne $initialProcess.Id -and $owner.ParentProcessId -ne $initialProcess.Id)) {
        throw 'The initial JVM owner is not the invoked JavaRemote app image.'
    }
    $priorSunshine = Get-Process -Id $initial.sunshinePid
    if ($DisplaySwitchCrash -or $VerifyArmedDisplaySwitch -or $VerifyMissingCanvasRecovery) {
        $originalRecoveryFolder = Get-ChildItem -Directory -LiteralPath (Join-Path $root 'host/config') -Filter 'jrc-recovery-*'
        if (@($originalRecoveryFolder).Count -ne 1) { throw 'The original display must have one recovery guard.' }
        $originalGuard = Get-Content -Raw -LiteralPath (Join-Path $originalRecoveryFolder.FullName 'watching.json') | ConvertFrom-Json
        $grantFile = Join-Path $originalRecoveryFolder.FullName 'authorization.dpapi'
        $selectionFile = Join-Path $originalRecoveryFolder.FullName 'physical-selection.dpapi'
        $originalGrantHash = (Get-FileHash -LiteralPath $grantFile).Hash
        $originalSelectionHash = (Get-FileHash -LiteralPath $selectionFile).Hash
    }
    if ($WorkbenchImage) {
        $priorProbeDir = $env:JRC_WORKBENCH_VERIFY_DIR
        $priorProbeMode = $env:JRC_WORKBENCH_VERIFY_RECONNECT
        $priorProbeInput = $env:JRC_WORKBENCH_VERIFY_INPUT
        $priorQuality = $env:JRC_WORKBENCH_VERIFY_QUALITY
        $priorBitrate = $env:JRC_WORKBENCH_VERIFY_MBPS
        $priorCanvas = $env:JRC_WORKBENCH_VERIFY_CANVAS
        $priorPrivacy = $env:JRC_WORKBENCH_VERIFY_PRIVACY
        $priorPrivacyKeys = $env:JRC_WORKBENCH_VERIFY_PRIVACY_DIR
        $priorDisplaySwitch = $env:JRC_WORKBENCH_VERIFY_DISPLAY_SWITCH
        $priorDisplayReconnect = $env:JRC_WORKBENCH_VERIFY_DISPLAY_RECONNECT
        $priorSwitchKey = $env:JRC_WORKBENCH_VERIFY_SWITCH_KEY
        try {
            $env:JRC_WORKBENCH_VERIFY_DIR = $viewerDir
            $env:JRC_WORKBENCH_VERIFY_RECONNECT = '1'
            $env:JRC_WORKBENCH_VERIFY_INPUT = if ($VerifyInput -or $VerifyCanvasControl -or $VerifyCanvasDrag -or $VerifyCanvasPointSelection -or $DisplaySwitchCrash -or $usePrivacyFixture -or $VerifySwitchHeldInput -or $VerifyCanvasRetirement -or $singleSource) { '1' } else { $null }
            $env:JRC_WORKBENCH_VERIFY_QUALITY = $profileName
            $env:JRC_WORKBENCH_VERIFY_MBPS = [string]$TargetMbps
            $env:JRC_WORKBENCH_VERIFY_CANVAS = $null
            $env:JRC_WORKBENCH_VERIFY_PRIVACY = $null
            $env:JRC_WORKBENCH_VERIFY_PRIVACY_DIR = if ($usePrivacyFixture) { $viewerDir } else { $null }
            $env:JRC_WORKBENCH_VERIFY_DISPLAY_SWITCH = if (($VerifyDisplaySwitch -and -not $VerifyDisplayReconnect) -or $VerifyVirtualFallback) { '1' } else { $null }
            $env:JRC_WORKBENCH_VERIFY_DISPLAY_RECONNECT = if ($VerifyDisplayReconnect) { '1' } else { $null }
            $env:JRC_WORKBENCH_VERIFY_SWITCH_KEY = if ($VerifySwitchHeldInput -or ($VerifyCanvasRetirement -and -not $VerifyHeldCanvasInput)) { '1' } else { $null }
            if ($singleSource) {
                $markerLayout = Wait-Record 'single-marker.json' 3
                $env:JRC_WORKBENCH_VERIFY_PRIVACY = $markerLayout | ConvertTo-Json -Compress -Depth 4
                if (-not $VerifyManagedPrivacy) {
                    $inputLayout = Wait-Record 'single-input.json' 3
                    $inputLayout | Add-Member -NotePropertyName videoWidth -NotePropertyValue $width
                    $inputLayout | Add-Member -NotePropertyName videoHeight -NotePropertyValue ([int]$height)
                    $env:JRC_WORKBENCH_VERIFY_CANVAS = $inputLayout | ConvertTo-Json -Compress -Depth 4
                }
            } elseif ($VerifyPrivacySample -or $VerifyCanvasControl -or $UseFullCurtains -or $VerifyCanvasDrag -or
                    $VerifyCanvasPointSelection -or $DisplaySwitchCrash -or $VerifyHeldCanvasInput) {
                $inputLayout = Wait-Record 'canvas-input.json' 3
                if ($VerifyPrivacySample -or $UseFullCurtains) {
                    $env:JRC_WORKBENCH_VERIFY_PRIVACY = $inputLayout | ConvertTo-Json -Compress -Depth 4
                } else {
                    $inputLayout | Add-Member -NotePropertyName videoWidth -NotePropertyValue $width
                    $inputLayout | Add-Member -NotePropertyName videoHeight -NotePropertyValue ([int]$height)
                    if ($VerifyCanvasDrag) {
                        if ($inputLayout.points.Count -ne 2) { throw 'Canvas drag verification requires two physical outputs.' }
                        $inputLayout | Add-Member -NotePropertyName interaction -NotePropertyValue 'drag'
                        $inputLayout | Add-Member -NotePropertyName dragCount -NotePropertyValue $CanvasDragCount
                    } elseif ($VerifyCanvasPointSelection -or $DisplaySwitchCrash) {
                        $inputLayout | Add-Member -NotePropertyName interaction -NotePropertyValue 'pick'
                    } elseif ($VerifyHeldCanvasInput) {
                        $inputLayout | Add-Member -NotePropertyName interaction -NotePropertyValue 'hold'
                    }
                    $env:JRC_WORKBENCH_VERIFY_CANVAS = $inputLayout | ConvertTo-Json -Compress -Depth 4
                }
            }
            $viewer = Start-Process -FilePath $viewerExe -WorkingDirectory $viewerDir -WindowStyle Hidden -PassThru `
                -RedirectStandardOutput (Join-Path $viewerDir 'viewer.out') -RedirectStandardError $viewerLog
        } finally {
            $env:JRC_WORKBENCH_VERIFY_DIR = $priorProbeDir
            $env:JRC_WORKBENCH_VERIFY_RECONNECT = $priorProbeMode
            $env:JRC_WORKBENCH_VERIFY_INPUT = $priorProbeInput
            $env:JRC_WORKBENCH_VERIFY_QUALITY = $priorQuality
            $env:JRC_WORKBENCH_VERIFY_MBPS = $priorBitrate
            $env:JRC_WORKBENCH_VERIFY_CANVAS = $priorCanvas
            $env:JRC_WORKBENCH_VERIFY_PRIVACY = $priorPrivacy
            $env:JRC_WORKBENCH_VERIFY_PRIVACY_DIR = $priorPrivacyKeys
            $env:JRC_WORKBENCH_VERIFY_DISPLAY_SWITCH = $priorDisplaySwitch
            $env:JRC_WORKBENCH_VERIFY_DISPLAY_RECONNECT = $priorDisplayReconnect
            $env:JRC_WORKBENCH_VERIFY_SWITCH_KEY = $priorSwitchKey
        }
        Wait-StreamLog $firstFrame 1 42
        if (-not (Test-Path -LiteralPath (Join-Path $viewerDir 'paired.json'))) { throw 'The new pairing was not confirmed.' }
        Wait-StreamLog $videoFormat 1 2
        Write-Output "PASS fresh Workbench paired and presented video at the selected $profileName quality"
        if ($VerifyInput) {
            try {
                Wait-StreamLog 'JavaRemote verified loopback keyboard down/up and released input' 1 6
                Wait-StreamLog 'JavaRemote verified loopback mouse down/up and released input' 1 2
            } catch { $inputProblem = $_.Exception.Message }
        }
    }
    $initialOwner = Get-Process -Id $initial.javaPid
    $hostLog = Join-Path $root 'host/config/sunshine.log'
    if ($VirtualDisplay) {
        $virtualProof = Wait-Record 'virtual.json' 3
        if ($virtualProof.width -ne 2560 -or $virtualProof.height -ne 1440 -or
                $virtualProof.primary -ne ($VirtualDisplay -eq 'Headless')) {
            throw 'The verified Windows virtual display did not match the requested mode.'
        }
        Wait-StreamLog 'JavaRemote virtual desktop produced live pixels 2560x1440' 1 5 $hostLog
        Write-Output "PASS Windows and Sunshine identified the owned QHD virtual source at $($virtualProof.refreshNumerator)/$($virtualProof.refreshDenominator) Hz"
    }
    if ($BindPhysicalDisplay) {
        $display = Wait-Record 'display.json' 3
        $sourceEvidence = if ($BindPhysicalDisplay -eq 'Canvas') {
            'JavaRemote combined desktop produced live pixels {0}x{1} at {2},{3} from {4} physical displays' -f $display.width, $display.height, $display.x, $display.y, $display.count
        } else {
            'JavaRemote display target produced live pixels {0}x{1} at {2},{3}' -f $display.width, $display.height, $display.x, $display.y
        }
        $priorSources = @(Select-String -LiteralPath $hostLog -SimpleMatch $sourceEvidence | ForEach-Object Line)
        if (-not $priorSources.Count) { throw "Sunshine did not prove the requested capture source: $sourceEvidence" }
        Write-Output $sourceEvidence
    }
    if ($Quality) {
        if ($VerifyCanvasPointSelection) {
            Wait-StreamLog 'JavaRemote tested selection in the canvas gap' 1 7 | Out-Null
            Start-Sleep -Milliseconds 900
            if ($priorSunshine.HasExited -or (Test-Path -LiteralPath (Join-Path $root 'switched-1.json'))) {
                throw 'The screen selection gap changed the active source.'
            }
            Wait-StreamLog 'JavaRemote selected the secondary display in the canvas' 1 8 | Out-Null
            $pickStarted = [Diagnostics.Stopwatch]::StartNew()
            $switched = Wait-Record 'switched-1.json' 26
            if ($switched.instance -ne $initial.instance -or $switched.pid -eq $priorSunshine.Id -or
                    -not $priorSunshine.WaitForExit(3000) -or $initialOwner.HasExited) {
                throw 'The pick did not replace the owned engine while retaining the original JavaRemote instance.'
            }
            $priorSunshine = Get-Process -Id $switched.pid
            Wait-StreamLog $firstFrame 2 36 | Out-Null
            Wait-StreamLog $videoFormat 2 3 | Out-Null
            $sourceProof = 'JavaRemote display target produced live pixels {0}x{1} at {2},{3}' -f $switched.width,$switched.height,$switched.x,$switched.y
            Wait-StreamLog $sourceProof 1 5 $hostLog
            if ($switched.canvasNominations -ne 1) {
                throw 'Expected one valid live-canvas nomination.'
            }
            if ($VerifySingleCapabilityProbe -and $switched.capabilityProbes -ne 1) {
                throw 'The source switch should retain the single verified capability probe.'
            }
            $viewer.Refresh()
            if ($viewer.MainWindowTitle -notlike 'JavaRemote · 观看模式*' -or
                    (Test-Path -LiteralPath (Join-Path $root 'canvas-clicks.log'))) {
                throw 'A selection was forwarded as input or the new source did not start in viewing mode.'
            }
            if ($VerifyPairedRecoveryReadiness) { Assert-PairedRecoveryReadiness }
            if ($VerifySingleCapabilityProbe) { Write-Output 'PASS a single capability probe covered both physical sources' }
            Write-Output ('PASS point selection reused the original pairing and automatically displayed the secondary source in {0:N2}s' -f $pickStarted.Elapsed.TotalSeconds)
        }
        if ($singleSource) {
            Wait-StreamLog 'JavaRemote single display marker reached the decoder' 1 8
            if (-not $VerifyManagedPrivacy) {
                Wait-StreamLog 'JavaRemote verified native canvas pointer mapping' 1 8
                $clicks = @(Get-Content -LiteralPath (Join-Path $root 'canvas-clicks.log'))
                if ($clicks.Count -ne 2 -or $clicks[0] -notmatch '^display-[0-9]+ down$' -or
                        $clicks[1] -ne ($clicks[0] -replace ' down$',' up')) {
                    throw 'The selected display did not receive exactly one middle click.'
                }
                New-Item -ItemType File -Path (Join-Path $root 'privacy-exclude.request') | Out-Null
                Wait-StreamLog 'JavaRemote single display marker changed during capture' 1 8
                New-Item -ItemType File -Path (Join-Path $root 'privacy-restore.request') | Out-Null
                Wait-StreamLog 'JavaRemote single display marker completed' 1 8
            }
        }
        if ($VerifyCanvasRetirement) {
            $hold = if ($VerifyHeldCanvasInput) {
                Wait-StreamLog 'JavaRemote observed held X2 and F13 on the desktop canvas' 1 10
            } else {
                Wait-StreamLog 'JavaRemote observed a held F13 before switching displays' 1 6
            }
            Write-Output $hold
            $pointer = [regex]::Match($hold,'from (-?[0-9]+),(-?[0-9]+) at (-?[0-9]+),(-?[0-9]+)')
            if ([JavaRemote.Verification.Keys]::GetAsyncKeyState(0x7c) -ge 0 -or
                    ($VerifyHeldCanvasInput -and (-not $pointer.Success -or [JavaRemote.Verification.Keys]::GetAsyncKeyState(0x06) -ge 0))) {
                throw 'Windows did not observe the requested held input before the viewer was terminated.'
            }
            if ($MaximumCanvasReleaseSeconds) {
                $normalControl = [Diagnostics.Stopwatch]::StartNew()
                do {
                    if ($viewer.HasExited -or [JavaRemote.Verification.Keys]::GetAsyncKeyState(0x7c) -ge 0 -or
                            [JavaRemote.Verification.Keys]::GetAsyncKeyState(0x06) -ge 0) {
                        throw 'The host released held input while the viewer was still sending control traffic.'
                    }
                    Start-Sleep -Milliseconds 80
                } while ($normalControl.Elapsed.TotalSeconds -lt 3)
                Write-Output 'PASS held keyboard and mouse stayed pressed for three seconds with normal control traffic'
            }
            $cleanup = [Diagnostics.Stopwatch]::StartNew()
            Stop-Process -InputObject $viewer -Force
            if (-not $viewer.WaitForExit(2000)) { throw 'The disposable viewer did not exit.' }
            $retirementEvidence = 'JavaRemote released held input from a retired desktop canvas'
            $retired = $false
            do {
                $inputReleased = [JavaRemote.Verification.Keys]::GetAsyncKeyState(0x7c) -ge 0 -and
                    (-not $VerifyHeldCanvasInput -or [JavaRemote.Verification.Keys]::GetAsyncKeyState(0x06) -ge 0)
                $retired = $inputReleased -and (Select-String -LiteralPath $hostLog -SimpleMatch $retirementEvidence -Quiet)
                if (-not $retired) { Start-Sleep -Milliseconds 80 }
            } while (-not $retired -and $cleanup.Elapsed.TotalSeconds -lt 15)
            if (-not $retired -or $priorSunshine.HasExited) {
                throw 'The live host did not release the retired canvas input.'
            }
            $releaseSeconds = $cleanup.Elapsed.TotalSeconds
            $heldInput = if ($VerifyHeldCanvasInput) {'F13 and X2'} else {'F13'}
            if ($VerifyHeldCanvasInput) {
                [JavaRemote.Verification.Keys]::RestorePointer([int]$pointer.Groups[1].Value,[int]$pointer.Groups[2].Value,
                    [int]$pointer.Groups[3].Value,[int]$pointer.Groups[4].Value)
            }
            if ($MaximumCanvasReleaseSeconds -and ($releaseSeconds -gt $MaximumCanvasReleaseSeconds -or
                    -not (Select-String -LiteralPath $hostLog -SimpleMatch 'JavaRemote canvas control heartbeat expired' -Quiet))) {
                throw ('The authenticated control heartbeat did not release input within {0:N2}s. Observed {1:N2}s.' -f $MaximumCanvasReleaseSeconds,$releaseSeconds)
            }
            Write-Output ('PASS Windows released held {0} {1:N2}s after forced viewer exit while Sunshine stayed running' -f $heldInput,$releaseSeconds)
            New-Item -ItemType File -Path (Join-Path $root 'stop.request') | Out-Null
            Wait-Record 'stopped.json' 24 | Out-Null
            if (-not $initialOwner.WaitForExit(5000) -or -not $priorSunshine.WaitForExit(5000)) {
                throw 'Explicit stop did not end the disposable stream host.'
            }
            return
        }
        if ($VerifyDisplaySwitch) {
            if($VerifySwitchHeldInput){Wait-StreamLog 'JavaRemote observed a held F13 before switching displays' 1 7}
            $privacyKey = 1
            for ($step=1; $step -le 2; ++$step) {
                if ($VerifyPrivacyDisplaySwitch) {
                    New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
                    Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.message.StartsWith('已授权')} 5 'fresh display authorization'
                    Send-PrivacyKey $privacyKey 'on'
                    $privacyKey++
                    Wait-PrivacyState {param($s) $s.phase -eq 'ON' -and $s.alive -and $s.starts -eq $step} 10 'active privacy guard before the switch'
                }
                New-Item -ItemType File -Path (Join-Path $root "switch-$step.request") | Out-Null
                $switched=Wait-Record "switched-$step.json" 30
                if ($VerifySingleCapabilityProbe -and $switched.capabilityProbes -ne 1) {
                    throw 'The source switch should retain the single verified capability probe.'
                }
                if ($VerifyArmedDisplaySwitch) {
                    $finalizedGuard = Get-Content -Raw -LiteralPath (Join-Path $originalRecoveryFolder.FullName 'watching.json') | ConvertFrom-Json
                    $selectionHash = (Get-FileHash -LiteralPath $selectionFile).Hash
                    if ($finalizedGuard.pid -ne $originalGuard.pid -or $finalizedGuard.started -ne $originalGuard.started -or
                            (Get-FileHash -LiteralPath $grantFile).Hash -ne $originalGrantHash -or $selectionHash -eq $originalSelectionHash) {
                        throw 'Display switching did not keep the original guard and confirm each new physical source.'
                    }
                    $originalSelectionHash = $selectionHash
                }
                if ($switched.instance -ne $initial.instance -or $switched.pid -eq $priorSunshine.Id -or
                    -not $priorSunshine.WaitForExit(3000) -or $initialOwner.HasExited) {
                    throw 'The switch did not replace the owned engine while retaining the original JavaRemote instance.'
                }
                $priorSunshine=Get-Process -Id $switched.pid
                if($step -eq 1 -and $VerifySwitchHeldInput -and -not $switched.oldInputReleased){
                    throw 'The previous held keyboard input was not released.'
                }
                if ($VerifyDisplayReconnect) {
                    Wait-StreamLog 'JavaRemote received an authenticated display switch notification' $step 10
                    Wait-StreamLog 'JavaRemote verified paired host readiness for recovery' $step 20
                } else {
                    New-Item -ItemType File -Path (Join-Path $viewerDir "switch-connect-$step.request") | Out-Null
                }
                Wait-StreamLog $firstFrame ($step+1) 36
                Wait-StreamLog $videoFormat ($step+1) 3
                $switchedPixels=if($step -eq 1){
                    'JavaRemote display target produced live pixels {0}x{1} at {2},{3}' -f $switched.width,$switched.height,$switched.x,$switched.y
                }else{
                    'JavaRemote combined desktop produced live pixels {0}x{1} at {2},{3} from {4} physical displays' -f $switched.width,$switched.height,$switched.x,$switched.y,$switched.count
                }
                Wait-StreamLog $switchedPixels 1 4 $hostLog
                $viewer.Refresh()
                if($viewer.MainWindowTitle -notlike 'JavaRemote · 观看模式*'){
                    throw 'The recovered view did not begin in the read-only viewing mode.'
                }
                if ($VerifyPrivacyDisplaySwitch) {
                    Wait-Record "privacy-released-$step.json" 3 | Out-Null
                    Send-PrivacyKey $privacyKey 'on'
                    $privacyKey++
                    Start-Sleep -Milliseconds 600
                    Wait-PrivacyState {param($s) -not $s.authorized -and -not $s.alive -and $s.starts -eq $step} 4 'replacement capture refuses the prior privacy grant'
                    Write-Output "PASS switch $step released its guard before stopping the old source and requires fresh local consent"
                }
                Write-Output "PASS display switch $step reused the original pairing and started in viewing mode"
            }
            if ($VerifySingleCapabilityProbe) { Write-Output 'PASS a single capability probe covered both physical displays and their canvas' }
            if ($VerifyArmedDisplaySwitch) { Write-Output 'PASS the original guard stayed active across both display switches' }
        }
        if ($VerifyManagedPrivacy) {
            if($UseFullCurtains -and -not $singleSource){
                Wait-StreamLog 'JavaRemote privacy sample: initial marker reached the decoder on every screen' 1 8
            }
            Send-PrivacyKey 1 'on'
            Start-Sleep -Milliseconds 600
            Wait-PrivacyState {param($s) -not $s.authorized -and $s.starts -eq 0} 3 'pre-authorization refusal'
            New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
            Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.starts -eq 0 -and $s.message.StartsWith('已授权')} 5 'authorization without a guard'
            Send-PrivacyKey 2 'on'
            Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'ON' -and $s.starts -eq 1 -and $s.alive} 11 'F7 activation'
            if ($UseFullCurtains) {
                New-Item -ItemType File -Path (Join-Path $root 'privacy-exclude.request') | Out-Null
                if ($singleSource) {
                    Wait-StreamLog 'JavaRemote single display marker changed during capture' 1 6
                    Write-Output 'PASS the real guard covered the physical displays while Qt decoded new virtual-display pixels'
                } else {
                    Wait-StreamLog 'JavaRemote privacy sample: new backing pixels reached the decoder through the local covers' 1 6
                    Write-Output 'PASS the real guard confirmed the physical covers and Qt decoded new pixels from both displays'
                }
                Send-PrivacyKey 3 'off'
                Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.starts -eq 1 -and -not $s.alive} 8 'physical curtain release'
                New-Item -ItemType File -Path (Join-Path $root 'privacy-restore.request') | Out-Null
                $restoredMarker = if ($singleSource) {'JavaRemote single display marker completed'} else {
                    'JavaRemote privacy sample: restored marker reached the decoder on every screen'
                }
                Wait-StreamLog $restoredMarker 1 8
                Send-PrivacyKey 4 'on'
                Wait-PrivacyState {param($s) $s.phase -eq 'ON' -and $s.starts -eq 2 -and $s.alive} 11 'physical curtain reactivation'
                $expectedStarts = 2
                if ($VerifyEmergencyCurtainRelease) {
                    New-Item -ItemType File -Path (Join-Path $root 'managed-emergency.request') | Out-Null
                    Wait-PrivacyState {param($s) -not $s.authorized -and -not $s.alive -and
                        $s.starts -eq 2 -and $s.message.StartsWith('已在本机紧急解除')} 8 'local hotkey release'
                    Send-PrivacyKey 5 'on'
                    Wait-PrivacyState {param($s) -not $s.authorized -and $s.starts -eq 2 -and -not $s.alive} 3 'refusal after local hotkey'
                    New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
                    Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and
                        $s.starts -eq 2 -and $s.message.StartsWith('已授权')} 5 'fresh authorization after local hotkey'
                    Send-PrivacyKey 6 'on'
                    Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'ON' -and
                        $s.starts -eq 3 -and $s.alive} 11 'physical curtain reactivation after fresh authorization'
                    $expectedStarts = 3
                    Write-Output 'PASS the Windows emergency hotkey released the guard and required new local authorization'
                }
            } else {
                Send-PrivacyKey 3 'off'
                Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.starts -eq 1 -and -not $s.alive} 6 'Shift+F7 release'
                Send-PrivacyKey 4 'on'
                Wait-PrivacyState {param($s) $s.phase -eq 'ON' -and $s.starts -eq 2 -and $s.alive} 6 'verified reactivation'
                New-Item -ItemType File -Path (Join-Path $root 'managed-revoke.request') | Out-Null
                Wait-PrivacyState {param($s) -not $s.authorized -and $s.starts -eq 2 -and -not $s.alive} 6 'local revocation'
                Send-PrivacyKey 5 'on'
                Start-Sleep -Milliseconds 600
                Wait-PrivacyState {param($s) -not $s.authorized -and $s.starts -eq 2 -and -not $s.alive} 3 'post-revocation refusal'
                New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
                Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.starts -eq 2 -and $s.message.StartsWith('已授权')} 5 'new authorization without a guard'
                Send-PrivacyKey 6 'on'
                Wait-PrivacyState {param($s) $s.phase -eq 'ON' -and $s.starts -eq 3 -and $s.alive} 6 'activation after fresh authorization'
                $expectedStarts = 3
            }
            $disconnect = [Diagnostics.Stopwatch]::StartNew()
            Stop-Process -InputObject $viewer -Force
            if (-not $viewer.WaitForExit(2000)) { throw 'The disposable viewer did not exit.' }
            Wait-PrivacyState {param($s) -not $s.authorized -and $s.starts -eq $expectedStarts -and -not $s.alive} 5 'disconnect guard cleanup'
            if ($priorSunshine.HasExited) { throw 'The underlying host exited instead of releasing only privacy.' }
            $description = if ($UseFullCurtains) {'real curtain guard'} else {'process witness after local revoke and remote off checks'}
            Write-Output ('PASS {0} cleaned up {1:N2}s after forced viewer exit' -f $description,$disconnect.Elapsed.TotalSeconds)
            New-Item -ItemType File -Path (Join-Path $root 'stop.request') | Out-Null
            Wait-Record 'stopped.json' 24 | Out-Null
            if ($VirtualDisplay) { Wait-Record 'live-virtual-retired.json' 18 | Out-Null }
            if (-not $initialOwner.WaitForExit(5000) -or -not $priorSunshine.WaitForExit(5000)) {
                throw 'Explicit stop did not end the disposable host.'
            }
            return
        }
        if ($VerifyCaptureLease) {
            New-Item -ItemType File -Path (Join-Path $root 'capture-live.request') | Out-Null
            $lease = Wait-Record 'capture-live.json' 8
            if ($lease.pid -ne $priorSunshine.Id -or $lease.session -le 0 -or $lease.epoch -le 0) {
                throw 'The launcher did not confirm an active lease for its own engine.'
            }
            Write-Output 'PASS the lease required a real frame, a live paired viewer, and an owned host'
        }
        if ($VerifyCanvasControl) {
            $inputProof = 'JavaRemote verified native canvas pointer mapping'
            if ($inputLayout.gap) { $inputProof += ' and rejected gap input' }
            Wait-StreamLog $inputProof 1 10
            $clicks = @(Get-Content -LiteralPath (Join-Path $root 'canvas-clicks.log'))
            $display = Wait-Record 'display.json' 3
            $targets = @($clicks | Group-Object { ($_ -split ' ')[0] })
            if ($targets.Count -ne $display.count -or $clicks.Count -ne 2 * $display.count) {
                throw 'The disposable windows did not receive one click on each monitor.'
            }
            foreach ($target in $targets) {
                if (($target.Group -join ',') -ne "$($target.Name) down,$($target.Name) up") {
                    throw "Unexpected mouse events on $($target.Name)."
                }
            }
            Write-Output $inputProof
        }
        if ($VerifyCanvasDrag) {
            Wait-StreamLog 'JavaRemote completed a cross-display drag through SDL input' $CanvasDragCount (12 + 4 * $CanvasDragCount)
            $previousDestination = ''
            for ($sequence = 1; $sequence -le $CanvasDragCount; $sequence++) {
                $record = if ($sequence -eq 1) { 'canvas-drag.json' } else { "canvas-drag-$sequence.json" }
                $drag = Wait-Record $record 6
                if (-not $drag.pressedOn -or -not $drag.draggedOn -or $drag.pressedOn -eq $drag.draggedOn -or
                        $drag.releasedOn -ne $drag.draggedOn -or
                        ($previousDestination -and $drag.pressedOn -ne $previousDestination)) {
                    throw "The host did not observe alternating held drags and releases across the two displays."
                }
                $previousDestination = $drag.releasedOn
            }
            Write-Output "PASS the host observed $CanvasDragCount cross-display drags and button releases"
        }
        $settings = Join-Path $viewerDir 'JavaRemote/JavaRemoteClient.ini'
        if ($VerifyPrivacySample) {
            Wait-StreamLog 'JavaRemote privacy sample: initial marker reached the decoder on every screen' 1 9
            New-Item -ItemType File -Path (Join-Path $root 'privacy-exclude.request') | Out-Null
            Wait-StreamLog 'JavaRemote privacy sample: new backing pixels reached the decoder through the local covers' 1 9
            New-Item -ItemType File -Path (Join-Path $root 'privacy-restore.request') | Out-Null
            Wait-StreamLog 'JavaRemote privacy sample: restored marker reached the decoder on every screen' 1 9
        }
        if (-not (Select-String -LiteralPath $settings -Pattern ('^bitrate={0}$' -f ($TargetMbps * 1000)))) {
            throw 'The selected bitrate was not saved.'
        }
        $measureMotion = $VerifyCanvasPointSelection -or $VerifyCanvasPointBaseline
        if ($measureMotion) {
            New-Item -ItemType File -Path (Join-Path $root 'motion-start.request') | Out-Null
            $motionStart = Wait-Record 'motion-start.json' 4
        }
        $sampleEnd = [DateTime]::UtcNow.AddSeconds($SampleSeconds)
        do {
            Start-Sleep -Seconds 1
            $viewer.Refresh()
            if ($viewer.HasExited -or $viewer.MainWindowTitle -notlike 'JavaRemote · 观看模式*') {
                throw 'The viewer left the stream during the quality sample.'
            }
        } while ([DateTime]::UtcNow -lt $sampleEnd)
        if ($measureMotion) {
            New-Item -ItemType File -Path (Join-Path $root 'motion-end.request') | Out-Null
            $motionEnd = Wait-Record 'motion-end.json' 4
            $motionSeconds = ($motionEnd.timeNs - $motionStart.timeNs) / 1e9
            foreach ($target in $motionEnd.changedPaints.PSObject.Properties) {
                $changed = $target.Value - $motionStart.changedPaints.($target.Name)
                Write-Output ('Motion fixture {0} drew {1:N2} changes per second.' -f $target.Name, ($changed / $motionSeconds))
            }
        }
        if (-not $VerifyVirtualRecovery) {
            if ($VerifyDisplayReconnect) {
                $priorSummaries = @(Select-String -LiteralPath $viewerLog -SimpleMatch 'Rendering frame rate:').Count
                New-Item -ItemType File -Path (Join-Path $viewerDir 'check-normal-stop.request') | Out-Null
                New-Item -ItemType File -Path (Join-Path $root 'stop.request') | Out-Null
                Wait-StreamLog 'JavaRemote ended normally and stayed on the device list' 1 12
                if (@(Select-String -LiteralPath $viewerLog -SimpleMatch 'JavaRemote received an authenticated display switch notification').Count -ne 2) {
                    throw 'A normal shutdown must not send a display switch notification.'
                }
                $renderStats = Wait-StreamLog 'Rendering frame rate:' ($priorSummaries+1) 12
            } elseif ($VerifyCaptureLease) {
                $disconnect = [Diagnostics.Stopwatch]::StartNew()
                Stop-Process -InputObject $viewer -Force
                if (-not $viewer.WaitForExit(2000)) { throw 'The disposable viewer did not exit.' }
                New-Item -ItemType File -Path (Join-Path $root 'capture-idle.request') | Out-Null
                Wait-Record 'capture-idle.json' 4 | Out-Null
                $renderStats = 'Capture lease expired {0:N2}s after forced viewer exit' -f $disconnect.Elapsed.TotalSeconds
            } else {
                $viewer.Refresh()
                $priorSummaries = @(Select-String -LiteralPath $viewerLog -SimpleMatch 'Rendering frame rate:' -ErrorAction SilentlyContinue).Count
                if ($viewer.HasExited -or $viewer.MainWindowTitle -notlike 'JavaRemote · 观看模式*' -or -not $viewer.CloseMainWindow()) {
                    throw 'The viewer did not sustain the sample or its stream window could not be closed.'
                }
                $renderStats = Wait-StreamLog 'Rendering frame rate:' ($priorSummaries+1) 12
            }
            $qualityFailure = $null
            if ($VirtualDisplay -or $VerifyCanvasPointSelection -or $VerifyCanvasPointBaseline -or
                    (($VerifyCanvasDrag -or $VerifyDisplayReconnect) -and $profileName -eq '1440p60')) {
                $reportedRate=[regex]::Match($renderStats,'Rendering frame rate:\s*([0-9]+(?:\.[0-9]+)?) FPS')
                if (-not $reportedRate.Success -or
                        [double]::Parse($reportedRate.Groups[1].Value, [Globalization.CultureInfo]::InvariantCulture) -lt 59) {
                    $qualityFailure = "The selected stream did not sustain 59 FPS or more. $renderStats"
                }
            }
            if ($profileName -eq '1440p60' -and ($VerifyCanvasPointSelection -or $VerifyCanvasPointBaseline -or
                    ($VerifySelectedSource -and $BindPhysicalDisplay))) {
                $runtimePatches = (Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json).runtimePatches
                if ($runtimePatches.id -contains 'jrc-paced-fixed-physical-display-v1') {
                    $pacing = Wait-StreamLog 'JavaRemote fixed display cadence:' 1 10 $hostLog
                    $counts = [regex]::Match($pacing,'cadence: ([1-9][0-9]*) new samples, ([0-9]+) repeated frames, ([1-9][0-9]*) ms')
                    if (-not $counts.Success) {
                        throw "The fixed display did not report captured samples and repeated frames. $pacing"
                    }
                    Write-Output $pacing
                    $freshRate = 1000.0 * [double]$counts.Groups[1].Value / [double]$counts.Groups[3].Value
                    Write-Output ('Host accepted {0:N2} new capture samples per second.' -f $freshRate)
                    if (-not $qualityFailure -and ($VerifyCanvasPointSelection -or $VerifyCanvasPointBaseline) -and $freshRate -lt 59) {
                        $qualityFailure = 'The fixed display did not provide at least 59 new capture samples per second. Actual: {0:N2}.' -f $freshRate
                    }
                }
            }
            if (-not $VerifyDisplayReconnect) { New-Item -ItemType File -Path (Join-Path $root 'stop.request') | Out-Null }
            Wait-Record 'stopped.json' 24 | Out-Null
            if ($VirtualDisplay) {
                Wait-Record 'live-virtual-retired.json' 18 | Out-Null
                Write-Output 'PASS explicit stop removed the virtual device and restored the original outputs and pairing identity'
            }
            if (-not $initialOwner.WaitForExit(5000) -or -not $priorSunshine.WaitForExit(5000)) {
                throw 'Explicit stop did not end the disposable stream host.'
            }
            if ($VerifyArmedDisplaySwitch) {
                $originalTask = 'JavaRemote-Recovery-' + $originalRecoveryFolder.Name.Substring('jrc-recovery-'.Length)
                $released = [DateTime]::UtcNow.AddSeconds(10)
                while (((Get-ScheduledTask -TaskName $originalTask -ErrorAction SilentlyContinue) -or
                        (Test-Path -LiteralPath $selectionFile)) -and [DateTime]::UtcNow -lt $released) {
                    Start-Sleep -Milliseconds 150
                }
                if ((Get-ScheduledTask -TaskName $originalTask -ErrorAction SilentlyContinue) -or
                        (Test-Path -LiteralPath $selectionFile) -or (Test-Path -LiteralPath $grantFile)) {
                    throw 'The original switch recovery guard was not fully released.'
                }
            }
            if ($qualityFailure) {
                Write-Output "QUALITY_SAMPLE $profileName ${TargetMbps}Mbps ${SampleSeconds}s $($renderStats.Trim())"
                throw $qualityFailure
            }
            Write-Output "QUALITY_PASS $profileName ${TargetMbps}Mbps ${SampleSeconds}s $($renderStats.Trim())"
            return
        }
    }
    if ($VerifyVirtualFallback) {
        New-Item -ItemType File -Path (Join-Path $root 'arm-virtual.request') | Out-Null
        $virtual = Wait-Record 'virtual-armed.json' 22
        if (-not $virtual.display.StartsWith('canvas|') -or (Test-Path -LiteralPath (Join-Path $root 'physical-committed.json'))) {
            throw 'Expected the original canvas to be approved without restoring it while the lease is live.'
        }
    }
    if ($VerifyMissingCanvasRecovery) {
        New-Item -ItemType File -Path (Join-Path $root 'arm-missing-canvas.request') | Out-Null
        $missingCanvas = Wait-Record 'missing-canvas-armed.json' 22
        $receiptFile = Join-Path $root 'host/jrc-instance.json'
        $pendingSelectionHash = (Get-FileHash -LiteralPath $selectionFile).Hash
        if ((Get-FileHash -LiteralPath $receiptFile).Hash -ne $missingCanvas.syntheticReceipt -or
                (Get-FileHash -LiteralPath $grantFile).Hash -ne $originalGrantHash -or
                $pendingSelectionHash -eq $originalSelectionHash) {
            throw 'The simulated canvas receipt was not committed under the original guard.'
        }
    }
    if ($DisplaySwitchCrash) {
        Wait-StreamLog 'JavaRemote selected the secondary display in the canvas' 1 10 | Out-Null
        $paused = Wait-Record 'display-switch-paused.json' 25
        $expectCanvas = $DisplaySwitchCrash -eq 'OLD_SOURCE_STOPPED'
        $receiptFile = Join-Path $root 'host/jrc-instance.json'
        if ($paused.checkpoint -ne $DisplaySwitchCrash -or [bool]$paused.canvas -ne $expectCanvas -or
                ($paused.receipt -eq $paused.originalReceipt) -ne $expectCanvas -or
                (Get-FileHash -LiteralPath $receiptFile).Hash.ToLowerInvariant() -ne $paused.receipt -or
                -not $priorSunshine.WaitForExit(2000)) {
            throw 'The fixture did not pause after stopping the original engine with the expected approved receipt.'
        }
        $pendingSelectionHash = (Get-FileHash -LiteralPath $selectionFile).Hash
        if ((Get-FileHash -LiteralPath $grantFile).Hash -ne $originalGrantHash -or
                $pendingSelectionHash -eq $originalSelectionHash) {
            throw 'The physical switch did not carry the original grant forward with the pending source.'
        }
    }
    if ($VerifyPrivacyOwnerRecovery) {
        New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
        Wait-PrivacyState {param($s) $s.authorized -and $s.phase -eq 'OFF' -and $s.message.StartsWith('已授权')} 5 'local authorization before forced owner exit'
        Send-PrivacyKey 1 'on'
        Wait-PrivacyState {param($s) $s.phase -eq 'ON' -and $s.alive -and $s.starts -eq 1} 10 'active guard before forced owner exit'
        $privacyBefore = Wait-Record 'managed-privacy.json' 3
        $privacyGuard = Get-Process -Id $privacyBefore.guardPid
        $privacyExe = (Get-Item -LiteralPath (Join-Path $image 'runtime/bin/javaw.exe')).FullName
        if ($privacyBefore.owner -ne $initial.javaPid -or $privacyGuard.Path -ne $privacyExe) {
            throw 'Expected the disposable app image to own the privacy guard.'
        }
    }
    $recoveryFolder = Get-ChildItem -Directory -LiteralPath (Join-Path $root 'host/config') -Filter 'jrc-recovery-*'
    if (@($recoveryFolder).Count -ne 1) { throw 'The original instance should have one recovery guard.' }
    $task = 'JavaRemote-Recovery-' + $recoveryFolder.Name.Substring('jrc-recovery-'.Length)
    $guard = Get-Content -Raw -LiteralPath (Join-Path $recoveryFolder.FullName 'watching.json') | ConvertFrom-Json
    if (($DisplaySwitchCrash -or $VerifyMissingCanvasRecovery) -and ($recoveryFolder.FullName -ne $originalRecoveryFolder.FullName -or
            $guard.pid -ne $originalGuard.pid -or $guard.started -ne $originalGuard.started)) {
        throw 'The physical switch replaced its original recovery guard.'
    }
    $guardProcess = Get-CimInstance Win32_Process -Filter "ProcessId = $($guard.pid)"
    if (-not $guardProcess -or $guardProcess.ParentProcessId -eq $initial.javaPid) {
        throw 'The recovery guard must be alive and independent of the original process tree.'
    }
    $recoveryTime = [Diagnostics.Stopwatch]::StartNew()
    Stop-Process -InputObject $initialOwner -Force
    if (-not $initialOwner.WaitForExit(5000)) { throw 'The JavaRemote JVM owner was not terminated.' }
    if ($VerifyPrivacyOwnerRecovery) {
        if (-not $privacyGuard.WaitForExit(5000)) { throw 'The prior privacy guard survived the forced owner exit.' }
        Write-Output ('PASS the active privacy guard exited within {0:N2}s of the forced owner stop' -f $recoveryTime.Elapsed.TotalSeconds)
    }
    if (-not $initialProcess.WaitForExit(5000)) { throw 'The forced termination was not observed.' }
    if (-not $priorSunshine.WaitForExit(5000)) { throw 'The original Sunshine process survived its JavaRemote owner.' }
    $next = Wait-Record 'recovered.json' 70
    if ($DisplaySwitchCrash) {
        if ((Get-FileHash -LiteralPath $receiptFile).Hash.ToLowerInvariant() -ne $paused.receipt -or
                (Get-FileHash -LiteralPath $grantFile).Hash -ne $originalGrantHash -or
                (Get-FileHash -LiteralPath $selectionFile).Hash -eq $pendingSelectionHash) {
            throw 'Recovery did not retain the grant and confirm the committed physical source.'
        }
    }
    if ($VerifyVirtualRecovery) { Wait-Record 'live-virtual-retired.json' 3 | Out-Null }
    if ($VerifyMissingCanvasRecovery) {
        $committed = Wait-Record 'missing-canvas-committed.json' 3
        $restoredReceipt = Get-Content -LiteralPath $receiptFile -Raw | ConvertFrom-Json
        if ((Get-FileHash -LiteralPath $receiptFile).Hash -ne $committed.receipt -or
                $restoredReceipt.displayTarget -ne $missingCanvas.display -or
                (Get-FileHash -LiteralPath $grantFile).Hash -ne $originalGrantHash -or
                (Get-FileHash -LiteralPath $selectionFile).Hash -eq $pendingSelectionHash) {
            throw 'Recovery did not reuse the original guard and the committed surviving canvas.'
        }
        Write-Output 'PASS the same guard recovered the surviving canvas after simulated display loss and a second crash after commit'
    }
    if ($VerifyVirtualFallback) {
        Wait-Record 'virtual-retired.json' 3 | Out-Null
        $committed = Wait-Record 'physical-committed.json' 3
        $receipt = Join-Path $root 'host/jrc-instance.json'
        $restoredReceipt = Get-Content -LiteralPath $receipt -Raw | ConvertFrom-Json
        if ((Get-FileHash -LiteralPath $receipt).Hash.ToLowerInvariant() -ne $committed.receipt -or
                $restoredReceipt.displayTarget -ne $virtual.display -or $restoredReceipt.physicalFallback) {
            throw 'The bounded retry did not reuse the approved physical receipt.'
        }
        Write-Output 'PASS delayed synthetic virtual lease retired and a crash after the commit reused the approved physical receipt'
    }
    if ($next.javaPid -eq $initial.javaPid -or $next.sunshinePid -eq $initial.sunshinePid -or $next.instance -ne $initial.instance) {
        throw 'The guard did not restart both processes for the original instance.'
    }
    $liveOwner = Get-Process -Id $next.javaPid
    if ($liveOwner.Path -ne $exe) { throw 'The replacement is not the packaged JavaRemote application.' }
    $liveSunshine = Get-Process -Id $next.sunshinePid
    $ownProcesses = @(Get-CimInstance Win32_Process -Filter "Name = 'JavaRemote.exe'" | Where-Object ExecutablePath -EQ $exe)
    $liveIdentity = $ownProcesses | Where-Object ProcessId -EQ $next.javaPid
    $otherOwners = @($ownProcesses | Where-Object { $_.ProcessId -notin $next.javaPid,$liveIdentity.ParentProcessId })
    if (-not $liveIdentity -or $otherOwners.Count -ne 0) { throw 'Expected exactly one live JVM owner in the fixture image.' }
    Write-Output ('PASS OS watchdog restarted JavaRemote.exe and original Sunshine after {0:N1}s' -f $recoveryTime.Elapsed.TotalSeconds)
    if ($WorkbenchImage) {
        if ($VerifyVirtualFallback) {
            New-Item -ItemType File -Path (Join-Path $viewerDir 'switch-connect-1.request') | Out-Null
        }
        Wait-StreamLog $firstFrame 2 42
        Wait-StreamLog $videoFormat 2 2
        if ($VerifyPairedRecoveryReadiness) { Assert-PairedRecoveryReadiness }
        if ($DisplaySwitchCrash -eq 'NEW_SOURCE_COMMITTED') {
            $switchedSource = 'JavaRemote display target produced live pixels {0}x{1} at {2},{3}' -f $paused.width,$paused.height,$paused.x,$paused.y
            Wait-StreamLog $switchedSource 1 5 $hostLog
            Write-Output 'PASS the original guard restored the committed secondary source through the same pairing'
        } elseif ($BindPhysicalDisplay -eq 'Canvas') {
            $restoredSources = @(Select-String -LiteralPath $hostLog -SimpleMatch $sourceEvidence |
                ForEach-Object Line | Where-Object { $_ -notin $priorSources })
            if (-not $restoredSources.Count) { throw 'The replacement host did not produce a fresh combined desktop frame.' }
            Write-Output 'PASS the replacement host captured the original combined desktop'
            if ($DisplaySwitchCrash) {
                Write-Output 'PASS the original guard restored the original canvas before the source commit'
            }
        } elseif ($VerifyVirtualRecovery) {
            $fallbackEvidence = if ($virtualProof.physical.StartsWith('canvas|')) {
                'JavaRemote combined desktop produced live pixels'
            } else {
                'JavaRemote display target produced live pixels'
            }
            Wait-StreamLog $fallbackEvidence 1 5 $hostLog
            Write-Output 'PASS forced exit removed the virtual device and the restored host captured the original physical source'
        }
        Write-Output ('PASS Workbench restored the video with the original pairing after {0:N1}s' -f $recoveryTime.Elapsed.TotalSeconds)
        if ($VerifyPrivacyOwnerRecovery) {
            Send-PrivacyKey 2 'on'
            Start-Sleep -Milliseconds 600
            Wait-PrivacyState {param($s) $s.owner -eq $next.javaPid -and -not $s.authorized -and -not $s.alive -and $s.starts -eq 0} 4 'recovered client without inherited consent'
            New-Item -ItemType File -Path (Join-Path $root 'managed-authorize.request') | Out-Null
            Wait-PrivacyState {param($s) $s.owner -eq $next.javaPid -and $s.authorized -and $s.phase -eq 'OFF' -and $s.message.StartsWith('已授权')} 5 'fresh consent after the forced owner exit'
            Send-PrivacyKey 3 'on'
            Wait-PrivacyState {param($s) $s.owner -eq $next.javaPid -and $s.phase -eq 'ON' -and $s.alive -and $s.starts -eq 1} 10 'new guard activated after fresh local consent'
            Write-Output 'PASS the recovered viewer can start privacy only after fresh local consent'
        }
        $priorTerminations = @(Select-String -LiteralPath $viewerLog -SimpleMatch 'Connection terminated').Count
        New-Item -ItemType File -Path (Join-Path $root 'revoke.request') | Out-Null
        Wait-Record 'revoked.json' 24 | Out-Null
        Wait-StreamLog 'Connection terminated' ($priorTerminations + 1) 12
        Wait-StreamLog 'Client certificate identity is not paired' 1 18 (Join-Path $root 'host/config/sunshine.log')
        if (@(Select-String -LiteralPath $viewerLog -SimpleMatch $firstFrame).Count -ne 2) {
            throw 'The revoked client started another video session.'
        }
        Write-Output 'PASS revocation terminated the active stream and the original certificate was rejected'
        if ($VerifyPrivacyOwnerRecovery) {
            Wait-PrivacyState {param($s) $s.owner -eq $next.javaPid -and -not $s.authorized -and -not $s.alive -and $s.starts -eq 1} 5 'guard retirement after the recovered viewer was revoked'
        }
    }
    New-Item -ItemType File -Path (Join-Path $root 'stop.request') | Out-Null
    Wait-Record 'stopped.json' 24 | Out-Null
    if (-not $liveOwner.WaitForExit(5000) -or -not $liveSunshine.WaitForExit(5000)) {
        throw 'Explicit stop did not end the restored application and Sunshine.'
    }
    $deadline = [DateTime]::UtcNow.AddSeconds(10)
    while ((Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue) -and [DateTime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 250
    }
    if (Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue) {
        throw 'The on-demand guard task did not remove itself after explicit stop.'
    }
    if (Test-Path -LiteralPath (Join-Path $recoveryFolder.FullName 'authorization.dpapi')) {
        throw 'Recovery authorization remained after explicit stop.'
    }
    if ($DisplaySwitchCrash) {
        $cleanupDeadline = [DateTime]::UtcNow.AddSeconds(3)
        while ((Test-Path -LiteralPath $selectionFile) -and [DateTime]::UtcNow -lt $cleanupDeadline) {
            Start-Sleep -Milliseconds 150
        }
        if (Test-Path -LiteralPath $selectionFile) { throw 'The physical source recovery record remained after explicit stop.' }
    }
    Write-Output 'PASS explicit stop reaped the restored instance, revoked authorization, and removed the on-demand task'
    if ($inputProblem) { throw $inputProblem }
} finally {
    if ($UseFullCurtains) {
        $revokeMarker = Join-Path $root 'managed-revoke.request'
        if (-not (Test-Path -LiteralPath $revokeMarker)) { New-Item -ItemType File -Path $revokeMarker | Out-Null }
    }
    if ($null -ne $viewer -and -not $viewer.HasExited) { Stop-Process -InputObject $viewer -ErrorAction SilentlyContinue }
    if ($WorkbenchImage) { Remove-Item -LiteralPath (Join-Path $viewerDir 'pair.pin') -ErrorAction SilentlyContinue }
    $marker = Join-Path $root 'stop.request'
    if (-not (Test-Path -LiteralPath $marker)) { New-Item -ItemType File -Path $marker | Out-Null }
}
