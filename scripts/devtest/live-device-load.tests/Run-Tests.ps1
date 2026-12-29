#requires -Version 7.0
<#
.SYNOPSIS
    Fast hermetic contract suite for live-device load-test harness and fleet device guard.

.DESCRIPTION
    Subject: scripts/devtest/live-device-load.ps1, scripts/devtest/lib/test-device-guard.ps1, scripts/devtest/long-run-sample.ps1, scripts/devtest/monkey-sweep.ps1

    Hermetic: zero live adb calls, zero device mutations. Exercises:
      - docs/DEVICE_FLEET.md allowlist parsing and protected serial override
      - wireless mDNS serial matching and unknown-device refusal
      - Resolve-TargetUserRotation for natural-portrait and natural-landscape hardware
      - Measure-LoadSamplesSummary verdict logic (flat PASS, short smoke slope advisory, long slope FAIL, crash/ANR/restart FAIL)
      - slope standard error (noise-bound slope 'unresolved'), Activities growth per app switch, Measure-MonkeySwitches
      - process-level CLI refusal (exit 2) for live-device-load.ps1, long-run-sample.ps1, and monkey-sweep.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/live-device-load.tests/Run-Tests.ps1

.NOTES
    Exit codes:
      0 - every assertion passed
      1 - at least one assertion failed
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$suiteDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $suiteDir '../../..')).Path
$guardLib = Join-Path $repoRoot 'scripts/devtest/lib/test-device-guard.ps1'
$loadScript = Join-Path $repoRoot 'scripts/devtest/live-device-load.ps1'
$longRunScript = Join-Path $repoRoot 'scripts/devtest/long-run-sample.ps1'
$monkeyScript = Join-Path $repoRoot 'scripts/devtest/monkey-sweep.ps1'

$script:passed = 0
$script:failed = 0

function Assert-Equal {
    param($Expected, $Actual, [string]$Label)
    if ("$Expected" -eq "$Actual") {
        Write-Host "PASS | $Label"
        $script:passed++
    } else {
        Write-Host "FAIL | $Label -> expected: $Expected | actual: $Actual"
        $script:failed++
    }
}

function Assert-True {
    param([bool]$Condition, [string]$Label, [string]$Detail = '')
    Assert-Equal $true $Condition ($Label + $(if ($Detail) { " ($Detail)" } else { '' }))
}

$runDir = Join-Path $repoRoot ("temp/scratch/live-device-load-tests-$PID")
if (Test-FmsFileDoPath -LiteralPath $runDir) { Remove-FmsFileDoItem -Path $runDir -Permanent }
New-FmsFileDoItem -ItemType Directory -Path $runDir -Force | Out-Null

# Blank adb discovery env vars so CLI refusal tests prove refusal happens before adb.
$prevAndroidHome = $env:ANDROID_HOME
$prevAndroidSdk = $env:ANDROID_SDK_ROOT
$env:ANDROID_HOME = ''
$env:ANDROID_SDK_ROOT = ''

try {
    . $guardLib
    . $loadScript -Serial 'emulator-5554'

    # 1. Parse real docs/DEVICE_FLEET.md
    $allowed = @(Get-AllowedTestDeviceSerials -RepoRoot $repoRoot)
    $allowedSerials = @($allowed | ForEach-Object { $_.Serial })
    Assert-True ($allowedSerials -contains 'RFCR110NBQJ') 'fleet allowlist includes Galaxy S21+ (RFCR110NBQJ)' ($allowedSerials -join ',')
    Assert-True ($allowedSerials -contains 'R9WN61C0Q6J') 'fleet allowlist includes Galaxy Tab A 8.0 (R9WN61C0Q6J)' ($allowedSerials -join ',')
    Assert-True ($allowedSerials -contains '420048a1d8c7545d') 'fleet allowlist includes Galaxy J5 Prime (420048a1d8c7545d)' ($allowedSerials -join ',')
    Assert-True ($allowedSerials -notcontains 'R5CY9070WNB') 'fleet allowlist excludes owner S25 FE'
    Assert-True ($allowedSerials -notcontains 'RFGL1148CRZ') 'fleet allowlist excludes owner Watch 7'
    Assert-True ($allowedSerials -notcontains 'RFCRA133MXB') 'fleet allowlist excludes guest S20 FE'
    Assert-True ($allowedSerials -notcontains '2G0YC5ZG5608DL') 'fleet allowlist excludes Quest 3'

    # 2. Allow checks
    $rEmu = Test-TestDeviceSerialAllowed -Serial 'emulator-5554' -RepoRoot $repoRoot
    Assert-Equal $true $rEmu.Allowed 'emulator-5554 allowed'
    Assert-Equal 'emulator' $rEmu.Kind 'emulator-5554 kind'

    $rS21 = Test-TestDeviceSerialAllowed -Serial 'RFCR110NBQJ' -RepoRoot $repoRoot
    Assert-Equal $true $rS21.Allowed 'RFCR110NBQJ allowed'
    Assert-Equal 'test-device' $rS21.Kind 'RFCR110NBQJ kind'

    $rTabMdns = Test-TestDeviceSerialAllowed -Serial 'adb-R9WN61C0Q6J-tok99._adb-tls-connect._tcp' -RepoRoot $repoRoot
    Assert-Equal $true $rTabMdns.Allowed 'tablet wireless mDNS allowed'

    # 3. Refuse checks
    $rOwnerPhone = Test-TestDeviceSerialAllowed -Serial 'R5CY9070WNB' -RepoRoot $repoRoot
    Assert-Equal $false $rOwnerPhone.Allowed 'R5CY9070WNB refused'
    Assert-Equal 'protected' $rOwnerPhone.Kind 'R5CY9070WNB kind protected'

    $rWatchMdns = Test-TestDeviceSerialAllowed -Serial 'adb-RFGL1148CRZ-abc._adb-tls-connect._tcp' -RepoRoot $repoRoot -ProtectedSerials @('RFGL1148CRZ')
    Assert-Equal $false $rWatchMdns.Allowed 'personal watch mDNS refused'

    $rGuest = Test-TestDeviceSerialAllowed -Serial 'RFCRA133MXB' -RepoRoot $repoRoot
    Assert-Equal $false $rGuest.Allowed 'guest phone refused'

    $rQuest = Test-TestDeviceSerialAllowed -Serial '2G0YC5ZG5608DL' -RepoRoot $repoRoot
    Assert-Equal $false $rQuest.Allowed 'Quest 3 refused'

    $rUnknown = Test-TestDeviceSerialAllowed -Serial 'LGH930f69496af' -RepoRoot $repoRoot
    Assert-Equal $false $rUnknown.Allowed 'unknown device refused'
    Assert-Equal 'unknown' $rUnknown.Kind 'unknown device kind'

    $rOverride = Test-TestDeviceSerialAllowed -Serial 'RFCR110NBQJ' -RepoRoot $repoRoot -ProtectedSerials @('RFCR110NBQJ')
    Assert-Equal $false $rOverride.Allowed 'protected override beats fleet allowlist'

    $rMissingDoc = Test-TestDeviceSerialAllowed -Serial 'RFCR110NBQJ' -RepoRoot $repoRoot -FleetPath (Join-Path $runDir 'missing.md')
    Assert-Equal $false $rMissingDoc.Allowed 'missing DEVICE_FLEET.md fails closed'

    # 4. Orientation math
    Assert-Equal 0 (Resolve-TargetUserRotation -PhysicalWidth 1080 -PhysicalHeight 2400 -Orientation 'portrait') 'S21+ natural portrait -> portrait 0'
    Assert-Equal 1 (Resolve-TargetUserRotation -PhysicalWidth 1080 -PhysicalHeight 2400 -Orientation 'landscape') 'S21+ natural portrait -> landscape 1'
    Assert-Equal 0 (Resolve-TargetUserRotation -PhysicalWidth 800 -PhysicalHeight 1280 -Orientation 'portrait') 'Tab A natural portrait -> portrait 0'
    Assert-Equal 1 (Resolve-TargetUserRotation -PhysicalWidth 800 -PhysicalHeight 1280 -Orientation 'landscape') 'Tab A natural portrait -> landscape 1'
    Assert-Equal 0 (Resolve-TargetUserRotation -PhysicalWidth 1280 -PhysicalHeight 800 -Orientation 'landscape') 'natural landscape tablet -> landscape 0'
    Assert-Equal 1 (Resolve-TargetUserRotation -PhysicalWidth 1280 -PhysicalHeight 800 -Orientation 'portrait') 'natural landscape tablet -> portrait 1'

    # 5. Summary aggregation and verdict rules
    $flatSamples = @(
        [pscustomobject]@{ t = 0;   pid = '100'; pssKb = 102400; javaKb = 20480; nativeKb = 40960; frames = 10; janky = 1; p90Ms = 12; p95Ms = 16; p99Ms = 20 },
        [pscustomobject]@{ t = 100; pid = '100'; pssKb = 103424; javaKb = 21504; nativeKb = 41984; frames = 20; janky = 2; p90Ms = 14; p95Ms = 18; p99Ms = 22 },
        [pscustomobject]@{ t = 200; pid = '100'; pssKb = 103424; javaKb = 21504; nativeKb = 41984; frames = 30; janky = 3; p90Ms = 13; p95Ms = 17; p99Ms = 21 },
        [pscustomobject]@{ t = 300; pid = '100'; pssKb = 104448; javaKb = 21504; nativeKb = 41984; frames = 40; janky = 4; p90Ms = 15; p95Ms = 19; p99Ms = 25 }
    )
    $sFlat = Measure-LoadSamplesSummary -Samples $flatSamples -ElapsedSeconds 300 -GrowthLimitMbPerHour 60 -Crashes 0 -Anrs 0
    Assert-Equal 'PASS' $sFlat.verdict 'flat long run PASS'
    Assert-Equal 100 $sFlat.totalFrames 'flat total frames sum'
    Assert-Equal 10 $sFlat.jankyFrames 'flat janky frames sum'
    Assert-Equal 10 $sFlat.jankyPercent 'flat janky percent'
    Assert-Equal 15 $sFlat.maxP90Ms 'flat max p90'

    $growSamples = @(
        [pscustomobject]@{ t = 0;   pid = '100'; pssKb = 102400; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 },
        [pscustomobject]@{ t = 60;  pid = '100'; pssKb = 122880; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 },
        [pscustomobject]@{ t = 120; pid = '100'; pssKb = 143360; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 },
        [pscustomobject]@{ t = 180; pid = '100'; pssKb = 163840; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 }
    )
    $sShort = Measure-LoadSamplesSummary -Samples $growSamples -ElapsedSeconds 30 -GrowthLimitMbPerHour 60 -Crashes 0 -Anrs 0
    Assert-Equal 'PASS' $sShort.verdict 'short smoke run does not gate PSS slope'
    Assert-Equal $false $sShort.slopeGated 'short smoke run slopeGated=false'

    $sGrow = Measure-LoadSamplesSummary -Samples $growSamples -ElapsedSeconds 200 -GrowthLimitMbPerHour 60 -Crashes 0 -Anrs 0
    Assert-Equal 'FAIL' $sGrow.verdict 'long run with excess slope FAIL'
    Assert-Equal $true $sGrow.slopeExceeded 'long run slopeExceeded=true'

    $sCrash = Measure-LoadSamplesSummary -Samples $flatSamples -ElapsedSeconds 30 -Crashes 1 -Anrs 0
    Assert-Equal 'FAIL' $sCrash.verdict 'crash triggers FAIL'

    $sAnr = Measure-LoadSamplesSummary -Samples $flatSamples -ElapsedSeconds 30 -Crashes 0 -Anrs 1
    Assert-Equal 'FAIL' $sAnr.verdict 'ANR triggers FAIL'

    $restartSamples = @(
        [pscustomobject]@{ t = 0;  pid = '100'; pssKb = 102400; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 },
        [pscustomobject]@{ t = 20; pid = '200'; pssKb = 102400; javaKb = 10240; nativeKb = 20480; frames = 10; janky = 0; p90Ms = 8; p95Ms = 10; p99Ms = 12 }
    )
    $sRestart = Measure-LoadSamplesSummary -Samples $restartSamples -ElapsedSeconds 20 -Crashes 0 -Anrs 0
    Assert-Equal 'FAIL' $sRestart.verdict 'process restart triggers FAIL'
    Assert-Equal 1 $sRestart.processRestarts 'processRestarts count'

    # Noise around a rising fit: the slope is over the limit but inside its own error.
    $noisy = @()
    $noise = 100, 140, 80, 120, 90, 150
    for ($i = 0; $i -lt $noise.Count; $i++) {
        $noisy += [pscustomobject]@{ t = $i * 60; pid = '100'; pssKb = $noise[$i] * 1024; javaKb = 1; nativeKb = 1; frames = 0; janky = 0; p90Ms = 0; p95Ms = 0; p99Ms = 0 }
    }
    $sNoisy = Measure-LoadSamplesSummary -Samples $noisy -ElapsedSeconds 300
    Assert-True ($sNoisy.pssSlopeMbPerHr -gt 60) 'noisy run slope is above the limit' "$($sNoisy.pssSlopeMbPerHr)"
    Assert-True ($sNoisy.pssSlopeStdErrMbPerHr -gt 60) 'noisy run standard error is above the limit' "$($sNoisy.pssSlopeStdErrMbPerHr)"
    Assert-Equal 'unresolved' $sNoisy.slopeState 'noisy run slope unresolved'
    Assert-Equal 'PASS' $sNoisy.verdict 'noisy run does not FAIL on slope'
    Assert-Equal 'exceeded' $sGrow.slopeState 'noise-free growth exceeded'
    $constant = @(0, 100, 200, 300 | ForEach-Object { [pscustomobject]@{ t = $_; pid = '100'; pssKb = 102400; javaKb = 1; nativeKb = 1; frames = 0; janky = 0; p90Ms = 0; p95Ms = 0; p99Ms = 0 } })
    Assert-Equal 'within' (Measure-LoadSamplesSummary -Samples $constant -ElapsedSeconds 300).slopeState 'constant PSS within'

    $stack = @(1, 9, 20 | ForEach-Object { [pscustomobject]@{ t = $_; pid = '100'; pssKb = 102400; javaKb = 1; nativeKb = 1; views = $_ * 100; activities = $_; frames = 0; janky = 0; p90Ms = 0; p95Ms = 0; p99Ms = 0 } })
    $sStack = Measure-LoadSamplesSummary -Samples $stack -ElapsedSeconds 30 -AppSwitches 15
    Assert-Equal 'FAIL' $sStack.verdict 'stacking activities FAIL'
    Assert-Equal 1.27 $sStack.activitiesPerSwitch 'activities per switch'
    Assert-Equal $true $sStack.activityGrowthExceeded 'activity growth exceeded'
    $sFew = Measure-LoadSamplesSummary -Samples $stack -ElapsedSeconds 30 -AppSwitches 3
    Assert-Equal 'PASS' $sFew.verdict 'too few switches do not gate activity growth'
    $sReuse = Measure-LoadSamplesSummary -Samples $stack -ElapsedSeconds 30 -AppSwitches 60
    Assert-Equal 'PASS' $sReuse.verdict 'growth below the per-switch limit PASS'

    $switches = Measure-MonkeySwitches -Lines @(
        ':Switch: #Intent;action=android.intent.action.MAIN;component=a.b/a.b.MainActivity;end',
        ':Switch: #Intent;action=android.intent.action.MAIN;component=a.b/leakcanary.internal.activity.LeakLauncherActivity;end',
        'Events injected: 100', '')
    Assert-Equal 1 $switches.app 'app switches counted'
    Assert-Equal 1 $switches.leakCanary 'LeakCanary switches counted apart'

    # 6. Process-level CLI refusal tests (must exit 2 before calling adb)
    $cliCases = @(
        @{ name = 'live-device-load protected'; file = $loadScript; args = @('-Serial', 'R5CY9070WNB', '-DryRun') },
        @{ name = 'live-device-load unknown';   file = $loadScript; args = @('-Serial', 'UNKNOWN123', '-DryRun') },
        @{ name = 'long-run-sample protected';  file = $longRunScript; args = @('-Verb', 'Stop', '-Serial', 'R5CY9070WNB', '-Name', 'test') },
        @{ name = 'long-run-sample unknown';    file = $longRunScript; args = @('-Verb', 'Stop', '-Serial', 'UNKNOWN123', '-Name', 'test') },
        @{ name = 'monkey-sweep protected';     file = $monkeyScript; args = @('-Serial', 'R5CY9070WNB') },
        @{ name = 'monkey-sweep unknown';       file = $monkeyScript; args = @('-Serial', 'UNKNOWN123') }
    )
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    foreach ($tc in $cliCases) {
        $out = & pwsh -NoProfile -File $tc.file @($tc.args) 2>&1
        $code = $LASTEXITCODE
        Assert-Equal 2 $code "$($tc.name) exits 2"
        Assert-True (($out -join ' ') -match 'refused') "$($tc.name) explains refusal" ($out -join ' ')
    }
    $ErrorActionPreference = $prevEap
} finally {
    $env:ANDROID_HOME = $prevAndroidHome
    $env:ANDROID_SDK_ROOT = $prevAndroidSdk
    if (Test-FmsFileDoPath -LiteralPath $runDir) {
        Remove-FmsFileDoItem -Path $runDir -Permanent -IgnoreErrors
    }
}

Write-Host ''
Write-Host "live-device-load.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
