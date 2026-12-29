#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for scripts/devtest/input-parity-rung3.ps1 and scripts/devtest/input-parity-screens.json (S5520).

# Subject: scripts/devtest/input-parity-rung3.ps1, scripts/devtest/input-parity-screens.json

.DESCRIPTION
    Hermetic: verifies 100% screen and excluded coverage against ui-sweep-screens.json and
    wear-prerelease-screens.json, canonical INPUT-PARITY 0.9 actions and touch-locked variants,
    exit-2 precondition refusals, -DryRun artifacts, live fake-ADB passes (phone + watch),
    state-dependent handling, and guaranteed hid-detach / state-check cleanup in finally on failure.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/input-parity-rung3.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$runnerPath = Join-Path $repoRoot 'scripts/devtest/input-parity-rung3.ps1'
$matrixPath = Join-Path $repoRoot 'scripts/devtest/input-parity-screens.json'
$phoneSweepPath = Join-Path $repoRoot 'scripts/devtest/ui-sweep-screens.json'
$wearSweepPath = Join-Path $repoRoot 'scripts/devtest/wear-prerelease-screens.json'

$passed = 0
$failed = 0

function Assert-Equal {
    param($Expected, $Actual, [string]$Label)
    if ("$Expected" -eq "$Actual") {
        Write-Host "PASS | $Label"
        $script:passed++
        return
    }
    Write-Host "FAIL | $Label" -ForegroundColor Red
    Write-Host "     | expected: $Expected | actual: $Actual" -ForegroundColor Red
    $script:failed++
}

function Assert-True {
    param([bool]$Condition, [string]$Label)
    Assert-Equal $true $Condition $Label
}

function Invoke-Runner {
    param([string[]]$ArgList)
    $out = & pwsh -NoProfile -File $runnerPath @ArgList 2>&1
    return [pscustomobject]@{
        Exit = $LASTEXITCODE
        Text = (($out | ForEach-Object { $_.ToString() }) -join "`n")
    }
}

$tmpRoot = Join-Path $repoRoot ("temp/scratch/parity-rung3-tests-" + [guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Force -Path $tmpRoot | Out-Null

try {
    # 1. Matrix schema, canonical actions, S4898 boundary
    $matrix = Get-FmsFileDoContent -LiteralPath $matrixPath -Raw -Encoding UTF8 | ConvertFrom-Json
    Assert-Equal 'INPUT-PARITY' $matrix.contract 'matrix declares INPUT-PARITY contract'
    Assert-Equal '0.9' $matrix.version 'matrix declares version 0.9'
    Assert-Equal 3 $matrix.rung 'matrix declares rung 3'
    $expectedActions = @('confirm', 'cancel', 'back', 'context', 'move', 'page', 'next_previous', 'play_pause', 'seek', 'volume', 'search', 'select', 'help')
    Assert-Equal ($expectedActions -join ',') (@($matrix.actions) -join ',') 'matrix lists all 13 canonical section 3.1 actions'
    Assert-Equal 'S4898' $matrix.s4898Boundary.carrier 'matrix declares S4898 boundary'

    # 2. 100% phone coverage against ui-sweep-screens.json
    $phoneSweep = Get-FmsFileDoContent -LiteralPath $phoneSweepPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $expectedPhoneScreens = @($phoneSweep.screens | ForEach-Object { $_.id })
    $actualPhoneScreens = @($matrix.modules.phone.screens | ForEach-Object { $_.id })
    Assert-Equal ($expectedPhoneScreens.Count) ($actualPhoneScreens.Count) 'phone screens count matches ui-sweep-screens.json'
    $missingPhone = @($expectedPhoneScreens | Where-Object { $actualPhoneScreens -notcontains $_ })
    $extraPhone = @($actualPhoneScreens | Where-Object { $expectedPhoneScreens -notcontains $_ })
    Assert-Equal 0 $missingPhone.Count "zero missing phone screens ($($missingPhone -join ','))"
    Assert-Equal 0 $extraPhone.Count "zero extra phone screens ($($extraPhone -join ','))"

    $expectedPhoneExcl = @($phoneSweep.excluded | ForEach-Object { $_.activity })
    $actualPhoneExcl = @($matrix.modules.phone.excluded | ForEach-Object { $_.id })
    Assert-Equal ($expectedPhoneExcl.Count) ($actualPhoneExcl.Count) 'phone excluded count matches ui-sweep-screens.json'
    $missingPhoneExcl = @($expectedPhoneExcl | Where-Object { $actualPhoneExcl -notcontains $_ })
    Assert-Equal 0 $missingPhoneExcl.Count "zero missing phone excluded ($($missingPhoneExcl -join ','))"

    # 3. 100% watch coverage against wear-prerelease-screens.json
    $wearSweep = Get-FmsFileDoContent -LiteralPath $wearSweepPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $expectedWearScreens = @($wearSweep.screens | ForEach-Object { $_.id })
    $actualWearScreens = @($matrix.modules.watch.screens | ForEach-Object { $_.id })
    Assert-Equal ($expectedWearScreens.Count) ($actualWearScreens.Count) 'watch screens count matches wear-prerelease-screens.json'
    $missingWear = @($expectedWearScreens | Where-Object { $actualWearScreens -notcontains $_ })
    $extraWear = @($actualWearScreens | Where-Object { $expectedWearScreens -notcontains $_ })
    Assert-Equal 0 $missingWear.Count "zero missing watch screens ($($missingWear -join ','))"
    Assert-Equal 0 $extraWear.Count "zero extra watch screens ($($extraWear -join ','))"

    $expectedWearExcl = @($wearSweep.excluded | ForEach-Object { $_.screen })
    $actualWearExcl = @($matrix.modules.watch.excluded | ForEach-Object { $_.id })
    Assert-Equal ($expectedWearExcl.Count) ($actualWearExcl.Count) 'watch excluded count matches wear-prerelease-screens.json'
    $missingWearExcl = @($expectedWearExcl | Where-Object { $actualWearExcl -notcontains $_ })
    Assert-Equal 0 $missingWearExcl.Count "zero missing watch excluded ($($missingWearExcl -join ','))"

    # 4. Touch-locked permanent variants
    $phoneWl = $matrix.modules.phone.screens | Where-Object { $_.id -eq 'water-flashlight' } | Select-Object -First 1
    Assert-Equal 'touch_locked' $phoneWl.surfaceClass 'phone water-flashlight is surfaceClass touch_locked'
    Assert-Equal 'permanent_variant' $phoneWl.variants[0].kind 'phone water-flashlight declares permanent_variant'
    Assert-True ($phoneWl.variants[0].citation -match 'INPUT-PARITY 0\.7 K/L, 0\.9 P') 'phone water-flashlight cites INPUT-PARITY 0.7 K/L, 0.9 P'

    $watchWl = $matrix.modules.watch.screens | Where-Object { $_.id -eq 'apps-water-flashlight' } | Select-Object -First 1
    Assert-Equal 'touch_locked' $watchWl.surfaceClass 'watch apps-water-flashlight is surfaceClass touch_locked'
    Assert-Equal 'permanent_variant' $watchWl.variants[0].kind 'watch apps-water-flashlight declares permanent_variant'

    $touristVar = $matrix.modules.watch.additionalVariants | Where-Object { $_.id -eq 'TouristLockOverlay' } | Select-Object -First 1
    Assert-Equal 'permanent_variant' $touristVar.kind 'TouristLockOverlay declares permanent_variant'
    Assert-True ($touristVar.citation -match 'INPUT-PARITY 0\.7 K/L, 0\.9 P') 'TouristLockOverlay cites INPUT-PARITY 0.7 K/L, 0.9 P'

    # 5. Precondition refusals (exit 2)
    $rMissMatrix = Invoke-Runner @('-MatrixPath', (Join-Path $tmpRoot 'missing.json'), '-DryRun')
    Assert-Equal 2 $rMissMatrix.Exit 'missing matrix exits 2'
    Assert-True ($rMissMatrix.Text -match 'COULD NOT VERIFY') 'missing matrix emits COULD NOT VERIFY'

    $rBadScreen = Invoke-Runner @('-Module', 'phone', '-Screens', 'no-such-screen', '-DryRun')
    Assert-Equal 2 $rBadScreen.Exit 'unknown screen filter exits 2'
    Assert-True ($rBadScreen.Text -match 'COULD NOT VERIFY') 'unknown screen filter emits COULD NOT VERIFY'

    $rBadDevice = Invoke-Runner @('-Module', 'watch', '-Devices', 'gamepad', '-DryRun')
    Assert-Equal 2 $rBadDevice.Exit 'unknown device filter for watch exits 2'

    $rMissAdb = Invoke-Runner @('-Module', 'phone', '-AdbWrapper', (Join-Path $tmpRoot 'missing-adb.ps1'))
    Assert-Equal 2 $rMissAdb.Exit 'missing adb wrapper exits 2'

    # 6. DryRun for phone and watch
    $dryPhoneDir = Join-Path $tmpRoot 'dry-phone'
    $rDryPhone = Invoke-Runner @('-Module', 'phone', '-OutDir', $dryPhoneDir, '-DryRun')
    Assert-Equal 0 $rDryPhone.Exit 'phone DryRun exits 0'
    Assert-True ($rDryPhone.Text -match 'PASS ') 'phone DryRun prints PASS'
    Assert-True (Test-FmsFileDoPath -LiteralPath (Join-Path $dryPhoneDir 'checklist.json')) 'phone DryRun writes checklist.json'
    Assert-True (Test-FmsFileDoPath -LiteralPath (Join-Path $dryPhoneDir 'report.md')) 'phone DryRun writes report.md'
    $dryPhoneJson = Get-FmsFileDoContent -LiteralPath (Join-Path $dryPhoneDir 'checklist.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    Assert-Equal ($expectedPhoneScreens.Count * 5) $dryPhoneJson.counts.entries 'phone DryRun covers all screens x 5 devices'

    $dryWatchDir = Join-Path $tmpRoot 'dry-watch'
    $rDryWatch = Invoke-Runner @('-Module', 'watch', '-OutDir', $dryWatchDir, '-DryRun')
    Assert-Equal 0 $rDryWatch.Exit 'watch DryRun exits 0'
    $dryWatchJson = Get-FmsFileDoContent -LiteralPath (Join-Path $dryWatchDir 'checklist.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    Assert-Equal ($expectedWearScreens.Count * 2) $dryWatchJson.counts.entries 'watch DryRun covers all screens x 2 devices'

    # 7-9. Fake ADB wrapper for live-mode tests
    $fakeAdb = Join-Path $tmpRoot 'fake-adb.ps1'
    $fakePng = Join-Path $tmpRoot 'frame.png'
    (Write-FmsFileDoBytes ($fakePng) ([byte[]]@(137, 80, 78, 71, 13, 10, 26, 10)))
    $fakeLog = Join-Path $tmpRoot 'fake-adb.log'
    $fakeAdbCode = @'
param(
    [Parameter(Position = 0)][string]$Verb,
    [string]$DeviceId = '',
    [string]$Package = '',
    [string]$OutDir = '',
    [string]$Kind = '',
    [string]$Key = '',
    [string]$Cmd = '',
    [int]$X = 0,
    [int]$Y = 0,
    [switch]$Ids,
    [switch]$Json
)
$logPath = $env:FMS_FAKE_ADB_LOG
$mode = $env:FMS_FAKE_ADB_MODE
if ($logPath) { Add-Content -LiteralPath $logPath -Value "$Verb|$Kind|$Key|$Cmd" -Encoding UTF8 }
switch ($Verb) {
    'devices' {
        @{ ok = $true; exitCode = 0; verb = 'devices'; data = @(@{ id = 'emulator-5554'; state = 'ok' }) } | ConvertTo-Json -Compress -Depth 4
        exit 0
    }
    'state-begin' { '{"ok":true,"exitCode":0,"verb":"state-begin","data":{}}'; exit 0 }
    'state-check' { '{"ok":true,"exitCode":0,"verb":"state-check","data":{"restored":[]}}'; exit 0 }
    'hid-attach'  { "{`"ok`":true,`"exitCode`":0,`"verb`":`"hid-attach`",`"data`":{`"kind`":`"$Kind`"}}"; exit 0 }
    'hid-detach'  { "{`"ok`":true,`"exitCode`":0,`"verb`":`"hid-detach`",`"data`":{`"detached`":[`"$Kind`"]}}"; exit 0 }
    'hid-press'   { '{"ok":true,"exitCode":0,"verb":"hid-press","data":{}}'; exit 0 }
    'key'         { '{"ok":true,"exitCode":0,"verb":"key","data":{}}'; exit 0 }
    'tap'         { '{"ok":true,"exitCode":0,"verb":"tap","data":{}}'; exit 0 }
    'shell'       { '{"ok":true,"exitCode":0,"verb":"shell","data":{"out":"ok"}}'; exit 0 }
    'current'     { '{"ok":true,"exitCode":0,"verb":"current","data":{"activity":"WaterFlashlightActivity"}}'; exit 0 }
    'shot' {
        $f = $env:FMS_FAKE_ADB_PNG
        @{ ok = $true; exitCode = 0; verb = 'shot'; data = @{ file = $f } } | ConvertTo-Json -Compress
        exit 0
    }
    'uidump' {
        if ($mode -eq 'fail-uidump') {
            '{"ok":false,"exitCode":1,"verb":"uidump","data":null}'
            exit 1
        }
        $focusedVal = ($mode -ne 'no-focus')
        @{
            ok = $true; exitCode = 0; verb = 'uidump'
            data = @{ nodes = @(@{ resIdShort = 'btnPrimary'; text = 'OK'; focused = $focusedVal }) }
        } | ConvertTo-Json -Compress -Depth 5
        exit 0
    }
    default { '{"ok":true,"exitCode":0,"data":{}}'; exit 0 }
}
'@
    (Write-FmsFileDoText ($fakeAdb) ($fakeAdbCode) ([System.Text.UTF8Encoding]::new($false)))

    $env:FMS_FAKE_ADB_LOG = $fakeLog
    $env:FMS_FAKE_ADB_PNG = $fakePng
    $env:FMS_FAKE_ADB_MODE = 'pass'

    # 7. Live phone pass over representative subset (main, browse, water-flashlight)
    $livePhoneDir = Join-Path $tmpRoot 'live-phone'
    $rLivePhone = Invoke-Runner @('-Module', 'phone', '-Screens', 'main,browse,water-flashlight', '-AdbWrapper', $fakeAdb, '-OutDir', $livePhoneDir)
    Assert-Equal 0 $rLivePhone.Exit 'live fake-ADB phone pass exits 0'
    $logLines = @(Get-FmsFileDoContent -LiteralPath $fakeLog -Encoding UTF8)
    Assert-True (($logLines -contains 'state-begin|||') -and ($logLines -contains 'state-check|||')) 'live phone calls state-begin and state-check'
    Assert-True ($logLines -contains 'hid-attach|mouse||') 'live phone attaches virtual mouse'
    Assert-True ($logLines -contains 'hid-detach|mouse||') 'live phone detaches virtual mouse'
    $livePhoneJson = Get-FmsFileDoContent -LiteralPath (Join-Path $livePhoneDir 'checklist.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $wlEntry = $livePhoneJson.entries | Where-Object { $_.screenId -eq 'water-flashlight' } | Select-Object -First 1
    Assert-Equal 'PERMANENT_VARIANT' $wlEntry.status 'water-flashlight records PERMANENT_VARIANT on live pass'

    # 8. Live watch pass
    Remove-FmsFileDoItem -Path $fakeLog -Permanent -IgnoreErrors
    $liveWatchDir = Join-Path $tmpRoot 'live-watch'
    $rLiveWatch = Invoke-Runner @('-Module', 'watch', '-Screens', 'home,apps-water-flashlight', '-AdbWrapper', $fakeAdb, '-OutDir', $liveWatchDir)
    Assert-Equal 0 $rLiveWatch.Exit 'live fake-ADB watch pass exits 0'
    $watchLog = @(Get-FmsFileDoContent -LiteralPath $fakeLog -Encoding UTF8)
    Assert-True ($watchLog -contains 'shell|||input rotary_encoder scroll 1') 'live watch exercises rotary_encoder scroll'

    # 9. Failure with guaranteed finally cleanup (no focus under keyboard)
    Remove-FmsFileDoItem -Path $fakeLog -Permanent -IgnoreErrors
    $env:FMS_FAKE_ADB_MODE = 'no-focus'
    $failDir = Join-Path $tmpRoot 'fail-nofocus'
    $rFail = Invoke-Runner @('-Module', 'phone', '-Screens', 'main', '-Devices', 'keyboard', '-AdbWrapper', $fakeAdb, '-OutDir', $failDir)
    Assert-Equal 1 $rFail.Exit 'missing focus under keyboard exits 1'
    Assert-True ($rFail.Text -match 'FAIL ') 'missing focus prints FAIL'
    $failLog = @(Get-FmsFileDoContent -LiteralPath $fakeLog -Encoding UTF8)
    Assert-True ($failLog -contains 'hid-detach|keyboard||') 'finally detaches virtual keyboard even on failure'
    Assert-True ($failLog -contains 'state-check|||') 'finally runs state-check even on failure'

    # 10. State-dependent screen tolerance vs -StrictStateDependent
    $env:FMS_FAKE_ADB_MODE = 'fail-uidump'
    $sdRelaxDir = Join-Path $tmpRoot 'sd-relax'
    $rSdRelax = Invoke-Runner @('-Module', 'phone', '-Screens', 'streams', '-Devices', 'touch', '-AdbWrapper', $fakeAdb, '-OutDir', $sdRelaxDir)
    Assert-Equal 0 $rSdRelax.Exit 'unreachable state-dependent screen without strict flag exits 0'
    $sdRelaxJson = Get-FmsFileDoContent -LiteralPath (Join-Path $sdRelaxDir 'checklist.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    Assert-Equal 'STATE_DEPENDENT' (@($sdRelaxJson.entries)[0].status) 'unreachable state-dependent screen records STATE_DEPENDENT'

    $sdStrictDir = Join-Path $tmpRoot 'sd-strict'
    $rSdStrict = Invoke-Runner @('-Module', 'phone', '-Screens', 'streams', '-Devices', 'touch', '-StrictStateDependent', '-AdbWrapper', $fakeAdb, '-OutDir', $sdStrictDir)
    Assert-Equal 1 $rSdStrict.Exit 'unreachable state-dependent screen with -StrictStateDependent exits 1'
}
finally {
    Remove-Item -Path 'Env:FMS_FAKE_ADB_LOG', 'Env:FMS_FAKE_ADB_PNG', 'Env:FMS_FAKE_ADB_MODE' -ErrorAction SilentlyContinue
    Remove-FmsFileDoItem -Path $tmpRoot -Permanent -IgnoreErrors
}

Write-Host ''
Write-Host "input-parity-rung3.tests: $(if ($failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($passed + $failed) skipped=0)"
if ($failed -gt 0) { exit 1 }
exit 0
