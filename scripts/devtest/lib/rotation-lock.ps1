<#
.SYNOPSIS
  S5355 - runs a UiAutomation-backed read and leaves the device rotation lock as it found it.

.DESCRIPTION
  `uiautomator dump` (and every other UiAutomation client) rewrites the user's rotation lock. On connect,
  UiAutomationConnection stores the display's CURRENT rotation when rotation is locked, not the
  user_rotation setting, and on disconnect it freezes rotation to that value. A dump taken over a window
  that forces its own orientation (the portrait camera, a sensor-driven player) therefore turns a
  landscape lock into a portrait one, and every screen afterwards stays portrait. The UX audit of
  2026-12-09 reported that as an app defect.

  Invoke-WithRotationLockKept reads the lock before the body and writes it back after it, also when the
  body fails or exits. With auto-rotate on there is no lock to keep, so nothing is written.

  Sourced, never executed directly, so it declares no exit codes of its own.
#>

function Invoke-WithRotationLockKept {
    <#
    .PARAMETER AdbRunner
        Runs one adb command against the target device: receives the argument array, returns stdout.
        Alias: Adb.
    .PARAMETER Body
        The read to run. Its output is passed through.
    #>
    # The variable must not be named Adb: PowerShell scopes dynamically, so it would shadow the callers'
    # $adb executable path inside every function the runner or the body calls.
    param([Parameter(Mandatory)][Alias('Adb')][scriptblock]$AdbRunner, [Parameter(Mandatory)][scriptblock]$Body)
    $locked = $null
    if ("$(& $AdbRunner @('shell', 'settings', 'get', 'system', 'accelerometer_rotation'))".Trim() -eq '0') {
        $current = "$(& $AdbRunner @('shell', 'settings', 'get', 'system', 'user_rotation'))".Trim()
        # 'null' or an error text must never be written back as a rotation.
        if ($current -match '^[0-3]$') { $locked = $current }
    }
    try {
        & $Body
    } finally {
        if ($null -ne $locked) {
            & $AdbRunner @('shell', 'settings', 'put', 'system', 'user_rotation', $locked) | Out-Null
        }
    }
}
