#requires -Version 7.0
<#
.SYNOPSIS
    S5519 - capture EXCHANGE-MARK 0.7 section 5 rung 3 screenshots in light and dark themes.

.DESCRIPTION
    Manual / release-sweep device tool. Reads the declared place list from docs/EXCHANGE_MARK_PLACES.md
    and captures every place in both light and dark themes into <OutDir>/<place>-<theme>.png, plus
    <OutDir>/manifest.json and <OutDir>/report.md.

    Every device call goes through scripts/devtest/adb.ps1 (overridable via -AdbWrapper for hermetic
    contract tests). Device state touched (night mode, app locale, rotation lock, animation scales) is
    read once before the first capture and restored in `finally`.

    State-dependent places (server-card, server-admin, failure-panel, stream-marks-accounts) depend on a
    signed-in exchange account or an active connection failure. When absent on a clean device they are
    recorded as `state-dependent` in manifest.json instead of failing a clean-device sweep; pass
    -StrictStateDependent to fail (exit 1) unless every place was captured.

.PARAMETER DeviceId
    adb serial. Required when more than one device is attached. Check docs/DEVICE_FLEET.md first.

.PARAMETER Package
    Application id to drive. Default: com.sza.fastmediasorter.debug.

.PARAMETER Locale
    App locale for the capture run. Default: en.

.PARAMETER Themes
    Themes to capture. Default: light, dark.

.PARAMETER Places
    Optional comma-separated subset of place ids from docs/EXCHANGE_MARK_PLACES.md. Default: all places.

.PARAMETER OutDir
    Destination folder for PNGs, manifest.json and report.md. Default: temp/release-captures/exchange-mark.

.PARAMETER PlacesDoc
    Path to the EXCHANGE-MARK places inventory. Default: docs/EXCHANGE_MARK_PLACES.md.

.PARAMETER SettleSeconds
    Wait after screen navigation before reading the tree or taking a shot. Default: 2.

.PARAMETER StrictStateDependent
    Fail with exit 1 if any state-dependent place (server-card, server-admin, failure-panel) could not
    be reached on the current device state.

.PARAMETER AdbWrapper
    Device wrapper script. Default: scripts/devtest/adb.ps1.

.PARAMETER Help
    Show help documentation and usage.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/capture-exchange-mark.ps1 -DeviceId emulator-5554

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/capture-exchange-mark.ps1 -DeviceId emulator-5554 -Package com.sza.fastmediasorter -Themes light,dark

.NOTES
    Exit codes:
      0 - every required place was captured in every requested theme (and every state-dependent place
          when -StrictStateDependent is set)
      1 - at least one required place failed to capture (or a state-dependent place was unreachable
          under -StrictStateDependent)
      2 - precondition failure: missing places doc, a declared place has no capture recipe, unknown
          place in -Places, missing adb wrapper, or no online device
#>
[CmdletBinding()]
param(
    [string]$DeviceId = '',
    [string]$Package = 'com.sza.fastmediasorter.debug',
    [string]$Locale = 'en',
    [string[]]$Themes = @('light', 'dark'),
    [string]$Places = '',
    [string]$OutDir = '',
    [string]$PlacesDoc = '',
    [int]$SettleSeconds = 2,
    [switch]$StrictStateDependent,
    [string]$AdbWrapper = '',
    [switch]$Help
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if ($Help) {
    Get-Help $PSCommandPath
    exit 0
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
if ([string]::IsNullOrWhiteSpace($AdbWrapper)) { $AdbWrapper = Join-Path $repoRoot 'scripts/devtest/adb.ps1' }
if ([string]::IsNullOrWhiteSpace($PlacesDoc)) { $PlacesDoc = Join-Path $repoRoot 'docs/EXCHANGE_MARK_PLACES.md' }
if ([string]::IsNullOrWhiteSpace($OutDir)) { $OutDir = Join-Path $repoRoot 'temp/release-captures/exchange-mark' }
elseif (-not [System.IO.Path]::IsPathRooted($OutDir)) { $OutDir = Join-Path $repoRoot $OutDir }
$workDir = Join-Path $repoRoot 'temp/scratch/exchange-mark-capture'

function Write-Fail([string]$Message) {
    Write-Error "capture-exchange-mark: $Message" -ErrorAction Continue
}

function Get-DeclaredExchangePlaces([string]$DocPath) {
    $ids = [System.Collections.Generic.List[string]]::new()
    foreach ($line in @(Get-FmsFileDoContent -LiteralPath $DocPath -Encoding UTF8)) {
        if ($line -match '^\s*-\s+`([a-z0-9-]+)`\s+-') {
            $id = $Matches[1]
            if (-not $ids.Contains($id)) { $ids.Add($id) }
        }
    }
    return @($ids)
}

$recipes = @{
    'settings-rows'         = @{ Kind = 'settings-rows'; StateDependent = $false }
    'my-devices-header'     = @{ Kind = 'my-devices-header'; StateDependent = $false }
    'my-devices-dialog'     = @{ Kind = 'my-devices-dialog'; StateDependent = $false }
    'stream-marks-accounts' = @{ Kind = 'stream-marks-accounts'; StateDependent = $true }
    'server-card'           = @{ Kind = 'server-card'; StateDependent = $true }
    'server-admin'          = @{ Kind = 'server-admin'; StateDependent = $true }
    'failure-panel'         = @{ Kind = 'failure-panel'; StateDependent = $true }
    'external-control'      = @{ Kind = 'external-control'; StateDependent = $false }
    'help-my-devices'       = @{ Kind = 'help-my-devices'; StateDependent = $false }
    'help-settings-general' = @{ Kind = 'help-settings-general'; StateDependent = $false }
}

if (-not (Test-FmsFileDoPath -LiteralPath $AdbWrapper -PathType Leaf)) { Write-Fail "adb wrapper not found: $AdbWrapper"; exit 2 }
if (-not (Test-FmsFileDoPath -LiteralPath $PlacesDoc -PathType Leaf)) { Write-Fail "places doc not found: $PlacesDoc"; exit 2 }

$Themes = @($Themes | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim().ToLowerInvariant() } | Where-Object { $_ } | Select-Object -Unique)
$badThemes = @($Themes | Where-Object { $_ -notin @('light', 'dark') })
if ($Themes.Count -eq 0 -or $badThemes.Count -gt 0) {
    Write-Fail "invalid theme(s): $($badThemes -join ', ') (expected light, dark)"
    exit 2
}

$declared = @(Get-DeclaredExchangePlaces -DocPath $PlacesDoc)
if ($declared.Count -eq 0) { Write-Fail "no places parsed from $PlacesDoc"; exit 2 }
$missingRecipes = @($declared | Where-Object { -not $recipes.ContainsKey($_) })
if ($missingRecipes.Count -gt 0) {
    Write-Fail "places in $PlacesDoc lack a capture recipe: $($missingRecipes -join ', ')"
    exit 2
}

$targetPlaces = $declared
if (-not [string]::IsNullOrWhiteSpace($Places)) {
    $wanted = @($Places -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $unknown = @($wanted | Where-Object { $declared -notcontains $_ })
    if ($unknown.Count -gt 0) { Write-Fail "unknown place(s): $($unknown -join ', ')"; exit 2 }
    $targetPlaces = $wanted
}

New-FmsFileDoItem -ItemType Directory -Force -Path $OutDir, $workDir | Out-Null

function Invoke-AdbVerb {
    param([Parameter(Mandatory)][string]$Verb, [hashtable]$VerbParams = @{}, [switch]$AllowFail)
    $callParams = @{}
    foreach ($k in $VerbParams.Keys) { $callParams[$k] = $VerbParams[$k] }
    if ($DeviceId) { $callParams['DeviceId'] = $DeviceId }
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
    return $parsed
}

function Invoke-DeviceShell([string]$Command) {
    $r = Invoke-AdbVerb -Verb 'shell' -VerbParams @{ Cmd = $Command } -AllowFail
    if ($r -and $r.data -and $r.data.out) { return ([string]$r.data.out).Trim() }
    return ''
}

function Get-FrameNodes {
    $r = Invoke-AdbVerb -Verb 'uidump' -VerbParams @{ Ids = $true }
    if ($r -and $r.data -and $r.data.nodes) { return @($r.data.nodes) }
    return @()
}

function Find-IdScrolling([string]$ViewId) {
    for ($i = 0; $i -lt 25; $i++) {
        if (@(Get-FrameNodes | Where-Object { $_.resIdShort -eq $ViewId }).Count -gt 0) { return $true }
        Invoke-DeviceShell 'input swipe 540 1800 540 700 300' | Out-Null
        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Milliseconds 400 }
    }
    return $false
}

function Open-SettingsExchangeSection {
    Invoke-AdbVerb -Verb 'stop' -AllowFail | Out-Null
    Invoke-DeviceShell "am start -n $Package/com.sza.fastmediasorter.ui.settings.SettingsActivity --ei extra_initial_tab 0" | Out-Null
    if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
    if (-not (Find-IdScrolling 'headerSftpExchange')) {
        throw 'headerSftpExchange never scrolled into view on SettingsActivity tab 0'
    }
    if (@(Get-FrameNodes | Where-Object { $_.resIdShort -eq 'rowSftpExchangeEnabled' }).Count -eq 0) {
        Invoke-AdbVerb -Verb 'tap-id' -VerbParams @{ ResourceId = 'headerSftpExchange'; Exact = $true } | Out-Null
        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds 1 }
    }
}

function Open-MyDevicesScreen {
    Open-SettingsExchangeSection
    if (-not (Find-IdScrolling 'btnSftpExchangeMyDevices')) {
        throw 'btnSftpExchangeMyDevices not visible under headerSftpExchange'
    }
    Invoke-AdbVerb -Verb 'tap-id' -VerbParams @{ ResourceId = 'btnSftpExchangeMyDevices'; Exact = $true } | Out-Null
    if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
    $top = Invoke-DeviceShell 'dumpsys activity activities | grep -m1 topResumedActivity'
    if ($top -notmatch 'MyDevicesActivity') {
        throw "expected MyDevicesActivity in foreground, found: $top"
    }
}

function Save-PlaceShot([string]$Place, [string]$Theme) {
    $shot = Invoke-AdbVerb -Verb 'shot'
    $raw = if ($shot -and $shot.data -and $shot.data.file) { [string]$shot.data.file } else { '' }
    if (-not $raw -or -not (Test-FmsFileDoPath -LiteralPath $raw -PathType Leaf)) {
        throw "screenshot file not produced for $Place ($Theme)"
    }
    $dest = Join-Path $OutDir "$Place-$Theme.png"
    Copy-FmsFileDoItem -Source $raw -Destination $dest -Replace -Permanent
    $sha = (Get-FmsFileDoHash -Path $dest -Algorithm SHA256)
    return [pscustomobject]@{ File = "$Place-$Theme.png"; Sha256 = $sha }
}

$devices = Invoke-AdbVerb -Verb 'devices' -AllowFail
if (-not $devices -or -not $devices.ok -or @($devices.data | Where-Object { $_.state -eq 'ok' }).Count -eq 0) {
    Write-Fail 'no online device found'
    exit 2
}

$versionLine = Invoke-DeviceShell "dumpsys package $Package | grep -m1 versionName="
$versionName = if ($versionLine -match 'versionName=(\S+)') { $Matches[1] } else { 'unknown' }
$captureDate = (Get-Date).ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture)

$saved = @{
    Locales = (Invoke-DeviceShell "cmd locale get-app-locales $Package") -replace '^.*are \[(.*)\]\s*$', '$1'
    Night   = (Invoke-DeviceShell 'cmd uimode night') -replace '^Night mode:\s*', ''
    AutoRot = Invoke-DeviceShell 'settings get system accelerometer_rotation'
    UserRot = Invoke-DeviceShell 'settings get system user_rotation'
}
$animationKeys = @('animator_duration_scale', 'transition_animation_scale', 'window_animation_scale')
foreach ($k in $animationKeys) { $saved["Anim:$k"] = Invoke-DeviceShell "settings get global $k" }

$results = [System.Collections.Generic.List[object]]::new()
$failedCount = 0
$stateDepCount = 0
$capturedCount = 0

try {
    Invoke-DeviceShell 'settings put system accelerometer_rotation 0' | Out-Null
    Invoke-DeviceShell 'settings put system user_rotation 0' | Out-Null
    foreach ($k in $animationKeys) { Invoke-DeviceShell "settings put global $k 0" | Out-Null }
    Invoke-DeviceShell "cmd locale set-app-locales $Package --locales $Locale" | Out-Null

    foreach ($theme in $Themes) {
        Invoke-DeviceShell "cmd uimode night $(if ($theme -eq 'dark') { 'yes' } else { 'no' })" | Out-Null
        foreach ($place in $targetPlaces) {
            $recipe = $recipes[$place]
            try {
                switch ($recipe.Kind) {
                    'settings-rows' {
                        Open-SettingsExchangeSection
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                    'my-devices-header' {
                        Open-MyDevicesScreen
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                    'my-devices-dialog' {
                        Open-MyDevicesScreen
                        if (-not (Find-IdScrolling 'btnExchangeAddServer')) { throw 'btnExchangeAddServer not found' }
                        Invoke-AdbVerb -Verb 'tap-id' -VerbParams @{ ResourceId = 'btnExchangeAddServer'; Exact = $true } | Out-Null
                        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                    'stream-marks-accounts' {
                        Invoke-AdbVerb -Verb 'stop' -AllowFail | Out-Null
                        Invoke-DeviceShell "am start -n $Package/com.sza.fastmediasorter.ui.settings.SettingsActivity --ei extra_initial_tab 1 --es extra_expand_section streams" | Out-Null
                        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
                        $hasGroup = Find-IdScrolling 'groupStreamMarks'
                        if ($hasGroup) {
                            $cap = Save-PlaceShot -Place $place -Theme $theme
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                            $capturedCount++
                        } else {
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'state-dependent'; file = ''; sha256 = ''; detail = 'no signed-in exchange account or stream marks group hidden on clean device' })
                            $stateDepCount++
                        }
                    }
                    'server-card' {
                        Open-MyDevicesScreen
                        $hasCard = @(Get-FrameNodes | Where-Object { $_.resIdShort -eq 'textExchangeServerAddress' }).Count -gt 0
                        if ($hasCard) {
                            $cap = Save-PlaceShot -Place $place -Theme $theme
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                            $capturedCount++
                        } else {
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'state-dependent'; file = ''; sha256 = ''; detail = 'no exchange server card present on clean device' })
                            $stateDepCount++
                        }
                    }
                    'server-admin' {
                        Open-MyDevicesScreen
                        $hasAdmin = @(Get-FrameNodes | Where-Object { $_.resIdShort -eq 'btnExchangeServerMenu' }).Count -gt 0
                        if (-not $hasAdmin) {
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'state-dependent'; file = ''; sha256 = ''; detail = 'no signed-in exchange server entry to open admin' })
                            $stateDepCount++
                        } else {
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'state-dependent'; file = ''; sha256 = ''; detail = 'admin screen requires server admin credentials' })
                            $stateDepCount++
                        }
                    }
                    'failure-panel' {
                        Open-MyDevicesScreen
                        $hasFailure = @(Get-FrameNodes | Where-Object { $_.resIdShort -eq 'headerExchangeFailure' }).Count -gt 0
                        if ($hasFailure) {
                            $cap = Save-PlaceShot -Place $place -Theme $theme
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                            $capturedCount++
                        } else {
                            $results.Add([ordered]@{ place = $place; theme = $theme; status = 'state-dependent'; file = ''; sha256 = ''; detail = 'no active exchange connection failure on clean device' })
                            $stateDepCount++
                        }
                    }
                    'external-control' {
                        Open-SettingsExchangeSection
                        if (-not (Find-IdScrolling 'btnOpenExternalControl')) { throw 'btnOpenExternalControl not found' }
                        Invoke-AdbVerb -Verb 'tap-id' -VerbParams @{ ResourceId = 'btnOpenExternalControl'; Exact = $true } | Out-Null
                        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
                        $top = Invoke-DeviceShell 'dumpsys activity activities | grep -m1 topResumedActivity'
                        if ($top -notmatch 'ExternalControlActivity') { throw "expected ExternalControlActivity, found: $top" }
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                    'help-my-devices' {
                        Open-MyDevicesScreen
                        Invoke-DeviceShell 'input keyevent 131' | Out-Null
                        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
                        $top = Invoke-DeviceShell 'dumpsys activity activities | grep -m1 topResumedActivity'
                        if ($top -notmatch 'HelpPageActivity') { throw "expected HelpPageActivity from MyDevicesActivity, found: $top" }
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                    'help-settings-general' {
                        Open-SettingsExchangeSection
                        Invoke-DeviceShell 'input keyevent 131' | Out-Null
                        if ($SettleSeconds -gt 0) { Wait-FmsFileDoDuration -Seconds $SettleSeconds }
                        $top = Invoke-DeviceShell 'dumpsys activity activities | grep -m1 topResumedActivity'
                        if ($top -notmatch 'HelpPageActivity') { throw "expected HelpPageActivity from SettingsActivity, found: $top" }
                        $cap = Save-PlaceShot -Place $place -Theme $theme
                        $results.Add([ordered]@{ place = $place; theme = $theme; status = 'captured'; file = $cap.File; sha256 = $cap.Sha256; detail = '' })
                        $capturedCount++
                    }
                }
            } catch {
                $failedCount++
                $results.Add([ordered]@{ place = $place; theme = $theme; status = 'failed'; file = ''; sha256 = ''; detail = $_.Exception.Message })
                Write-Fail "$place [$theme]: $($_.Exception.Message)"
            }
        }
    }
} finally {
    $restoreLoc = if ($saved.Locales) { $saved.Locales } else { '""' }
    Invoke-DeviceShell "cmd locale set-app-locales $Package --locales $restoreLoc" | Out-Null
    if ($saved.Night) { Invoke-DeviceShell "cmd uimode night $($saved.Night)" | Out-Null }
    if ($saved.UserRot) { Invoke-DeviceShell "settings put system user_rotation $($saved.UserRot)" | Out-Null }
    if ($saved.AutoRot) { Invoke-DeviceShell "settings put system accelerometer_rotation $($saved.AutoRot)" | Out-Null }
    foreach ($k in $animationKeys) {
        $was = $saved["Anim:$k"]
        if ($was -and $was -ne 'null') { Invoke-DeviceShell "settings put global $k $was" | Out-Null }
        else { Invoke-DeviceShell "settings delete global $k" | Out-Null }
    }
}

$manifest = [ordered]@{
    schemaVersion = 1
    contract      = 'EXCHANGE-MARK 0.7 rung 3'
    date          = $captureDate
    package       = $Package
    versionName   = $versionName
    deviceId      = $DeviceId
    locale        = $Locale
    captured      = $capturedCount
    stateDependent = $stateDepCount
    failed        = $failedCount
    entries       = @($results)
}
$manifestText = ($manifest | ConvertTo-Json -Depth 6).Replace("`r`n", "`n") + "`n"
(Write-FmsFileDoText ((Join-Path $OutDir 'manifest.json')) ($manifestText) ([System.Text.UTF8Encoding]::new($false)))

$md = [System.Collections.Generic.List[string]]::new()
$md.Add('# EXCHANGE-MARK 0.7 rung 3 captures')
$md.Add('')
$md.Add("- Date: $captureDate")
$md.Add("- Package: $Package ($versionName)")
$md.Add("- Locale: $Locale")
$md.Add("- Summary: captured=$capturedCount, state-dependent=$stateDepCount, failed=$failedCount")
$md.Add('')
$md.Add('| Place | Theme | Status | File | Detail |')
$md.Add('| --- | --- | --- | --- | --- |')
foreach ($r in $results) {
    $md.Add("| $($r.place) | $($r.theme) | $($r.status) | $($r.file) | $($r.detail) |")
}
(Write-FmsFileDoText ((Join-Path $OutDir 'report.md')) ((($md -join "`n") + "`n")) ([System.Text.UTF8Encoding]::new($false)))

Write-Output "capture-exchange-mark: captured=$capturedCount state-dependent=$stateDepCount failed=$failedCount out=$OutDir"
if ($failedCount -gt 0 -or ($StrictStateDependent -and $stateDepCount -gt 0)) { exit 1 }
exit 0
