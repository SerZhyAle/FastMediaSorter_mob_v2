#requires -Version 7.0
<#
.SYNOPSIS
    Unified physical-device-safe load-test runner for Android emulators and dedicated test hardware.

.DESCRIPTION
    Enforces the docs/DEVICE_FLEET.md allowlist (plus protected serial refusal via ro.serialno),
    acquires a device lease and device-state journal, pins the requested orientation dynamically from
    `wm size`, drives viewport scroll swipes plus seeded monkey waves (with `--pct-rotation 0`),
    samples meminfo/gfxinfo/activity telemetry, collects crash/ANR logs and a final screenshot,
    and writes samples.csv, report.json, and report.md.

    Two memory gates. The PSS slope fails only when its lower bound (slope - SlopeSigmas * standard
    error) is above the limit; a slope the sample noise cannot resolve is reported as 'unresolved'
    and does not fail. Live Activities growth per monkey app switch fails above its own limit once
    enough switches happened. The report also records whether LeakCanary's launcher was disabled
    and how many monkey switches went into it.

    Can be dot-sourced for pure helper functions (Resolve-TargetUserRotation,
    Measure-LoadSamplesSummary) without running against adb.

.PARAMETER Serial
    Emulator serial or dedicated test device serial from docs/DEVICE_FLEET.md (mDNS names allowed).

.PARAMETER Orientation
    Target screen orientation to pin during the run: portrait or landscape. Default: portrait.

.PARAMETER Package
    Application id to test. Default: com.sza.fastmediasorter.debug.

.PARAMETER Profile
    Load profile preset: smoke (25s / 10s / 80 events), standard (300s / 30s / 1000 events),
    or soak (900s / 60s / 2500 events).

.PARAMETER DurationSeconds
    Override profile duration in seconds (> 0 overrides preset).

.PARAMETER SampleIntervalSeconds
    Override profile sample interval in seconds (> 0 overrides preset).

.PARAMETER MonkeyEvents
    Override total monkey events across the run (> 0 overrides preset).

.PARAMETER Seed
    Base deterministic seed for monkey waves. Default: 579801.

.PARAMETER GrowthLimitMbPerHour
    Fail threshold for PSS linear slope (MB/hr) on runs >= 180s with >= 4 samples. Default: 60.0.

.PARAMETER SlopeSigmas
    Standard errors the PSS slope must clear the limit by before it fails. Default: 2.0.

.PARAMETER ActivitiesPerSwitchLimit
    Fail threshold for live Activities growth per monkey app switch. Default: 0.5.

.PARAMETER MinAppSwitches
    App switches needed before the Activities growth gate judges. Default: 8.

.PARAMETER Pin
    Optional lock-screen PIN used only when keyguard is currently locked. Never hardcoded.

.PARAMETER OutDir
    Output directory for samples.csv, report.json, report.md, final-screen.png, and evidence/.
    Default: temp/scratch/live-device-load/<sanitized-serial>-<orientation>-<timestamp>.

.PARAMETER SkipLease
    Skip device-lease.ps1 claim/release (only when the caller already holds the lease).

.PARAMETER DryRun
    Validate allowlist, adb connectivity, installed build, and resolved orientation plan without
    taking a lease or mutating device state.

.PARAMETER Json
    Emit a single JSON summary object on stdout.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/live-device-load.ps1 -Serial RFCR110NBQJ -Orientation portrait -Profile smoke -Json

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/live-device-load.ps1 -Serial R9WN61C0Q6J -Orientation landscape -Profile standard -OutDir temp/FMSAND-5823/tablet-landscape

.NOTES
    Exit codes:
      0 - PASS (dry-run succeeded, or live run completed with no crash, ANR, restart, or excess memory slope)
      1 - FAIL (crash, ANR, process restart, excess PSS slope, or excess Activities growth)
      2 - COULD NOT VERIFY (refused serial, adb missing, device offline, package missing, orientation error)
      3 - LEASED (target device is currently leased by another session)
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateSet('portrait', 'landscape')][string]$Orientation = 'portrait',
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [ValidateSet('smoke', 'standard', 'soak')][string]$Profile = 'standard',
    [int]$DurationSeconds = 0,
    [int]$SampleIntervalSeconds = 0,
    [int]$MonkeyEvents = 0,
    [int]$Seed = 579801,
    [double]$GrowthLimitMbPerHour = 60.0,
    [double]$SlopeSigmas = 2.0,
    [double]$ActivitiesPerSwitchLimit = 0.5,
    [int]$MinAppSwitches = 8,
    [string]$Pin = '',
    [string]$OutDir,
    [switch]$SkipLease,
    [switch]$DryRun,
    [switch]$Json
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

function Resolve-TargetUserRotation {
    <#
    .SYNOPSIS
        Compute Android user_rotation (0 or 1) from natural physical display dimensions.
    .PARAMETER PhysicalWidth
        Natural physical display width in pixels (from `wm size`).
    .PARAMETER PhysicalHeight
        Natural physical display height in pixels (from `wm size`).
    .PARAMETER Orientation
        Desired orientation: portrait or landscape.
    #>
    [CmdletBinding()]
    [OutputType([int])]
    param(
        [Parameter(Mandatory)][int]$PhysicalWidth,
        [Parameter(Mandatory)][int]$PhysicalHeight,
        [Parameter(Mandatory)][ValidateSet('portrait', 'landscape')][string]$Orientation
    )

    $naturalPortrait = ($PhysicalWidth -le $PhysicalHeight)
    if ($naturalPortrait) {
        return $(if ($Orientation -eq 'portrait') { 0 } else { 1 })
    }
    return $(if ($Orientation -eq 'landscape') { 0 } else { 1 })
}

function Measure-MonkeySwitches {
    <#
    .SYNOPSIS
        Count monkey -v ':Switch:' lines, separating LeakCanary targets from the app's own.
    .PARAMETER Lines
        Monkey output lines.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][AllowEmptyString()][string[]]$Lines
    )

    $switches = @($Lines | Where-Object { $_ -match '^\s*:Switch:' })
    $leak = @($switches | Where-Object { $_ -match 'component=[^;]*/leakcanary\.' }).Count
    return [pscustomobject]@{ app = $switches.Count - $leak; leakCanary = $leak }
}

function Measure-LoadSamplesSummary {
    <#
    .SYNOPSIS
        Aggregate sampled telemetry into summary metrics and a PASS/FAIL verdict.
    .PARAMETER Samples
        Ordered array of sample objects with t, pid, pssKb, javaKb, nativeKb, frames, janky, p90Ms, p95Ms, p99Ms.
    .PARAMETER ElapsedSeconds
        Total elapsed run duration in seconds.
    .PARAMETER GrowthLimitMbPerHour
        Threshold in MB/hr for PSS slope gating on runs >= 180s with >= 4 samples.
    .PARAMETER Crashes
        Total detected crashes (monkey + logcat crash buffer + new crash files).
    .PARAMETER Anrs
        Total detected ANRs (monkey + logcat ANR lines).
    .PARAMETER SlopeSigmas
        Standard errors the slope must clear the limit by before it counts as exceeded.
    .PARAMETER AppSwitches
        Monkey app switches into the app's own components.
    .PARAMETER ActivitiesPerSwitchLimit
        Fail threshold for live Activities growth per app switch.
    .PARAMETER MinAppSwitches
        App switches needed before the Activities growth gate judges.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][object[]]$Samples,
        [Parameter(Mandatory)][double]$ElapsedSeconds,
        [double]$GrowthLimitMbPerHour = 60.0,
        [int]$Crashes = 0,
        [int]$Anrs = 0,
        [double]$SlopeSigmas = 2.0,
        [int]$AppSwitches = 0,
        [double]$ActivitiesPerSwitchLimit = 0.5,
        [int]$MinAppSwitches = 8
    )

    $validPss = @($Samples | Where-Object { $null -ne $_.pssKb -and [double]$_.pssKb -gt 0 })
    $minPssMb = if ($validPss.Count -gt 0) { [math]::Round((($validPss | ForEach-Object { [double]$_.pssKb / 1024.0 } | Measure-Object -Minimum).Minimum), 1) } else { 0.0 }
    $maxPssMb = if ($validPss.Count -gt 0) { [math]::Round((($validPss | ForEach-Object { [double]$_.pssKb / 1024.0 } | Measure-Object -Maximum).Maximum), 1) } else { 0.0 }
    $finalPssMb = if ($validPss.Count -gt 0) { [math]::Round(([double]$validPss[-1].pssKb / 1024.0), 1) } else { 0.0 }

    $validJava = @($Samples | Where-Object { $null -ne $_.javaKb -and [double]$_.javaKb -ge 0 })
    $maxJavaMb = if ($validJava.Count -gt 0) { [math]::Round((($validJava | ForEach-Object { [double]$_.javaKb / 1024.0 } | Measure-Object -Maximum).Maximum), 1) } else { 0.0 }
    $validNative = @($Samples | Where-Object { $null -ne $_.nativeKb -and [double]$_.nativeKb -ge 0 })
    $maxNativeMb = if ($validNative.Count -gt 0) { [math]::Round((($validNative | ForEach-Object { [double]$_.nativeKb / 1024.0 } | Measure-Object -Maximum).Maximum), 1) } else { 0.0 }

    $slope = 0.0
    $slopeError = 0.0
    $slopeGated = ($ElapsedSeconds -ge 180.0 -and $Samples.Count -ge 4)
    $tail = @(if ($Samples.Count -ge 4) { $Samples | Select-Object -Skip 1 | Where-Object { $null -ne $_.pssKb -and [double]$_.pssKb -gt 0 } })
    if ($tail.Count -ge 3) {
        $origin = [double]$Samples[0].t
        $x = @($tail | ForEach-Object { ([double]$_.t - $origin) / 3600.0 })
        $y = @($tail | ForEach-Object { [double]$_.pssKb / 1024.0 })
        $mx = ($x | Measure-Object -Average).Average
        $my = ($y | Measure-Object -Average).Average
        $num = 0.0
        $den = 0.0
        for ($n = 0; $n -lt $x.Count; $n++) {
            $dx = $x[$n] - $mx
            $num += $dx * ($y[$n] - $my)
            $den += $dx * $dx
        }
        if ($den -gt 0) {
            $fit = $num / $den
            $residual = 0.0
            for ($n = 0; $n -lt $x.Count; $n++) {
                $residual += [math]::Pow($y[$n] - $my - $fit * ($x[$n] - $mx), 2)
            }
            $slope = [math]::Round($fit, 1)
            $slopeError = [math]::Round([math]::Sqrt($residual / ($x.Count - 2) / $den), 1)
        }
    }
    $slopeLower = [math]::Round($slope - $SlopeSigmas * $slopeError, 1)

    $distinctPids = @($Samples | ForEach-Object { $_.pid } | Where-Object { $_ -and "$_".Trim() -ne '' } | Select-Object -Unique)
    $processRestarts = [math]::Max(0, $distinctPids.Count - 1)

    $totalFrames = [int](($Samples | ForEach-Object { if ($null -ne $_.frames) { [int]$_.frames } else { 0 } } | Measure-Object -Sum).Sum)
    $jankyFrames = [int](($Samples | ForEach-Object { if ($null -ne $_.janky) { [int]$_.janky } else { 0 } } | Measure-Object -Sum).Sum)
    $jankyPercent = if ($totalFrames -gt 0) { [math]::Round(($jankyFrames * 100.0 / $totalFrames), 2) } else { 0.0 }
    $p90Ms = [int](($Samples | ForEach-Object { if ($null -ne $_.p90Ms) { [int]$_.p90Ms } else { 0 } } | Measure-Object -Maximum).Maximum)
    $p95Ms = [int](($Samples | ForEach-Object { if ($null -ne $_.p95Ms) { [int]$_.p95Ms } else { 0 } } | Measure-Object -Maximum).Maximum)
    $p99Ms = [int](($Samples | ForEach-Object { if ($null -ne $_.p99Ms) { [int]$_.p99Ms } else { 0 } } | Measure-Object -Maximum).Maximum)

    $slopeExceeded = ($slopeGated -and $slopeLower -gt $GrowthLimitMbPerHour)
    $slopeState = if (-not $slopeGated) { 'not-gated' }
    elseif ($slopeExceeded) { 'exceeded' }
    elseif (($slope + $SlopeSigmas * $slopeError) -le $GrowthLimitMbPerHour) { 'within' }
    else { 'unresolved' }

    $growth = @{}
    foreach ($metric in 'activities', 'views') {
        $values = @($Samples | ForEach-Object { $p = $_.PSObject.Properties[$metric]; if ($p -and [int]$p.Value -gt 0) { [int]$p.Value } })
        $growth[$metric] = if ($values.Count -ge 2) { $values[-1] - $values[0] } else { 0 }
    }
    $activitiesPerSwitch = if ($AppSwitches -gt 0) { [math]::Round($growth.activities / [double]$AppSwitches, 2) } else { 0.0 }
    $viewsPerSwitch = if ($AppSwitches -gt 0) { [math]::Round($growth.views / [double]$AppSwitches, 1) } else { 0.0 }
    $activityGated = ($AppSwitches -ge $MinAppSwitches)
    $activityExceeded = ($activityGated -and $activitiesPerSwitch -gt $ActivitiesPerSwitchLimit)

    $failed = ($Crashes -gt 0 -or $Anrs -gt 0 -or $processRestarts -gt 0 -or $slopeExceeded -or $activityExceeded)
    $verdict = if ($failed) { 'FAIL' } else { 'PASS' }

    return [pscustomobject]@{
        verdict          = $verdict
        samples          = $Samples.Count
        elapsedSeconds   = [math]::Round($ElapsedSeconds, 1)
        minPssMb         = $minPssMb
        maxPssMb         = $maxPssMb
        finalPssMb       = $finalPssMb
        maxJavaMb        = $maxJavaMb
        maxNativeMb      = $maxNativeMb
        pssSlopeMbPerHr  = $slope
        slopeGated       = $slopeGated
        growthLimitMbHr  = $GrowthLimitMbPerHour
        slopeExceeded    = $slopeExceeded
        pssSlopeStdErrMbPerHr = $slopeError
        slopeLowerBoundMbPerHr = $slopeLower
        slopeSigmas      = $SlopeSigmas
        slopeState       = $slopeState
        appSwitches      = $AppSwitches
        activitiesGrowth = $growth.activities
        viewsGrowth      = $growth.views
        activitiesPerSwitch = $activitiesPerSwitch
        viewsPerSwitch   = $viewsPerSwitch
        activityGrowthGated = $activityGated
        activityGrowthExceeded = $activityExceeded
        distinctPids     = @($distinctPids)
        processRestarts  = $processRestarts
        totalFrames      = $totalFrames
        jankyFrames      = $jankyFrames
        jankyPercent     = $jankyPercent
        maxP90Ms         = $p90Ms
        maxP95Ms         = $p95Ms
        maxP99Ms         = $p99Ms
        crashes          = $Crashes
        anrs             = $Anrs
    }
}

# Allow dot-sourcing for hermetic unit testing of pure helper functions.
if ($MyInvocation.InvocationName -eq '.') {
    return
}

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
. (Join-Path $PSScriptRoot 'lib/find-adb.ps1')
. (Join-Path $PSScriptRoot 'lib/test-device-guard.ps1')

function Stop-Load {
    param(
        [Parameter(Mandatory)][int]$ExitCode,
        [Parameter(Mandatory)][string]$Message
    )
    $label = switch ($ExitCode) {
        1 { 'FAIL' }
        3 { 'LEASED' }
        default { 'COULD NOT VERIFY' }
    }
    if ($Json) {
        [pscustomobject]@{
            verdict  = $label
            exitCode = $ExitCode
            serial   = $Serial
            error    = $Message
        } | ConvertTo-Json -Compress
    } else {
        [Console]::Error.WriteLine("live-device-load: $label - $Message")
    }
    exit $ExitCode
}

function Invoke-AdbRaw {
    param([string[]]$AdbArgs)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $script:Adb -s $Serial @AdbArgs 2>&1 | ForEach-Object { "$_" }
        $script:LastAdbExit = $LASTEXITCODE
        return @($out)
    } finally {
        $ErrorActionPreference = $prev
    }
}

function Invoke-ShellText {
    param([string]$Command)
    return ((Invoke-AdbRaw -AdbArgs @('shell', $Command)) -join "`n").Trim()
}

function Read-DeviceSample {
    param([int]$Index)
    $ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $procPid = (Invoke-ShellText "pidof $Package").Trim()
    $pidFirst = if ($procPid -match '^(\d+)') { $Matches[1] } else { '' }
    $mem = Invoke-ShellText "dumpsys meminfo $Package"
    $gfx = Invoke-ShellText "dumpsys gfxinfo $Package reset"
    $topLine = Invoke-ShellText "dumpsys activity activities | grep -m1 topResumedActivity"

    $pssKb = if ($mem -match 'TOTAL PSS:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $javaKb = if ($mem -match '(?m)^\s*Java Heap:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $nativeKb = if ($mem -match '(?m)^\s*Native Heap:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $views = if ($mem -match '(?m)^\s*Views:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $activities = if ($mem -match 'Activities:\s*(\d+)') { [int]$Matches[1] } else { 0 }

    $frames = if ($gfx -match 'Total frames rendered:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $janky = if ($gfx -match 'Janky frames:\s*(\d+)') { [int]$Matches[1] } else { 0 }
    $p90Ms = if ($gfx -match '90th percentile:\s*(\d+)ms') { [int]$Matches[1] } else { 0 }
    $p95Ms = if ($gfx -match '95th percentile:\s*(\d+)ms') { [int]$Matches[1] } else { 0 }
    $p99Ms = if ($gfx -match '99th percentile:\s*(\d+)ms') { [int]$Matches[1] } else { 0 }

    $topActivity = ''
    if ($topLine -match '([^\s/]+/[^\s}]+)') { $topActivity = $Matches[1] }

    return [pscustomobject]@{
        index       = $Index
        t           = $ts
        pid         = $pidFirst
        pssKb       = $pssKb
        javaKb      = $javaKb
        nativeKb    = $nativeKb
        views       = $views
        activities  = $activities
        frames      = $frames
        janky       = $janky
        p90Ms       = $p90Ms
        p95Ms       = $p95Ms
        p99Ms       = $p99Ms
        topActivity = $topActivity
    }
}

# --- Pre-adb allowlist check ---------------------------------------------------------------------
try {
    $preGuard = Assert-TestDeviceAllowed -Serial $Serial -RepoRoot $repoRoot -Caller 'live-device-load'
} catch {
    Stop-Load -ExitCode 2 -Message $_.Exception.Message
}

# --- Resolve profile defaults --------------------------------------------------------------------
$preset = switch ($Profile) {
    'smoke'    { @{ duration = 25;  interval = 10; events = 80 } }
    'standard' { @{ duration = 300; interval = 30; events = 1000 } }
    'soak'     { @{ duration = 900; interval = 60; events = 2500 } }
}
$effDuration = if ($DurationSeconds -gt 0) { $DurationSeconds } else { $preset.duration }
$effInterval = if ($SampleIntervalSeconds -gt 0) { $SampleIntervalSeconds } else { $preset.interval }
$effEvents = if ($MonkeyEvents -gt 0) { $MonkeyEvents } else { $preset.events }

# --- Locate adb & verify online device + hardware serial -----------------------------------------
$script:Adb = Find-Adb
if (-not $script:Adb) { Stop-Load -ExitCode 2 -Message 'adb not found.' }

$devState = (Invoke-AdbRaw -AdbArgs @('get-state')) -join ''
if ($script:LastAdbExit -ne 0 -or $devState.Trim() -ne 'device') {
    Stop-Load -ExitCode 2 -Message "device '$Serial' is not online (state: '$($devState.Trim())')."
}

try {
    $postGuard = Assert-TestDeviceAllowed -Serial $Serial -Adb $script:Adb -RepoRoot $repoRoot -Caller 'live-device-load'
} catch {
    Stop-Load -ExitCode 2 -Message $_.Exception.Message
}

$hwSerial = Resolve-DeviceHardwareSerial -Adb $script:Adb -Serial $Serial
$leaseKey = if ($hwSerial) { $hwSerial } else { $Serial }

# --- Verify package & read device metadata -------------------------------------------------------
$pmPath = Invoke-ShellText "pm path $Package"
if ($pmPath -notmatch '^package:') {
    Stop-Load -ExitCode 2 -Message "$Package is not installed on $Serial."
}
$pkgDump = Invoke-ShellText "dumpsys package $Package"
$versionName = if ($pkgDump -match 'versionName=([^\s]+)') { $Matches[1] } else { 'unknown' }
$versionCode = if ($pkgDump -match 'versionCode=(\d+)') { $Matches[1] } else { 'unknown' }
$model = Invoke-ShellText 'getprop ro.product.model'
$androidRelease = Invoke-ShellText 'getprop ro.build.version.release'
$sdkInt = Invoke-ShellText 'getprop ro.build.version.sdk'
$wmSizeRaw = Invoke-ShellText 'wm size'
$wmDensityRaw = Invoke-ShellText 'wm density'

$physW = 1080
$physH = 1920
if ($wmSizeRaw -match 'Physical size:\s*(\d+)x(\d+)') {
    $physW = [int]$Matches[1]
    $physH = [int]$Matches[2]
}
$targetRotation = Resolve-TargetUserRotation -PhysicalWidth $physW -PhysicalHeight $physH -Orientation $Orientation

$exactCommand = "pwsh -NoProfile -File scripts/devtest/live-device-load.ps1 -Serial $Serial -Orientation $Orientation -Profile $Profile -Package $Package -DurationSeconds $effDuration -SampleIntervalSeconds $effInterval -MonkeyEvents $effEvents -Seed $Seed"

if ($DryRun) {
    $plan = [pscustomobject]@{
        verdict            = 'DRY_RUN'
        exitCode           = 0
        allowed            = $true
        kind               = $postGuard.Kind
        deviceName         = $postGuard.DeviceName
        serial             = $Serial
        hardwareSerial     = $hwSerial
        leaseKey           = $leaseKey
        model              = $model
        androidRelease     = $androidRelease
        sdkInt             = $sdkInt
        physicalSize       = "${physW}x${physH}"
        density            = $wmDensityRaw
        orientation        = $Orientation
        targetUserRotation = $targetRotation
        package            = $Package
        versionName        = $versionName
        versionCode        = $versionCode
        profile            = $Profile
        durationSeconds    = $effDuration
        intervalSeconds    = $effInterval
        monkeyEvents       = $effEvents
        seed               = $Seed
        command            = $exactCommand
    }
    if ($Json) {
        $plan | ConvertTo-Json -Depth 4 -Compress
    } else {
        Write-Host "live-device-load: DRY_RUN - $Serial ($model, API $sdkInt) $Orientation (user_rotation=$targetRotation) pkg=$Package $versionName ($versionCode) duration=${effDuration}s interval=${effInterval}s events=$effEvents"
    }
    exit 0
}

# --- Prepare output directory --------------------------------------------------------------------
if (-not $OutDir) {
    $safeSerial = ($Serial -replace '[^A-Za-z0-9._-]', '_')
    $OutDir = Join-Path $repoRoot ("temp/scratch/live-device-load/$safeSerial-$Orientation-{0:yyyyMMdd-HHmmss}" -f (Get-Date))
}
$OutDir = (New-FmsFileDoItem -ItemType Directory -Force $OutDir).FullName
$evidenceDir = (New-FmsFileDoItem -ItemType Directory -Force (Join-Path $OutDir 'evidence')).FullName

# --- Acquire device lease ------------------------------------------------------------------------
$leaseScript = Join-Path $PSScriptRoot 'device-lease.ps1'
$adbWrapper = Join-Path $PSScriptRoot 'adb.ps1'
$claimedLease = $false
if (-not $SkipLease) {
    $leaseRaw = & pwsh -NoProfile -File $leaseScript -Verb Claim -Id $leaseKey -Reason 'live-device-load' -Json 2>&1
    $leaseExit = $LASTEXITCODE
    if ($leaseExit -eq 3) {
        Stop-Load -ExitCode 3 -Message "device lease '$leaseKey' held by another session: $($leaseRaw -join ' ')"
    }
    if ($leaseExit -ne 0) {
        Stop-Load -ExitCode 2 -Message "device-lease claim failed (exit $leaseExit): $($leaseRaw -join ' ')"
    }
    try {
        $leaseObj = ($leaseRaw -join "`n") | ConvertFrom-Json
        $claimedLease = ($leaseObj.outcome -eq 'claimed')
    } catch {
        $claimedLease = $true
    }
}

$stateBegun = $false
$leakDisabled = $false
$leakDisableOutput = ''
$appSwitches = 0
$leakSwitches = 0
$origAccel = $null
$origRot = $null
$leakLauncher = "$Package/leakcanary.internal.activity.LeakLauncherActivity"
$crashDir = "/sdcard/Android/data/$Package/files/logs"
$samples = [System.Collections.Generic.List[object]]::new()
$monkeyCrashes = 0
$monkeyAnrs = 0
$totalInjected = 0
$coldStartMs = $null
$screenshotSaved = $false
$newCrashFiles = @()
$crashBufferLines = @()
$anrLines = @()
$runStart = Get-Date
$runError = $null

try {
    & pwsh -NoProfile -File $adbWrapper state-begin -DeviceId $Serial *> $null
    $stateBegun = ($LASTEXITCODE -eq 0)

    # Wake screen and optionally unlock keyguard only when caller supplied -Pin.
    $null = Invoke-ShellText 'input keyevent KEYCODE_WAKEUP'
    Wait-FmsFileDoDuration -Milliseconds 400
    if ($Pin) {
        $policy = Invoke-ShellText 'dumpsys window policy'
        if ($policy -match 'isKeyguardLocked=true|mShowingLockscreen=true|showing=true') {
            $swipeStartY = [int]($physH * 0.80)
            $swipeEndY = [int]($physH * 0.25)
            $swipeX = [int]($physW * 0.50)
            $null = Invoke-ShellText "input swipe $swipeX $swipeStartY $swipeX $swipeEndY 300"
            Wait-FmsFileDoDuration -Milliseconds 500
            $null = Invoke-ShellText "input text $Pin"
            $null = Invoke-ShellText 'input keyevent KEYCODE_ENTER'
            Wait-FmsFileDoDuration -Milliseconds 800
        }
    }

    $origAccelRaw = Invoke-ShellText 'settings get system accelerometer_rotation'
    $origRotRaw = Invoke-ShellText 'settings get system user_rotation'
    if ($origAccelRaw -match '^[01]$') { $origAccel = $origAccelRaw }
    if ($origRotRaw -match '^[0-3]$') { $origRot = $origRotRaw }

    $null = Invoke-ShellText 'settings put system accelerometer_rotation 0'
    $null = Invoke-ShellText "settings put system user_rotation $targetRotation"
    $null = Invoke-ShellText "wm user-rotation lock $targetRotation"
    Wait-FmsFileDoDuration -Milliseconds 1000
    $rotCheck = Invoke-ShellText 'settings get system user_rotation'
    if ($rotCheck.Trim() -ne "$targetRotation") {
        throw "could not pin orientation '$Orientation': expected user_rotation=$targetRotation, got '$rotCheck'"
    }

    $disableOut = Invoke-ShellText "pm disable $leakLauncher"
    if ($disableOut -match 'new state: disabled') { $leakDisabled = $true }
    $leakDisableOutput = "$(@($disableOut -split "`r?`n")[0])".Trim()

    $null = Invoke-AdbRaw -AdbArgs @('logcat', '-b', 'crash', '-c')
    $crashBefore = @((Invoke-ShellText "ls $crashDir 2>/dev/null") -split "`r?`n" | Where-Object { $_ -like 'fastmediasorter_crash_*' })

    $null = Invoke-ShellText "am force-stop $Package"
    $null = Invoke-ShellText "dumpsys gfxinfo $Package reset"

    $startOut = Invoke-ShellText "am start -W -n $Package/com.sza.fastmediasorter.ui.main.MainActivity"
    if ($startOut -match 'TotalTime:\s*(\d+)') { $coldStartMs = [int]$Matches[1] }
    Wait-FmsFileDoDuration -Seconds 2

    # Warm-up baseline sample (index 0).
    $samples.Add((Read-DeviceSample -Index 0))

    $targetWaves = [math]::Max(2, [int][math]::Ceiling($effDuration / [double][math]::Max(1, $effInterval)))
    $waveEvents = [math]::Max(10, [int][math]::Ceiling($effEvents / [double]$targetWaves))

    # Active viewport dimensions follow pinned orientation.
    $minDim = [math]::Min($physW, $physH)
    $maxDim = [math]::Max($physW, $physH)
    $viewW = if ($Orientation -eq 'landscape') { $maxDim } else { $minDim }
    $viewH = if ($Orientation -eq 'landscape') { $minDim } else { $maxDim }
    $cx = [int]($viewW * 0.50)
    $yDownStart = [int]($viewH * 0.65)
    $yDownEnd = [int]($viewH * 0.35)

    $wave = 0
    while ($wave -lt $targetWaves -or ((Get-Date) - $runStart).TotalSeconds -lt $effDuration) {
        $waveStart = Get-Date
        $wave++
        $waveSeed = $Seed + $wave

        $null = Invoke-ShellText "input swipe $cx $yDownStart $cx $yDownEnd 450"
        Wait-FmsFileDoDuration -Milliseconds 300
        $null = Invoke-ShellText "input swipe $cx $yDownEnd $cx $yDownStart 450"
        Wait-FmsFileDoDuration -Milliseconds 300

        $monkeyOut = Invoke-AdbRaw -AdbArgs @('shell', 'monkey', '-p', $Package, '-s', "$waveSeed", '--throttle', '80', '--pct-syskeys', '0', '--pct-appswitch', '2', '--pct-rotation', '0', '-v', "$waveEvents")
        $monkeyLogPath = Join-Path $evidenceDir ("monkey-wave-{0:D2}.txt" -f $wave)
        $monkeyOut | Set-FmsFileDoContent -LiteralPath $monkeyLogPath -Encoding utf8NoBOM

        if (@($monkeyOut -match "device '.*' not found|device offline|no devices/emulators found").Count -gt 0) {
            throw "device '$Serial' disconnected during monkey wave $wave"
        }

        $escPkg = [regex]::Escape($Package)
        if (@($monkeyOut -match "^// CRASH: $escPkg").Count -gt 0) { $monkeyCrashes++ }
        if (@($monkeyOut -match "^// NOT RESPONDING: $escPkg").Count -gt 0) { $monkeyAnrs++ }
        $injLine = ($monkeyOut -match '^Events injected:\s*\d+' | Select-Object -Last 1)
        if ($injLine -match '(\d+)') { $totalInjected += [int]$Matches[1] }
        $switchCount = Measure-MonkeySwitches -Lines $monkeyOut
        $appSwitches += $switchCount.app
        $leakSwitches += $switchCount.leakCanary

        # Re-assert orientation if monkey or an app activity attempted to drift it.
        $curRot = Invoke-ShellText 'settings get system user_rotation'
        if ($curRot.Trim() -ne "$targetRotation") {
            $null = Invoke-ShellText "settings put system user_rotation $targetRotation"
        }

        $waveElapsed = ((Get-Date) - $waveStart).TotalSeconds
        $remainingSleep = [int][math]::Floor($effInterval - $waveElapsed)
        if ($remainingSleep -gt 0 -and $wave -lt $targetWaves) {
            Wait-FmsFileDoDuration -Seconds $remainingSleep
        }

        $samples.Add((Read-DeviceSample -Index $wave))
        if ($wave -ge ($targetWaves + 2)) { break }
    }

    $remoteShot = '/sdcard/fms_load_final.png'
    $null = Invoke-ShellText "screencap -p $remoteShot"
    $localShot = Join-Path $OutDir 'final-screen.png'
    $null = Invoke-AdbRaw -AdbArgs @('pull', $remoteShot, $localShot)
    if (Test-FmsFileDoPath -LiteralPath $localShot -PathType Leaf) { $screenshotSaved = $true }
    $null = Invoke-ShellText "rm -f $remoteShot"

    $crashBufRaw = Invoke-AdbRaw -AdbArgs @('logcat', '-b', 'crash', '-d')
    $crashBufferLines = @($crashBufRaw | Where-Object { $_ -and $_ -notlike '---------*' })
    if ($crashBufferLines.Count -gt 0) {
        $crashBufferLines | Set-FmsFileDoContent -LiteralPath (Join-Path $evidenceDir 'crash-buffer.txt') -Encoding utf8NoBOM
    }

    $anrRaw = Invoke-AdbRaw -AdbArgs @('logcat', '-b', 'events,main,system', '-d')
    $anrLines = @($anrRaw | Where-Object { $_ -match "ANR in $([regex]::Escape($Package))|am_anr.*$([regex]::Escape($Package))" })
    if ($anrLines.Count -gt 0) {
        $anrLines | Set-FmsFileDoContent -LiteralPath (Join-Path $evidenceDir 'anr-lines.txt') -Encoding utf8NoBOM
    }

    $crashAfter = @((Invoke-ShellText "ls $crashDir 2>/dev/null") -split "`r?`n" | Where-Object { $_ -like 'fastmediasorter_crash_*' })
    $newCrashFiles = @($crashAfter | Where-Object { $crashBefore -notcontains $_ })
    foreach ($cf in $newCrashFiles) {
        $null = Invoke-AdbRaw -AdbArgs @('pull', "$crashDir/$cf", (Join-Path $evidenceDir $cf))
    }

    $null = Invoke-ShellText "am force-stop $Package"
} catch {
    $runError = $_.Exception.Message
} finally {
    $stillOnline = (((Invoke-AdbRaw -AdbArgs @('get-state')) -join '').Trim() -eq 'device')
    if ($stillOnline) {
        if ($leakDisabled) {
            $null = Invoke-ShellText "pm enable $leakLauncher"
        }
        if ($origAccel -eq '1') {
            $null = Invoke-ShellText 'wm user-rotation free'
        }
        if ($null -ne $origRot) {
            $null = Invoke-ShellText "settings put system user_rotation $origRot"
        }
        if ($null -ne $origAccel) {
            $null = Invoke-ShellText "settings put system accelerometer_rotation $origAccel"
        }
        if ($stateBegun) {
            & pwsh -NoProfile -File $adbWrapper state-check -DeviceId $Serial *> $null
        }
    }
    if ($claimedLease) {
        & pwsh -NoProfile -File $leaseScript -Verb Release -Id $leaseKey *> $null
    }
}

if ($runError) {
    Stop-Load -ExitCode 2 -Message $runError
}

$elapsedSeconds = ((Get-Date) - $runStart).TotalSeconds
$bufferCrashHits = @($crashBufferLines | Where-Object { $_ -match [regex]::Escape($Package) }).Count
$totalCrashes = $monkeyCrashes + $newCrashFiles.Count + $(if ($bufferCrashHits -gt 0 -and $monkeyCrashes -eq 0) { 1 } else { 0 })
$totalAnrs = $monkeyAnrs + $(if ($anrLines.Count -gt 0 -and $monkeyAnrs -eq 0) { 1 } else { 0 })

$summary = Measure-LoadSamplesSummary -Samples @($samples) -ElapsedSeconds $elapsedSeconds -GrowthLimitMbPerHour $GrowthLimitMbPerHour -Crashes $totalCrashes -Anrs $totalAnrs -SlopeSigmas $SlopeSigmas -AppSwitches $appSwitches -ActivitiesPerSwitchLimit $ActivitiesPerSwitchLimit -MinAppSwitches $MinAppSwitches

$csvPath = Join-Path $OutDir 'samples.csv'
$samples | Export-Csv -LiteralPath $csvPath -NoTypeInformation -Encoding utf8NoBOM

$report = [pscustomobject]@{
    verdict         = $summary.verdict
    serial          = $Serial
    hardwareSerial  = $hwSerial
    deviceName      = $postGuard.DeviceName
    model           = $model
    androidRelease  = $androidRelease
    sdkInt          = $sdkInt
    physicalSize    = "${physW}x${physH}"
    density         = $wmDensityRaw
    orientation     = $Orientation
    targetRotation  = $targetRotation
    package         = $Package
    versionName     = $versionName
    versionCode     = $versionCode
    profile         = $Profile
    coldStartMs     = $coldStartMs
    eventsInjected  = $totalInjected
    seed            = $Seed
    command         = $exactCommand
    outDir          = $OutDir
    screenshotSaved = $screenshotSaved
    newCrashFiles   = @($newCrashFiles)
    leakLauncher    = [pscustomobject]@{
        disabled       = $leakDisabled
        disableOutput  = $leakDisableOutput
        monkeySwitches = $leakSwitches
    }
    metrics         = $summary
}

$jsonPath = Join-Path $OutDir 'report.json'
$report | ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $jsonPath -Encoding utf8NoBOM

$mdLines = @(
    "# Live-Device Load Report - $model ($Orientation)",
    '',
    "- **Verdict:** $($summary.verdict)",
    "- **Device:** $Serial (hw: $hwSerial, $model, Android $androidRelease SDK $sdkInt, ${physW}x${physH})",
    "- **Build:** $Package $versionName ($versionCode)",
    "- **Orientation:** $Orientation (user_rotation=$targetRotation)",
    "- **Profile:** $Profile (duration: $($summary.elapsedSeconds)s, samples: $($summary.samples), events: $totalInjected, seed: $Seed)",
    "- **Cold start:** $(if ($null -ne $coldStartMs) { "${coldStartMs}ms" } else { 'n/a' })",
    "- **Memory (PSS MB):** min=$($summary.minPssMb), max=$($summary.maxPssMb), final=$($summary.finalPssMb), slope=$($summary.pssSlopeMbPerHr) +/- $($summary.pssSlopeStdErrMbPerHr) MB/hr (standard error), limit=$($summary.growthLimitMbHr), state=$($summary.slopeState)",
    "- **Live objects:** appSwitches=$($summary.appSwitches), activities growth=$($summary.activitiesGrowth) ($($summary.activitiesPerSwitch)/switch, gated=$($summary.activityGrowthGated), exceeded=$($summary.activityGrowthExceeded)), views growth=$($summary.viewsGrowth) ($($summary.viewsPerSwitch)/switch)",
    "- **LeakCanary launcher:** disabled=$leakDisabled, monkey switches into it=$leakSwitches, pm output: $leakDisableOutput",
    "- **Heaps (max MB):** java=$($summary.maxJavaMb), native=$($summary.maxNativeMb)",
    "- **Frames:** total=$($summary.totalFrames), janky=$($summary.jankyFrames) ($($summary.jankyPercent)%), maxP90=$($summary.maxP90Ms)ms, maxP95=$($summary.maxP95Ms)ms, maxP99=$($summary.maxP99Ms)ms",
    "- **Stability:** crashes=$totalCrashes, anrs=$totalAnrs, processRestarts=$($summary.processRestarts), newCrashFiles=$($newCrashFiles.Count)",
    "- **Command:** ``$exactCommand``",
    "- **Artifacts:** ``samples.csv``, ``report.json``, $(if ($screenshotSaved) { '``final-screen.png``' } else { 'no screenshot' })"
)
$mdPath = Join-Path $OutDir 'report.md'
$mdLines | Set-FmsFileDoContent -LiteralPath $mdPath -Encoding utf8NoBOM

$exitCode = if ($summary.verdict -eq 'PASS') { 0 } else { 1 }
if ($Json) {
    $report | ConvertTo-Json -Depth 6 -Compress
} else {
    Write-Host "live-device-load: $($summary.verdict) - $Serial ($Orientation) samples=$($summary.samples) pssMax=$($summary.maxPssMb)MB slope=$($summary.pssSlopeMbPerHr)+/-$($summary.pssSlopeStdErrMbPerHr)MB/hr($($summary.slopeState)) activitiesPerSwitch=$($summary.activitiesPerSwitch) leakLauncherDisabled=$leakDisabled frames=$($summary.totalFrames) janky=$($summary.jankyPercent)% crashes=$totalCrashes anrs=$totalAnrs restarts=$($summary.processRestarts) out=$OutDir"
}
exit $exitCode
