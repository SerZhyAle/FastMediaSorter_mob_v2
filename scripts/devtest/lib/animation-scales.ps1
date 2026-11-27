#requires -Version 7.0
<#
.SYNOPSIS
    The animation scales `adb.ps1 animations-off` writes, and the hint an idle-state refusal ends with (S4922).

.DESCRIPTION
    `uiautomator dump` refuses with 'could not get idle state' while the window keeps emitting
    accessibility events, and a running animation is the cause a host script can switch off. This
    library holds that cure: the three global scales, the write that records their originals in the
    device state journal first, and the one line that names the command at the moment of refusal.

    A physical device is refused without the confirmation switch, the same rule as `font-scale`:
    which devices may be changed at all is docs/DEVICE_FLEET.md.

.NOTES
    Dot-sourced library. Functions only, nothing assigned at script scope (S2441). Disable-DeviceAnimations
    calls Fail, Read-StateScalar, Save-StateOriginal and Invoke-Adb, which scripts/devtest/adb.ps1 defines,
    so it runs inside that script alone; the stubbed-adb suite (scripts/devtest/adb.tests) drives it there.

    Exit codes: none of its own. Dot-sourcing defines the functions and returns. Under adb.ps1,
    Disable-DeviceAnimations ends the run with 11 (physical device without -Yes) or 7 (a scale did not
    read back as 0).
#>

function Get-AnimationScaleKeys {
    <#
    .SYNOPSIS
        The `settings global` keys that drive window, transition and animator animations.
    #>
    return @('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale')
}

function Get-AnimationsOffHint {
    <#
    .SYNOPSIS
        The one line an idle-state refusal ends with: the command to run and the one-retry limit.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Id
    )
    $confirm = if ($Id -like 'emulator-*') { '' } else { ' -Yes (physical device: read docs/DEVICE_FLEET.md first)' }
    return ("NEXT: run 'pwsh -NoProfile -File scripts/devtest/adb.ps1 animations-off -DeviceId $Id'$confirm, " +
        "then re-run this verb ONCE. A second refusal is a live readout: stop retrying and use 'shot'")
}

function Disable-DeviceAnimations {
    <#
    .SYNOPSIS
        Writes 0 to the three animation scales and returns the previous and the read-back values.

    .DESCRIPTION
        Each original goes into the device state journal before its write, so `state-check` puts it back.
        A never-written key is reported as $null in `previous`.
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Id,
        [switch]$Confirmed
    )
    if ($Id -notlike 'emulator-*' -and -not $Confirmed) {
        Fail 11 ("refusing to change the animation scales of a physical device without -Yes. " +
            "Whether THIS device may be changed at all is docs/DEVICE_FLEET.md - read it and match the serial first")
    }
    $previous = [ordered]@{}
    $current = [ordered]@{}
    foreach ($scaleKey in (Get-AnimationScaleKeys)) {
        $stateKey = "settings.global.$scaleKey"
        $previous[$scaleKey] = Read-StateScalar $Id $stateKey
        Save-StateOriginal $Id $stateKey
        Invoke-Adb $Id @('shell', 'settings', 'put', 'global', $scaleKey, '0') | Out-Null
        $now = Read-StateScalar $Id $stateKey
        # Android stores the written text, and some builds read it back as a float.
        if ($now -notin '0', '0.0') { Fail 7 "$scaleKey reads back as '$now' after writing 0 on $Id" }
        $current[$scaleKey] = $now
    }
    return [ordered]@{ previous = $previous; current = $current }
}
