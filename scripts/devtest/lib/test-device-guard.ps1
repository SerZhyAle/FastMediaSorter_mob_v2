#requires -Version 7.0
<#
.SYNOPSIS
    Fail-closed device allowlist guard backed by docs/DEVICE_FLEET.md and protected serials.

.DESCRIPTION
    Dot-sourced library for live-device stress and load scripts under scripts/devtest/.
    Defines functions only: sets no $ErrorActionPreference or StrictMode and prints nothing on load.

    Allow rules (evaluated strictly fail-closed):
      1. Android emulator serials matching '^emulator-\d+$' are allowed.
      2. Serials (or resolved ro.serialno values, including wireless mDNS names) matching
         protectedSerials from .sza-profile.json, SZA_PROTECTED_DEVICE_SERIALS, or
         protected-devices.json are always refused, even if also listed in DEVICE_FLEET.md.
      3. Physical devices whose section in docs/DEVICE_FLEET.md declares a dedicated test hardware
         role and lists the matching adb serial are allowed (exact match or wireless mDNS
         service name `adb-<serial>-...`).
      4. Everything else - missing fleet doc, guest phones, owner devices, unknown serials - is
         refused.

.NOTES
    Dot-sourced library. Exit codes: none of its own.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

if (-not (Get-Command Get-ProtectedDeviceSerials -ErrorAction SilentlyContinue)) {
    $sharedBridgePath = Join-Path $PSScriptRoot 'shared-android-bridge.ps1'
    if (Test-FmsFileDoPath -LiteralPath $sharedBridgePath -PathType Leaf) {
        . $sharedBridgePath
    }
}

function Get-AllowedTestDeviceSerials {
    <#
    .SYNOPSIS
        Parse docs/DEVICE_FLEET.md and return dedicated test hardware entries.
    .PARAMETER RepoRoot
        Repository root directory.
    .PARAMETER FleetPath
        Optional path override for DEVICE_FLEET.md.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [string]$FleetPath
    )

    if (-not $FleetPath) {
        $FleetPath = Join-Path $RepoRoot 'docs/DEVICE_FLEET.md'
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $FleetPath -PathType Leaf)) {
        return @()
    }

    $content = Get-FmsFileDoContent -LiteralPath $FleetPath -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($content)) {
        return @()
    }

    $entries = [System.Collections.Generic.List[object]]::new()
    # Split strictly on level-3 device headings so top-level sections cannot bleed serials across rows.
    $sections = [regex]::Split($content, '(?m)^(?=###\s+)')
    foreach ($section in $sections) {
        if ($section -notmatch '^###\s+([^\r\n]+)') { continue }
        $heading = $Matches[1].Trim()
        # Strip trailing descriptor after dash to keep device names concise.
        $name = ($heading -split '\s+-\s+', 2)[0].Trim()
        if ($section -notmatch '(?mi)^\s*-\s*Role:\s*(?:dedicated\s+)?test\s+hardware\b') {
            continue
        }
        $serialMatch = [regex]::Match($section, '(?i)adb serial `([^`\s]+)`')
        if (-not $serialMatch.Success) {
            continue
        }
        $serial = $serialMatch.Groups[1].Value.Trim()
        if ($serial) {
            $entries.Add([pscustomobject]@{
                Name   = $name
                Serial = $serial
            })
        }
    }
    return @($entries)
}

function Test-SerialTokenMatch {
    <#
    .SYNOPSIS
        Match a raw adb serial or mDNS service name against a known hardware serial.
    .PARAMETER Candidate
        Serial string from adb devices or ro.serialno.
    .PARAMETER KnownSerial
        Canonical hardware serial to compare against.
    #>
    [CmdletBinding()]
    [OutputType([bool])]
    param(
        [AllowNull()][AllowEmptyString()][string]$Candidate,
        [Parameter(Mandatory)][string]$KnownSerial
    )

    if ([string]::IsNullOrWhiteSpace($Candidate) -or [string]::IsNullOrWhiteSpace($KnownSerial)) {
        return $false
    }
    $c = $Candidate.Trim()
    $k = $KnownSerial.Trim()
    if ($c -ieq $k) {
        return $true
    }
    # Wireless debugging exposes mDNS names such as adb-<serial>-<token>._adb-tls-connect._tcp.
    $escaped = [regex]::Escape($k)
    return ($c -imatch "^adb-$escaped[-.]")
}

function Resolve-DeviceHardwareSerial {
    <#
    .SYNOPSIS
        Query ro.serialno from an online physical device; return $null for emulators or failures.
    .PARAMETER Adb
        Path to adb executable.
    .PARAMETER Serial
        Target adb serial or mDNS service name.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Adb,
        [Parameter(Mandatory)][string]$Serial
    )

    if ($Serial -match '^emulator-\d+$') {
        return $null
    }
    try {
        $raw = (& $Adb -s $Serial shell getprop ro.serialno 2>$null) -join ''
        $trimmed = $raw.Trim()
        if ($trimmed -and $trimmed -ne 'unknown') {
            return $trimmed
        }
    } catch {
        return $null
    }
    return $null
}

function Test-TestDeviceSerialAllowed {
    <#
    .SYNOPSIS
        Evaluate whether a serial (and optional ro.serialno) is permitted for load/stress runs.
    .PARAMETER Serial
        adb serial or wireless mDNS name.
    .PARAMETER HwSerial
        Optional resolved ro.serialno.
    .PARAMETER RepoRoot
        Repository root directory.
    .PARAMETER FleetPath
        Optional path override for DEVICE_FLEET.md.
    .PARAMETER ProtectedSerials
        Optional explicit protected serial override (used by hermetic tests).
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Serial,
        [string]$HwSerial,
        [Parameter(Mandatory)][string]$RepoRoot,
        [string]$FleetPath,
        [string[]]$ProtectedSerials
    )

    $trimmedSerial = $Serial.Trim()
    if ($trimmedSerial -match '^emulator-\d+$') {
        return [pscustomobject]@{
            Allowed       = $true
            Kind          = 'emulator'
            MatchedSerial = $trimmedSerial
            DeviceName    = 'Android Emulator'
            Reason        = 'emulator serial'
        }
    }

    $protected = if ($PSBoundParameters.ContainsKey('ProtectedSerials')) {
        @($ProtectedSerials | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    } elseif (Get-Command Get-ProtectedDeviceSerials -ErrorAction SilentlyContinue) {
        @(Get-ProtectedDeviceSerials -DevtestRoot (Join-Path $RepoRoot 'scripts/devtest'))
    } else {
        @()
    }

    foreach ($p in $protected) {
        if ((Test-SerialTokenMatch -Candidate $trimmedSerial -KnownSerial $p) -or
            (Test-SerialTokenMatch -Candidate $HwSerial -KnownSerial $p)) {
            $hwLabel = if ($HwSerial) { $HwSerial } else { 'unknown' }
            return [pscustomobject]@{
                Allowed       = $false
                Kind          = 'protected'
                MatchedSerial = $p
                DeviceName    = $null
                Reason        = "serial '$trimmedSerial' (hw '$hwLabel') is protected; see docs/DEVICE_FLEET.md"
            }
        }
    }

    $allowedEntries = @(Get-AllowedTestDeviceSerials -RepoRoot $RepoRoot -FleetPath $FleetPath)
    foreach ($entry in $allowedEntries) {
        if ((Test-SerialTokenMatch -Candidate $trimmedSerial -KnownSerial $entry.Serial) -or
            (Test-SerialTokenMatch -Candidate $HwSerial -KnownSerial $entry.Serial)) {
            return [pscustomobject]@{
                Allowed       = $true
                Kind          = 'test-device'
                MatchedSerial = $entry.Serial
                DeviceName    = $entry.Name
                Reason        = "dedicated test device ($($entry.Name)) in docs/DEVICE_FLEET.md"
            }
        }
    }

    return [pscustomobject]@{
        Allowed       = $false
        Kind          = 'unknown'
        MatchedSerial = $null
        DeviceName    = $null
        Reason        = "serial '$trimmedSerial' is neither an emulator nor a dedicated test device in docs/DEVICE_FLEET.md"
    }
}

function Assert-TestDeviceAllowed {
    <#
    .SYNOPSIS
        Throw if the given serial (and optional device-resolved ro.serialno) is not allowed.
    .PARAMETER Serial
        adb serial or wireless mDNS name.
    .PARAMETER Adb
        Optional path to adb executable to resolve ro.serialno for physical devices.
    .PARAMETER RepoRoot
        Repository root directory.
    .PARAMETER Caller
        Script name prefix for error messages.
    .PARAMETER FleetPath
        Optional path override for DEVICE_FLEET.md.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Serial,
        [string]$Adb,
        [Parameter(Mandatory)][string]$RepoRoot,
        [string]$Caller = 'devtest',
        [string]$FleetPath
    )

    $hw = $null
    if ($Adb -and $Serial -notmatch '^emulator-\d+$') {
        $hw = Resolve-DeviceHardwareSerial -Adb $Adb -Serial $Serial
    }

    $result = Test-TestDeviceSerialAllowed -Serial $Serial -HwSerial $hw -RepoRoot $RepoRoot -FleetPath $FleetPath
    if (-not $result.Allowed) {
        throw "${Caller}: refused '$Serial' - $($result.Reason)"
    }
    return $result
}
