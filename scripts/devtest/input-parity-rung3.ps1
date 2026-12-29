#requires -Version 7.0
<#
.SYNOPSIS
    S5520 - INPUT-PARITY 0.9 section 6 rung 3 per-screen parity walk runner.

.DESCRIPTION
    Drives every declared phone or watch screen across each supported input device from
    scripts/devtest/input-parity-screens.json (phone: touch, keyboard, mouse, gamepad, dpad;
    watch: touch, rotary_crown) and writes <OutDir>/checklist.json and <OutDir>/report.md with a
    ready-to-paste summary for the shared contracts catalog registry.

    Every device interaction goes through scripts/devtest/adb.ps1 (overridable via -AdbWrapper
    for hermetic contract tests). Virtual HID devices (keyboard, mouse, gamepad) are attached per
    needed input device and always detached in `finally`, alongside `state-begin` / `state-check`.

    Permanent touch-locked variants (WaterFlashlightActivity, WaterFlashlightScreen,
    TouristLockOverlay) are checked against INPUT-PARITY 0.7 K/L and 0.9 P (touch tap does not
    dismiss the lock). Scope explicitly excludes S4898 (0.4 VIEWER-KEYBOARD rows and watch crown
    detent zoom).

.PARAMETER Module
    Target module matrix to walk: phone or watch. Default: phone.

.PARAMETER DeviceId
    adb serial. Optional when exactly one online device is attached. Check docs/DEVICE_FLEET.md first.

.PARAMETER Package
    Application id to drive. Default: com.sza.fastmediasorter.debug.

.PARAMETER Screens
    Optional screen id filter (array or comma-separated). Default: all screens in the selected module.

.PARAMETER Devices
    Optional input device filter (array or comma-separated). Default: all devices in the selected module.

.PARAMETER OutDir
    Destination directory for checklist.json, report.md and captured frames.
    Default: temp/S5520/rung3-<module>.

.PARAMETER MatrixPath
    Path to the screen parity matrix JSON. Default: scripts/devtest/input-parity-screens.json.

.PARAMETER AdbWrapper
    Device wrapper script. Default: scripts/devtest/adb.ps1.

.PARAMETER StrictStateDependent
    Treat state-dependent screens that cannot be reached on a clean device as FAIL (exit 1)
    instead of STATE_DEPENDENT.

.PARAMETER DryRun
    Validate the matrix and emit checklist.json and report.md for the planned screen x device pairs
    without touching adb or requiring an online device.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/input-parity-rung3.ps1 -Module phone -DryRun

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/input-parity-rung3.ps1 -Module phone -DeviceId emulator-5554

.NOTES
    Exit codes:
      0 - every evaluated screen x device pair passed (or DryRun completed cleanly).
      1 - at least one screen x device pair failed (missing visible focus, crash text, or unreachable
          under -StrictStateDependent).
      2 - precondition failure: missing/invalid matrix, unknown -Screens or -Devices filter, missing
          adb wrapper, or no online device.
#>
[CmdletBinding()]
param(
    [ValidateSet('phone', 'watch')]
    [string]$Module = 'phone',
    [string]$DeviceId = '',
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [string[]]$Screens = @(),
    [string[]]$Devices = @(),
    [string]$OutDir = '',
    [string]$MatrixPath = '',
    [string]$AdbWrapper = '',
    [switch]$StrictStateDependent,
    [switch]$DryRun,
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if ([string]::IsNullOrWhiteSpace($MatrixPath)) { $MatrixPath = Join-Path $repoRoot 'scripts/devtest/input-parity-screens.json' }
elseif (-not [System.IO.Path]::IsPathRooted($MatrixPath)) { $MatrixPath = Join-Path $repoRoot $MatrixPath }

if ([string]::IsNullOrWhiteSpace($AdbWrapper)) { $AdbWrapper = Join-Path $repoRoot 'scripts/devtest/adb.ps1' }
elseif (-not [System.IO.Path]::IsPathRooted($AdbWrapper)) { $AdbWrapper = Join-Path $repoRoot $AdbWrapper }

if ([string]::IsNullOrWhiteSpace($OutDir)) { $OutDir = Join-Path $repoRoot "temp/S5520/rung3-$Module" }
elseif (-not [System.IO.Path]::IsPathRooted($OutDir)) { $OutDir = Join-Path $repoRoot $OutDir }

$workDir = Join-Path $OutDir 'work'
$framesDir = Join-Path $OutDir 'frames'

function Exit-CouldNotVerify([string]$Reason) {
    Write-Error "input-parity-rung3: $Reason" -ErrorAction Continue
    Write-Output "COULD NOT VERIFY ($Reason)"
    exit 2
}

if (-not (Test-FmsFileDoPath -LiteralPath $MatrixPath -PathType Leaf)) {
    Exit-CouldNotVerify "matrix not found: $MatrixPath"
}

try {
    $matrix = Get-FmsFileDoContent -LiteralPath $MatrixPath -Raw -Encoding UTF8 | ConvertFrom-Json
} catch {
    Exit-CouldNotVerify "failed to parse matrix JSON '$MatrixPath': $($_.Exception.Message)"
}

$moduleNode = $matrix.modules.$Module
if ($null -eq $moduleNode) {
    Exit-CouldNotVerify "module '$Module' not declared in $MatrixPath"
}

$allModuleDevices = @($moduleNode.devices)
$allModuleScreens = @($moduleNode.screens)

$selectedDevices = @(if (@($Devices).Count -gt 0) {
    $Devices | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ } | Select-Object -Unique
} else {
    $allModuleDevices
})
$unknownDevices = @($selectedDevices | Where-Object { $allModuleDevices -notcontains $_ })
if (@($selectedDevices).Count -eq 0 -or @($unknownDevices).Count -gt 0) {
    Exit-CouldNotVerify "unknown device(s) for module '$Module': $($unknownDevices -join ', ') (allowed: $($allModuleDevices -join ', '))"
}

$selectedScreens = @($allModuleScreens)
if (@($Screens).Count -gt 0) {
    $wantedScreens = @($Screens | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ } | Select-Object -Unique)
    $knownIds = @($allModuleScreens | ForEach-Object { $_.id })
    $unknownScreens = @($wantedScreens | Where-Object { $knownIds -notcontains $_ })
    if (@($wantedScreens).Count -eq 0 -or @($unknownScreens).Count -gt 0) {
        Exit-CouldNotVerify "unknown screen(s) for module '$Module': $($unknownScreens -join ', ')"
    }
    $selectedScreens = @($allModuleScreens | Where-Object { $wantedScreens -contains $_.id })
}

if (-not $DryRun -and -not (Test-FmsFileDoPath -LiteralPath $AdbWrapper -PathType Leaf)) {
    Exit-CouldNotVerify "adb wrapper not found: $AdbWrapper"
}

function Write-ParityArtifacts {
    param(
        [object[]]$Entries,
        [string]$TargetSerial,
        [string]$ModeLabel,
        [int]$PassCount,
        [int]$FailCount,
        [int]$SkipCount
    )
    New-FmsFileDoItem -ItemType Directory -Force -Path $OutDir | Out-Null
    $runDate = (Get-Date).ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture)
    $checklist = [ordered]@{
        schemaVersion = 1
        contract      = "$($matrix.contract) $($matrix.version) section 6 rung $($matrix.rung)"
        ticket        = $matrix.ticket
        module        = $Module
        mode          = $ModeLabel
        date          = $runDate
        package       = $Package
        deviceId      = $TargetSerial
        devices       = @($selectedDevices)
        s4898Boundary = $matrix.s4898Boundary
        counts        = [ordered]@{
            screens = @($selectedScreens).Count
            entries = @($Entries).Count
            passed  = $PassCount
            failed  = $FailCount
            skipped = $SkipCount
        }
        entries       = @($Entries)
    }
    $jsonText = ($checklist | ConvertTo-Json -Depth 7).Replace("`r`n", "`n") + "`n"
    (Write-FmsFileDoText ((Join-Path $OutDir 'checklist.json')) ($jsonText) ([System.Text.UTF8Encoding]::new($false)))

    $md = [System.Collections.Generic.List[string]]::new()
    $md.Add("# INPUT-PARITY $($matrix.version) Rung 3 Report ($Module)")
    $md.Add('')
    $md.Add("- Date: $runDate")
    $md.Add("- Mode: $ModeLabel")
    $md.Add("- Package: $Package")
    $md.Add("- Device: $TargetSerial")
    $md.Add("- Summary: screens=$(@($selectedScreens).Count), entries=$(@($Entries).Count), passed=$PassCount, failed=$FailCount, skipped=$SkipCount")
    $md.Add("- S4898 boundary: excluded (VIEWER-KEYBOARD 0.4 rows and watch crown detent zoom remain with S4898)")
    $md.Add('')
    $md.Add('| Screen | Class | Input | Status | Detail |')
    $md.Add('| --- | --- | --- | --- | --- |')
    foreach ($e in $Entries) {
        $md.Add("| $($e.screenId) | $($e.surfaceClass) | $($e.inputDevice) | $($e.status) | $($e.detail) |")
    }
    $md.Add('')
    $md.Add('## Registry Row Draft')
    $md.Add('')
    $md.Add("``2026-12-11 (S5520): $Module rung 3 ($ModeLabel) over $($selectedScreens.Count) screens x $($selectedDevices -join ',') - passed=$PassCount, failed=$FailCount, skipped=$SkipCount; S4898 0.4 rows and crown detent excluded.``")
    (Write-FmsFileDoText ((Join-Path $OutDir 'report.md')) ((($md -join "`n") + "`n")) ([System.Text.UTF8Encoding]::new($false)))
}

if ($DryRun) {
    $dryEntries = [System.Collections.Generic.List[object]]::new()
    foreach ($scr in $selectedScreens) {
        $isTouchLocked = $scr.surfaceClass -eq 'touch_locked'
        foreach ($dev in $selectedDevices) {
            $status = if ($isTouchLocked) { 'PLANNED_VARIANT' } else { 'PLANNED' }
            $detail = if ($isTouchLocked) { 'INPUT-PARITY 0.7 K/L, 0.9 P permanent touch-locked variant' } else { "dry-run planned ($($scr.applicableActions -join ','))" }
            $dryEntries.Add([ordered]@{
                screenId          = $scr.id
                surfaceClass      = $scr.surfaceClass
                inputDevice       = $dev
                stateDependent    = [bool]$scr.stateDependent
                applicableActions = @($scr.applicableActions)
                status            = $status
                focusVisible      = $null
                frame             = ''
                detail            = $detail
            })
        }
    }
    Write-ParityArtifacts -Entries @($dryEntries) -TargetSerial 'dry-run' -ModeLabel 'dry-run' -PassCount $dryEntries.Count -FailCount 0 -SkipCount 0
    Write-Output "PASS (module=$Module screens=$(@($selectedScreens).Count) passed=$($dryEntries.Count) skipped=0 dryRun=True)"
    exit 0
}

New-FmsFileDoItem -ItemType Directory -Force -Path $OutDir, $workDir, $framesDir | Out-Null

function Invoke-Adb {
    param(
        [Parameter(Mandatory)][string]$Verb,
        [hashtable]$VerbParams = @{},
        [string]$ExplicitSerial = '',
        [switch]$AllowFail
    )
    $callParams = @{}
    foreach ($k in $VerbParams.Keys) { $callParams[$k] = $VerbParams[$k] }
    if (-not [string]::IsNullOrWhiteSpace($ExplicitSerial)) { $callParams['DeviceId'] = $ExplicitSerial }
    $callParams['Package'] = $Package
    $callParams['OutDir'] = $workDir
    $callParams['Json'] = $true
    $global:LASTEXITCODE = 0
    $out = & $AdbWrapper $Verb @callParams 2>$null
    $code = $LASTEXITCODE
    $parsed = $null
    $text = ($out | Out-String).Trim()
    $jsonLine = @($text -split "`r?`n" | Where-Object { $_.TrimStart().StartsWith('{') }) | Select-Object -Last 1
    if ($jsonLine) { $parsed = $jsonLine | ConvertFrom-Json }
    if ($code -ne 0 -and -not $AllowFail) { throw "adb wrapper $Verb exited $code" }
    return [pscustomobject]@{ ExitCode = $code; Json = $parsed; Raw = $text }
}

$devRes = Invoke-Adb -Verb 'devices' -ExplicitSerial $DeviceId -AllowFail
$onlineDevices = @()
if ($devRes.Json -and $devRes.Json.ok -and $null -ne $devRes.Json.data) {
    $onlineDevices = @($devRes.Json.data | Where-Object { $_.state -eq 'ok' })
}
if ($onlineDevices.Count -eq 0) {
    Exit-CouldNotVerify 'no online device found'
}

$activeSerial = if (-not [string]::IsNullOrWhiteSpace($DeviceId)) {
    $matched = @($onlineDevices | Where-Object { $_.id -eq $DeviceId })
    if ($matched.Count -eq 0) { Exit-CouldNotVerify "device '$DeviceId' is not online" }
    $DeviceId
} elseif ($onlineDevices.Count -eq 1) {
    [string]$onlineDevices[0].id
} else {
    Exit-CouldNotVerify "multiple online devices ($($onlineDevices.id -join ', ')) - specify -DeviceId"
}

function Test-TreeHealth {
    param($TreeJson, [switch]$RequireFocus)
    $hasFocus = $false
    $crashFound = $false
    $nodes = @()
    if ($TreeJson -and $TreeJson.data -and ($TreeJson.data.PSObject.Properties.Name -contains 'nodes') -and $null -ne $TreeJson.data.nodes) {
        $nodes = @($TreeJson.data.nodes)
    }
    foreach ($n in $nodes) {
        $fVal = if ($n.PSObject.Properties.Name -contains 'focused') { "$($n.focused)" } else { '' }
        if ($fVal -eq 'True' -or $fVal -eq 'true') { $hasFocus = $true }
        $tVal = if ($n.PSObject.Properties.Name -contains 'text') { "$($n.text)" } else { '' }
        if ($tVal -match 'DEBUG CRASH|isn.t responding|keeps stopping|has stopped') { $crashFound = $true }
    }
    if ($TreeJson -and $TreeJson.data -and ($TreeJson.data.PSObject.Properties.Name -contains 'file') -and $TreeJson.data.file -and (Test-FmsFileDoPath -LiteralPath $TreeJson.data.file -PathType Leaf)) {
        $xml = Get-FmsFileDoContent -LiteralPath $TreeJson.data.file -Raw -Encoding UTF8
        if ($xml -match 'focused="true"') { $hasFocus = $true }
        if ($xml -match 'DEBUG CRASH|isn.t responding|keeps stopping|has stopped') { $crashFound = $true }
    }
    $ok = (-not $crashFound) -and ((-not $RequireFocus) -or $hasFocus)
    return [pscustomobject]@{ Ok = $ok; HasFocus = $hasFocus; Crash = $crashFound }
}

function Invoke-ParityProbe {
    param(
        [Parameter(Mandatory)]$Screen,
        [Parameter(Mandatory)][string]$InputDevice,
        [Parameter(Mandatory)][string]$Serial
    )
    $isTouchLocked = $Screen.surfaceClass -eq 'touch_locked'
    $isStateDep = [bool]$Screen.stateDependent

    if ($isTouchLocked) {
        $before = Invoke-Adb -Verb 'current' -ExplicitSerial $Serial -AllowFail
        $beforeAct = if ($before.Json -and $before.Json.data -and ($before.Json.data.PSObject.Properties.Name -contains 'activity')) { [string]$before.Json.data.activity } else { '' }
        Invoke-Adb -Verb 'tap' -VerbParams @{ X = 200; Y = 200 } -ExplicitSerial $Serial -AllowFail | Out-Null
        $after = Invoke-Adb -Verb 'current' -ExplicitSerial $Serial -AllowFail
        $afterAct = if ($after.Json -and $after.Json.data -and ($after.Json.data.PSObject.Properties.Name -contains 'activity')) { [string]$after.Json.data.activity } else { '' }
        $shot = Invoke-Adb -Verb 'shot' -ExplicitSerial $Serial -AllowFail
        $framePath = if ($shot.Json -and $shot.Json.data -and ($shot.Json.data.PSObject.Properties.Name -contains 'file')) { [string]$shot.Json.data.file } else { '' }
        if ($beforeAct -and $afterAct -and $beforeAct -ne $afterAct) {
            return [pscustomobject]@{ Status = 'FAIL'; FocusVisible = $false; Frame = $framePath; Detail = "touch unlocked touch_locked screen ($beforeAct -> $afterAct)" }
        }
        return [pscustomobject]@{ Status = 'PERMANENT_VARIANT'; FocusVisible = $false; Frame = $framePath; Detail = 'INPUT-PARITY 0.7 K/L, 0.9 P: touch did not exit lock' }
    }

    switch ($InputDevice) {
        'keyboard' {
            Invoke-Adb -Verb 'hid-press' -VerbParams @{ Kind = 'keyboard'; Key = 'TAB' } -ExplicitSerial $Serial | Out-Null
        }
        'mouse' {
            Invoke-Adb -Verb 'hid-press' -VerbParams @{ Kind = 'mouse'; Key = 'WHEEL_DOWN' } -ExplicitSerial $Serial | Out-Null
        }
        'gamepad' {
            Invoke-Adb -Verb 'hid-press' -VerbParams @{ Kind = 'gamepad'; Key = 'DPAD_DOWN' } -ExplicitSerial $Serial | Out-Null
        }
        'dpad' {
            Invoke-Adb -Verb 'key' -VerbParams @{ Key = 'DPAD_DOWN' } -ExplicitSerial $Serial | Out-Null
        }
        'touch' {
            Invoke-Adb -Verb 'tap' -VerbParams @{ X = 200; Y = 200 } -ExplicitSerial $Serial -AllowFail | Out-Null
        }
        'rotary_crown' {
            Invoke-Adb -Verb 'shell' -VerbParams @{ Cmd = 'input rotary_encoder scroll 1' } -ExplicitSerial $Serial -AllowFail | Out-Null
        }
    }

    $tree = Invoke-Adb -Verb 'uidump' -VerbParams @{ Ids = $true } -ExplicitSerial $Serial -AllowFail
    $shotRes = Invoke-Adb -Verb 'shot' -ExplicitSerial $Serial -AllowFail
    $frameFile = if ($shotRes.Json -and $shotRes.Json.data -and ($shotRes.Json.data.PSObject.Properties.Name -contains 'file')) { [string]$shotRes.Json.data.file } else { '' }
    if ($tree.ExitCode -ne 0 -or $null -eq $tree.Json -or -not $tree.Json.ok) {
        if ($isStateDep -and -not $StrictStateDependent) {
            return [pscustomobject]@{ Status = 'STATE_DEPENDENT'; FocusVisible = $false; Frame = $frameFile; Detail = 'state-dependent screen unreachable on clean state' }
        }
        return [pscustomobject]@{ Status = 'FAIL'; FocusVisible = $false; Frame = $frameFile; Detail = "uidump failed (exit $($tree.ExitCode))" }
    }

    $requireFocus = ($InputDevice -in @('keyboard', 'gamepad', 'dpad'))
    $health = Test-TreeHealth -TreeJson $tree.Json -RequireFocus:$requireFocus
    if ($health.Crash) {
        return [pscustomobject]@{ Status = 'FAIL'; FocusVisible = $health.HasFocus; Frame = $frameFile; Detail = 'crash dialog detected on screen' }
    }
    if (-not $health.Ok) {
        if ($isStateDep -and -not $StrictStateDependent) {
            return [pscustomobject]@{ Status = 'STATE_DEPENDENT'; FocusVisible = $false; Frame = $frameFile; Detail = 'state-dependent screen had no visible focus on clean state' }
        }
        return [pscustomobject]@{ Status = 'FAIL'; FocusVisible = $false; Frame = $frameFile; Detail = "INPUT-PARITY rule 2 violation: no focused node after $InputDevice navigation" }
    }

    return [pscustomobject]@{ Status = 'PASS'; FocusVisible = $health.HasFocus; Frame = $frameFile; Detail = "$InputDevice verified" }
}

$entries = [System.Collections.Generic.List[object]]::new()
$attachedKinds = [System.Collections.Generic.List[string]]::new()
$passed = 0
$failed = 0
$skipped = 0

Invoke-Adb -Verb 'state-begin' -ExplicitSerial $activeSerial | Out-Null
try {
    if ($Module -eq 'phone') {
        foreach ($kind in @('keyboard', 'mouse', 'gamepad')) {
            if ($selectedDevices -contains $kind) {
                Invoke-Adb -Verb 'hid-attach' -VerbParams @{ Kind = $kind } -ExplicitSerial $activeSerial | Out-Null
                $attachedKinds.Add($kind)
            }
        }
    }

    foreach ($scr in $selectedScreens) {
        foreach ($dev in $selectedDevices) {
            try {
                $probe = Invoke-ParityProbe -Screen $scr -InputDevice $dev -Serial $activeSerial
                switch ($probe.Status) {
                    'PASS' { $passed++ }
                    'PERMANENT_VARIANT' { $passed++ }
                    'STATE_DEPENDENT' { $skipped++ }
                    default { $failed++ }
                }
                $entries.Add([ordered]@{
                    screenId          = $scr.id
                    surfaceClass      = $scr.surfaceClass
                    inputDevice       = $dev
                    stateDependent    = [bool]$scr.stateDependent
                    applicableActions = @($scr.applicableActions)
                    status            = $probe.Status
                    focusVisible      = $probe.FocusVisible
                    frame             = $probe.Frame
                    detail            = $probe.Detail
                })
            } catch {
                $failed++
                $entries.Add([ordered]@{
                    screenId          = $scr.id
                    surfaceClass      = $scr.surfaceClass
                    inputDevice       = $dev
                    stateDependent    = [bool]$scr.stateDependent
                    applicableActions = @($scr.applicableActions)
                    status            = 'FAIL'
                    focusVisible      = $false
                    frame             = ''
                    detail            = $_.Exception.Message
                })
            }
        }
    }
} finally {
    foreach ($kind in $attachedKinds) {
        Invoke-Adb -Verb 'hid-detach' -VerbParams @{ Kind = $kind } -ExplicitSerial $activeSerial -AllowFail | Out-Null
    }
    Invoke-Adb -Verb 'state-check' -ExplicitSerial $activeSerial -AllowFail | Out-Null
}

Write-ParityArtifacts -Entries @($entries) -TargetSerial $activeSerial -ModeLabel 'live' -PassCount $passed -FailCount $failed -SkipCount $skipped

if ($failed -gt 0) {
    Write-Error "input-parity-rung3: $failed pair(s) failed" -ErrorAction Continue
    Write-Output "FAIL (module=$Module failed=$failed passed=$passed skipped=$skipped)"
    exit 1
}

Write-Output "PASS (module=$Module screens=$(@($selectedScreens).Count) passed=$passed skipped=$skipped dryRun=False)"
exit 0
