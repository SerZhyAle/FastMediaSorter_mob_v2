#requires -Version 7.0
<#
.SYNOPSIS
    Dot-sourced bridge connecting scripts/devtest/adb.ps1 with the shared portfolio android-device.ps1 tool (FMSAND-5619).

.DESCRIPTION
    Defines functions only; sets no $ErrorActionPreference or StrictMode and prints nothing at load time.
    Provides:
      - Get-ProtectedDeviceSerials / Assert-ProtectedSerial: enforces `.sza-profile.json` `android.protectedSerials`
        (plus `SZA_PROTECTED_DEVICE_SERIALS` and `<pqRoot>/protected-devices.json`) on `wipe-data` and `uninstall`.
      - Invoke-AdbSharedDelegation: delegates `-Shared` (or `FMS_ADB_USE_SHARED=1`) and shared-only verbs
        (`ready`, `start`, `type`, `screen`, `picture`, `restore`) cleanly to `scripts/devtest/android-device.ps1`
        using positional/array argument forwarding so generated `@args` forwarders receive switches verbatim.

.NOTES
    Exit codes: none of its own. Dot-sourcing defines the functions and returns; Invoke-AdbSharedDelegation
    exits with the shared tool's exit code when it handles the call.
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

function Get-ProtectedDeviceSerials {
    param([Parameter(Mandatory)][string]$DevtestRoot)
    $set = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
    $repoRoot = (Resolve-Path -Path (Join-Path $DevtestRoot '..\..')).Path
    $profilePath = Join-Path $repoRoot '.sza-profile.json'
    if (Test-FmsFileDoPath -LiteralPath $profilePath -PathType Leaf) {
        try {
            $prof = Get-FmsFileDoContent -LiteralPath $profilePath -Raw -Encoding UTF8 | ConvertFrom-Json
            if ($prof.PSObject.Properties['android'] -and $prof.android -and
                $prof.android.PSObject.Properties['protectedSerials']) {
                foreach ($s in @($prof.android.protectedSerials)) {
                    $t = ([string]$s).Trim()
                    if ($t) { [void]$set.Add($t) }
                }
            }
        } catch {
            # Malformed profile must not mask env-level protections; fall through to env/machine list.
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($env:SZA_PROTECTED_DEVICE_SERIALS)) {
        foreach ($part in ($env:SZA_PROTECTED_DEVICE_SERIALS -split '[,;]')) {
            $t = $part.Trim()
            if ($t) { [void]$set.Add($t) }
        }
    }
    $pqRoot = if ($env:SZA_PORTFOLIO_ROOT) { $env:SZA_PORTFOLIO_ROOT } elseif ($env:USERPROFILE) { Join-Path $env:USERPROFILE '.sza\portfolio' } else { $null }
    if ($pqRoot) {
        $protFile = Join-Path $pqRoot 'protected-devices.json'
        if (Test-FmsFileDoPath -LiteralPath $protFile -PathType Leaf) {
            try {
                $doc = Get-FmsFileDoContent -LiteralPath $protFile -Raw -Encoding UTF8 | ConvertFrom-Json
                foreach ($s in @($doc.serials)) {
                    $t = ([string]$s).Trim()
                    if ($t) { [void]$set.Add($t) }
                }
            } catch { }
        }
    }
    return @($set)
}

function Assert-ProtectedSerial {
    param(
        [Parameter(Mandatory)][string]$DevtestRoot,
        [Parameter(Mandatory)][string]$Id,
        [Parameter(Mandatory)][string]$ActionName
    )
    $protected = @(Get-ProtectedDeviceSerials -DevtestRoot $DevtestRoot)
    if ($protected.Count -eq 0) { return }
    $hw = $null
    if ($Id -notlike 'emulator-*') {
        $rawHw = (Invoke-Adb $Id @('shell', 'getprop', 'ro.serialno') -AllowFail) -join ''
        $cand = $rawHw.Trim()
        if ($cand -and $cand -ne 'unknown') { $hw = $cand }
    }
    foreach ($p in $protected) {
        if ($p -ieq $Id -or ($hw -and $p -ieq $hw)) {
            Fail 5 "$ActionName refused: device $Id is protected by .sza-profile.json android.protectedSerials (or SZA_PROTECTED_DEVICE_SERIALS). Nothing was executed."
        }
    }
}

function Invoke-AdbSharedDelegation {
    param(
        [Parameter(Mandatory)][string]$DevtestRoot,
        [Parameter(Mandatory)][string]$Verb,
        [Parameter(Mandatory)][System.Collections.IDictionary]$BoundParameters,
        [bool]$SharedRequested
    )
    $verbLower = $Verb.ToLowerInvariant()
    $sharedOnlyVerbs = @('ready', 'start', 'type', 'screen', 'picture', 'restore')
    $useShared = $SharedRequested -or ($env:FMS_ADB_USE_SHARED -eq '1') -or ($sharedOnlyVerbs -contains $verbLower)
    if (-not $useShared) { return $false }

    $adbOnlyVerbs = @('hid-attach', 'hid-press', 'hid-detach', 'hid-builtin-off', 'hid-builtin-on')
    if ($adbOnlyVerbs -contains $verbLower) {
        Fail 1 "'$Verb' is an adb.ps1 virtual-HID verb not provided by android-device.ps1; run adb.ps1 without -Shared."
    }
    if ($BoundParameters.ContainsKey('GeometryMode') -or $BoundParameters.ContainsKey('ScreenDp')) {
        Fail 1 "-GeometryMode / -ScreenDp are adb.ps1 watch overrides not provided by android-device.ps1; run adb.ps1 without -Shared."
    }
    $sharedCli = Join-Path $DevtestRoot 'android-device.ps1'
    if (-not (Test-FmsFileDoPath -LiteralPath $sharedCli -PathType Leaf)) {
        Fail 2 "shared Android tool forwarder not found at $sharedCli"
    }

    # Invoke the generated forwarder via `-File` so `-Switch` strings bind as real switches rather
    # than positional strings (array splatting) or `-Switch $true` pairs (hashtable splatting on @args).
    $fwdArgs = [System.Collections.Generic.List[string]]::new()
    $fwdArgs.Add($Verb)
    foreach ($kv in $BoundParameters.GetEnumerator()) {
        if ($kv.Key -in @('Verb', 'Shared', 'GeometryMode', 'ScreenDp', 'Kind')) { continue }
        if ($kv.Value -is [System.Management.Automation.SwitchParameter]) {
            if ($kv.Value.IsPresent) { $fwdArgs.Add("-$($kv.Key)") }
        } else {
            $fwdArgs.Add("-$($kv.Key)")
            $fwdArgs.Add([string]$kv.Value)
        }
    }

    $pwshExe = (Get-Process -Id $PID).Path
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $global:LASTEXITCODE = 0
    try {
        & $pwshExe -NoProfile -File $sharedCli @fwdArgs
    } finally {
        $ErrorActionPreference = $prevEap
    }
    exit $(if ($null -eq $LASTEXITCODE) { 0 } else { $LASTEXITCODE })
}
