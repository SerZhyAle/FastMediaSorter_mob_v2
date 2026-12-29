#requires -Version 7.0
<#
.SYNOPSIS
    Fast hermetic contract suite for FastMediaSorter Android's shared android-device adoption (FMSAND-5619).

.DESCRIPTION
    Subject: .sza-profile.json (android block), scripts/devtest/android-device.ps1, scripts/devtest/adb.ps1.

    Runs in-process over a throwaway adb stub and portfolio root with zero real devices or external
    processes beyond one targeted child check, finishing under 5 seconds:
      1. Profile contract: verifies `.sza-profile.json` `android` block resolves cleanly through the
         shipped harness `_profile.ps1` + `_android-core.ps1` (package ids, `app_v2` and `wear`
         modules, `settings`/`addResource`/`resourceEditor`/`player` screens, 5 DataStore files,
         `FastMediaSorter` log pattern, and protected serial `R5CY9070WNB`).
      2. Forwarder contract: invokes `scripts/devtest/android-device.ps1` with `devices -Json` and
         `wipe-data -Yes -Json` against a stubbed protected serial `R5CY9070WNB` (must refuse exit 5).
      3. `adb.ps1` delegation and protection: verifies `adb.ps1` delegates `-Shared` and shared-only
         verbs (`ready`) cleanly to `android-device.ps1`, refuses `hid-attach -Shared` with exit 1,
         and refuses legacy `adb.ps1 wipe-data -Yes` on `R5CY9070WNB` with exit 5 before `pm clear`.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/android-device.tests/Run-Tests.ps1

.NOTES
    Exit codes:
      0 - every case passed
      1 - at least one case failed
      2 - shipped SZA harness (`devices/android-device.ps1`) could not be resolved
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$androidDeviceFwd = Join-Path $repoRoot 'scripts\devtest\android-device.ps1'
$adbScript = Join-Path $repoRoot 'scripts\devtest\adb.ps1'

function Resolve-HarnessDir {
    $cands = @()
    if ($env:SZA_HARNESS_ROOT) { $cands += $env:SZA_HARNESS_ROOT }
    $homeDir = if ($env:USERPROFILE) { $env:USERPROFILE } elseif ($env:HOME) { $env:HOME } else { $null }
    if ($homeDir) {
        $cache = Join-Path $homeDir '.claude/plugins/cache/sza-unified-rules/sza'
        if (Test-FmsFileDoPath -LiteralPath $cache) {
            $vers = @(Get-FmsFileDoChildItem -LiteralPath $cache -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)
            $cands += @($vers | ForEach-Object { Join-Path $_.FullName 'tools/harness' })
        }
    }
    $projPaths = Join-Path $repoRoot 'scripts\utils\project-paths.ps1'
    if (Test-FmsFileDoPath -LiteralPath $projPaths) {
        $canon = & { param($p) try { . $p; Get-CanonRoot } catch { $null } } $projPaths
        if ($canon) { $cands += (Join-Path $canon 'tools/harness') }
    }
    foreach ($c in $cands) {
        if (Test-FmsFileDoPath -LiteralPath (Join-Path $c 'devices/android-device.ps1')) { return $c }
    }
    return $null
}

$harnessRoot = Resolve-HarnessDir
if (-not $harnessRoot) {
    Write-Error 'android-device.tests: cannot locate SZA harness devices/android-device.ps1' -ErrorAction Continue
    exit 2
}

$script:passed = 0
$script:failed = 0

function Assert-That {
    param([bool]$Condition, [string]$Label, [string]$Detail = '')
    if ($Condition) {
        Write-Host "PASS | $Label" -ForegroundColor Green
        $script:passed++
    } else {
        Write-Host "FAIL | $Label$(if ($Detail) { " ($Detail)" })" -ForegroundColor Red
        $script:failed++
    }
}

$scratch = Join-Path $repoRoot ("temp\scratch\android-device-tests-{0}" -f $PID)
$leaseRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("fms-anddev-test-{0}" -f $PID)
New-FmsFileDoItem -ItemType Directory -Path $scratch, $leaseRoot -Force | Out-Null

$savedEnv = @{}
foreach ($k in 'SZA_PROJECT_ROOT', 'SZA_PORTFOLIO_ROOT', 'SZA_HARNESS_ROOT', 'SZA_ANDROID_ADB', 'SZA_ANDROID_CLI', 'SZA_ANDROID_SKIP_START_SERVER', 'SZA_DEVICE_STATE_ROOT', 'ANDROID_HOME', 'ANDROID_SDK_ROOT', 'PATH', 'FMS_ADB_USE_SHARED') {
    $savedEnv[$k] = [Environment]::GetEnvironmentVariable($k)
}

try {
    $env:SZA_PROJECT_ROOT = $repoRoot
    $env:SZA_PORTFOLIO_ROOT = $leaseRoot
    $env:SZA_HARNESS_ROOT = $harnessRoot
    $env:SZA_ANDROID_CLI = 'off'
    $env:SZA_ANDROID_SKIP_START_SERVER = '1'
    $env:SZA_DEVICE_STATE_ROOT = (Join-Path $scratch 'state')

    # Case 1: Profile contract via shipped _profile.ps1 + _android-core.ps1
    $cfg = & {
        . (Join-Path $harnessRoot '_profile.ps1')
        . (Join-Path $harnessRoot 'devices/_android-core.ps1')
        Reset-SzaProfileCache
        Resolve-AndroidProjectConfig
    }
    Assert-That ($cfg.packageId -eq 'com.sza.fastmediasorter') 'profile packageId' $cfg.packageId
    Assert-That ($cfg.debugPackageId -eq 'com.sza.fastmediasorter.debug') 'profile debugPackageId' $cfg.debugPackageId
    Assert-That ($cfg.defaultModule -eq 'app_v2') 'profile defaultModule' $cfg.defaultModule
    Assert-That ($cfg.modules.Contains('app_v2') -and $cfg.modules.Contains('wear')) 'profile declares app_v2 and wear modules'
    Assert-That ($cfg.modules['app_v2'].mainActivity -eq 'com.sza.fastmediasorter.ui.main.MainActivity') 'app_v2 mainActivity'
    Assert-That ($cfg.modules['wear'].mainActivity -eq 'com.sza.fastmediasorter.wear.MainActivity') 'wear mainActivity'
    Assert-That ($cfg.modules['wear'].apkDirTemplate -eq 'wear/build/outputs/apk/{flavor}/release') 'wear apkDirTemplate'
    Assert-That ($cfg.screens.Contains('settings') -and $cfg.screens.Contains('addResource') -and $cfg.screens.Contains('resourceEditor') -and $cfg.screens.Contains('player')) 'profile declares all 4 required screens'
    Assert-That ([bool]$cfg.screens['player'].noIdle -eq $true) 'player screen has noIdle=true'
    Assert-That ([bool]$cfg.screens['addResource'].secure -eq $true -and [bool]$cfg.screens['resourceEditor'].secure -eq $true) 'addResource and resourceEditor marked secure'
    Assert-That ($cfg.dataStoreFiles.Count -eq 5 -and ($cfg.dataStoreFiles -contains 'settings.preferences_pb') -and ($cfg.dataStoreFiles -contains 'wear_tile_assignments.preferences_pb')) 'profile declares 5 settings DataStore files' ($cfg.dataStoreFiles -join ',')
    Assert-That ($cfg.logExtraPatterns -contains 'FastMediaSorter') 'profile log.extraPatterns includes FastMediaSorter'
    Assert-That ($cfg.protectedSerials -contains 'R5CY9070WNB') 'profile protectedSerials includes owner daily phone R5CY9070WNB'

    $profJson = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot '.sza-profile.json') -Raw | ConvertFrom-Json
    Assert-That ($profJson.harness.entryPoints.'devices/android-device.ps1' -eq 'scripts/devtest/android-device.ps1') 'harness.entryPoints maps devices/android-device.ps1'

    # Stub adb executable (cmd shim -> lightweight pwsh) for forwarder + adb.ps1 integration checks
    $stubDir = Join-Path $scratch 'stub'
    New-FmsFileDoItem -ItemType Directory -Path $stubDir -Force | Out-Null
    $pmClearMarker = Join-Path $scratch 'pm-clear-called.txt'
    $stubCmd = Join-Path $stubDir 'adb.cmd'
    $stubBody = @"
@echo off
setlocal enabledelayedexpansion
set "ALL=%*"
if "%~1"=="start-server" exit /b 0
if "%~1"=="devices" (
    echo List of devices attached
    echo R5CY9070WNB	device
    exit /b 0
)
echo !ALL! | findstr /C:"pm clear" >nul
if not errorlevel 1 (
    echo CALLED > "$pmClearMarker"
    echo Success
    exit /b 0
)
echo !ALL! | findstr /C:"getprop ro.serialno" >nul
if not errorlevel 1 (
    echo R5CY9070WNB
    exit /b 0
)
echo !ALL! | findstr /C:"getprop ro.build.characteristics" >nul
if not errorlevel 1 (
    echo default
    exit /b 0
)
echo !ALL! | findstr /C:"getprop ro.product.model" >nul
if not errorlevel 1 (
    echo SM-S731B
    exit /b 0
)
echo !ALL! | findstr /C:"getprop ro.build.version.release" >nul
if not errorlevel 1 (
    echo 17
    exit /b 0
)
echo !ALL! | findstr /C:"getprop ro.build.version.sdk" >nul
if not errorlevel 1 (
    echo 37
    exit /b 0
)
echo !ALL! | findstr /C:"pm list packages" >nul
if not errorlevel 1 (
    echo package:com.sza.fastmediasorter.debug
    exit /b 0
)
echo !ALL! | findstr /C:"dumpsys package" >nul
if not errorlevel 1 (
    echo versionName=2.61.2130.256
    echo versionCode=2612130
    exit /b 0
)
exit /b 0
"@
    Set-FmsFileDoContent -LiteralPath $stubCmd -Value $stubBody -Encoding ASCII

    $env:SZA_ANDROID_ADB = $stubCmd
    $env:ANDROID_HOME = ''
    $env:ANDROID_SDK_ROOT = ''
    $env:PATH = $stubDir + [System.IO.Path]::PathSeparator + $savedEnv['PATH']

    # Case 2: Forwarder `scripts/devtest/android-device.ps1` runs `ready -Json` and refuses protected `wipe-data -Yes`
    $readyRaw = & $androidDeviceFwd ready -Json 2>&1
    $readyExit = $LASTEXITCODE
    $readyObj = ($readyRaw -join "`n") | ConvertFrom-Json
    Assert-That ($readyExit -eq 0 -and $readyObj.ready -eq $true -and $readyObj.package -eq 'com.sza.fastmediasorter.debug') 'android-device.ps1 forwarder ready -Json succeeds' "exit=$readyExit"

    $wipeRaw = & $androidDeviceFwd wipe-data -Yes -Json 2>&1
    $wipeExit = $LASTEXITCODE
    Assert-That ($wipeExit -eq 5 -and (-not (Test-FmsFileDoPath -LiteralPath $pmClearMarker))) 'android-device.ps1 refuses wipe-data -Yes on protected R5CY9070WNB (exit 5)' "exit=$wipeExit"

    # Case 3: adb.ps1 shared delegation + shared-only verb + hid refusal + legacy protected serial refusal
    $adbReadyRaw = & $adbScript ready -Json 2>&1
    $adbReadyExit = $LASTEXITCODE
    $adbReadyObj = ($adbReadyRaw -join "`n") | ConvertFrom-Json
    Assert-That ($adbReadyExit -eq 0 -and $adbReadyObj.ready -eq $true) 'adb.ps1 ready delegates automatically to android-device.ps1' "exit=$adbReadyExit"

    $adbSharedDevRaw = & $adbScript devices -Shared -Json 2>&1
    $adbSharedDevExit = $LASTEXITCODE
    $adbSharedDevObj = ($adbSharedDevRaw -join "`n") | ConvertFrom-Json
    Assert-That ($adbSharedDevExit -eq 0 -and $adbSharedDevObj.ok -eq $true) 'adb.ps1 devices -Shared delegates cleanly' "exit=$adbSharedDevExit"

    $hidRefuseRaw = & $adbScript hid-attach -Kind keyboard -Shared -Json 2>&1
    $hidRefuseExit = $LASTEXITCODE
    Assert-That ($hidRefuseExit -eq 1) 'adb.ps1 refuses hid-attach under -Shared (exit 1)' "exit=$hidRefuseExit"

    $legacyWipeRaw = & $adbScript wipe-data -Yes -Json 2>&1
    $legacyWipeExit = $LASTEXITCODE
    Assert-That ($legacyWipeExit -eq 5 -and (-not (Test-FmsFileDoPath -LiteralPath $pmClearMarker))) 'legacy adb.ps1 refuses wipe-data -Yes on protected R5CY9070WNB (exit 5)' "exit=$legacyWipeExit"
}
finally {
    foreach ($k in $savedEnv.Keys) {
        [Environment]::SetEnvironmentVariable($k, $savedEnv[$k])
    }
    Remove-FmsFileDoItem -Path $scratch -Permanent -IgnoreErrors
    Remove-FmsFileDoItem -Path $leaseRoot -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "android-device.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
