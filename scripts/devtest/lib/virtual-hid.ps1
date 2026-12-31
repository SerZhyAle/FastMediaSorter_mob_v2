#requires -Version 7.0
<#
.SYNOPSIS
    A virtual gamepad, keyboard or mouse on a device, registered through the shell `uinput` command (S5391, S5520).

.DESCRIPTION
    `uinput -` registers an input device from a JSON descriptor and keeps it for as long as its stdin stays
    open, so registering is an attach and ending the process is a detach. The stdin here is `tail -f` over a
    feed file on the device: the first record is the descriptor (scripts/devtest/hid/<kind>.json) and every
    later key press is one more record appended to it.

    A keyboard detach is invisible while the emulator's own keyboards exist: Configuration.keyboard stays
    `qwerty`. Hide-BuiltInKeyboard removes their /dev/input nodes as root and restarts the framework. The
    restart is not optional - without it InputReader keeps a ghost of the built-in keyboard and
    InputDevice.getDeviceIds() still lists it. Restore-BuiltInKeyboard reboots the emulator. Both need a
    rootable (userdebug) image, which a Play Store image is not, and both must run before an attach because
    a framework or adbd restart is not guaranteed to keep a running uinput process.

.NOTES
    Dot-sourced library. Functions only, nothing assigned at script scope (S2441). It calls Fail, Invoke-Adb
    and Invoke-AdbBounded, which scripts/devtest/adb.ps1 defines, so it runs inside that script alone.

    Exit codes: none of its own. Dot-sourcing defines the functions and returns. Under adb.ps1 they end the
    run with 1 (missing or unknown -Kind / -Key), 7 (a device-side step did not take effect) or 11 (physical
    device refused).
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

function Get-VirtualHidDescriptorPath {
    param([Parameter(Mandatory)][string]$Kind)
    return Join-Path $PSScriptRoot "../hid/$Kind.json"
}

function Get-VirtualHidName {
    param([Parameter(Mandatory)][string]$Kind)
    return (Get-FmsFileDoContent -LiteralPath (Get-VirtualHidDescriptorPath $Kind) -Raw | ConvertFrom-Json).name
}

function Get-VirtualHidFeedPath {
    param([Parameter(Mandatory)][string]$Kind)
    return "/data/local/tmp/fms-hid-$Kind.feed"
}

function Get-VirtualHidKeyMap {
    <#
    .SYNOPSIS
        Key name -> (Linux event type, event code, pressed value) for one kind.
    #>
    param([Parameter(Mandatory)][string]$Kind)
    $map = @{}
    if ($Kind -eq 'gamepad') {
        $buttons = @{ A = 304; B = 305; X = 307; Y = 308; L1 = 310; R1 = 311; L2 = 312; R2 = 313
            SELECT = 314; START = 315; MODE = 316; THUMBL = 317; THUMBR = 318 }
        foreach ($name in $buttons.Keys) { $map[$name] = @(1, $buttons[$name], 1) }
        # The D-pad of a gamepad is a hat switch: an absolute axis, not a key.
        $map['DPAD_UP'] = @(3, 17, -1)
        $map['DPAD_DOWN'] = @(3, 17, 1)
        $map['DPAD_LEFT'] = @(3, 16, -1)
        $map['DPAD_RIGHT'] = @(3, 16, 1)
        return $map
    }
    if ($Kind -eq 'mouse') {
        $buttons = @{ LEFT = 272; RIGHT = 273; MIDDLE = 274; BACK = 275; X1 = 275; FORWARD = 276; X2 = 276 }
        foreach ($name in $buttons.Keys) { $map[$name] = @(1, $buttons[$name], 1) }
        # Relative wheel and pointer axes: EV_REL (type 2), no release-to-0 event needed.
        $map['WHEEL_UP'] = @(2, 8, 1)
        $map['WHEEL_DOWN'] = @(2, 8, -1)
        $map['HWHEEL_RIGHT'] = @(2, 6, 1)
        $map['HWHEEL_LEFT'] = @(2, 6, -1)
        $map['MOVE_RIGHT'] = @(2, 0, 24)
        $map['MOVE_LEFT'] = @(2, 0, -24)
        $map['MOVE_DOWN'] = @(2, 1, 24)
        $map['MOVE_UP'] = @(2, 1, -24)
        return $map
    }
    foreach ($row in @(@('1234567890', 2), @('QWERTYUIOP', 16), @('ASDFGHJKL', 30), @('ZXCVBNM', 44))) {
        $code = $row[1]
        foreach ($char in $row[0].ToCharArray()) { $map["$char"] = @(1, $code, 1); $code++ }
    }
    $named = @{ ESCAPE = 1; BACKSPACE = 14; TAB = 15; ENTER = 28; CTRL = 29; SHIFT = 42; ALT = 56; SPACE = 57
        DPAD_UP = 103; DPAD_LEFT = 105; DPAD_RIGHT = 106; DPAD_DOWN = 108; FORWARD_DEL = 111 }
    foreach ($name in $named.Keys) { $map[$name] = @(1, $named[$name], 1) }
    foreach ($n in 1..10) { $map["F$n"] = @(1, (58 + $n), 1) }
    return $map
}

function Test-VirtualHidPresent {
    param([Parameter(Mandatory)][string]$Id, [Parameter(Mandatory)][string]$Name)
    $dump = @(Invoke-Adb $Id @('shell', 'dumpsys', 'input'))
    return [bool]($dump -match "^\s*Device \d+: $([regex]::Escape($Name))\s*$")
}

function Wait-VirtualHidPresence {
    param([string]$Id, [string]$Name, [bool]$Present)
    foreach ($attempt in 1..20) {
        if ((Test-VirtualHidPresent -Id $Id -Name $Name) -eq $Present) { return $true }
        Wait-FmsFileDoDuration -Milliseconds 250
    }
    return $false
}

function Stop-VirtualHidProcess {
    param([string]$Id, [string]$Kind)
    # Two calls on purpose: `pkill -f` matches the shell running it when that command line also holds the
    # literal feed path, and the `[.]` keeps the pattern itself from matching.
    Invoke-Adb $Id @('shell', "pkill -f 'fms-hid-$Kind[.]feed'") -AllowFail | Out-Null
    $feed = Get-VirtualHidFeedPath $Kind
    Invoke-Adb $Id @('shell', "rm -f $feed $feed.log") -AllowFail | Out-Null
}

function Connect-VirtualHid {
    param([string]$Id, [string]$Kind)
    $name = Get-VirtualHidName $Kind
    if (Test-VirtualHidPresent -Id $Id -Name $name) { return $name }
    Stop-VirtualHidProcess -Id $Id -Kind $Kind
    $feed = Get-VirtualHidFeedPath $Kind
    Invoke-Adb $Id @('push', (Get-VirtualHidDescriptorPath $Kind), $feed) | Out-Null
    Invoke-Adb $Id @('shell', "nohup sh -c 'tail -n +1 -f $feed | uinput -' >$feed.log 2>&1 &") | Out-Null
    if (-not (Wait-VirtualHidPresence -Id $Id -Name $name -Present $true)) {
        $log = (@(Invoke-Adb $Id @('shell', "cat $feed.log") -AllowFail) -join ' ').Trim()
        Stop-VirtualHidProcess -Id $Id -Kind $Kind
        Fail 7 "'$name' never appeared in dumpsys input on $Id. uinput said: $log"
    }
    return $name
}

function Disconnect-VirtualHid {
    param([string]$Id, [string]$Kind)
    $name = Get-VirtualHidName $Kind
    Stop-VirtualHidProcess -Id $Id -Kind $Kind
    if (-not (Wait-VirtualHidPresence -Id $Id -Name $name -Present $false)) {
        Fail 7 "'$name' is still listed by dumpsys input on $Id after its uinput process was killed"
    }
    return $name
}

function Send-VirtualHidKey {
    param([string]$Id, [string]$Kind, [string]$Key, [int]$Repeat = 1, [switch]$LongPress)
    $map = Get-VirtualHidKeyMap $Kind
    $wanted = $Key.ToUpperInvariant() -replace '^(KEYCODE_)?(BUTTON_)?', ''
    if ($wanted -match '^CODE:(\d+)$') { $record = @(1, [int]$Matches[1], 1) }
    elseif ($map.ContainsKey($wanted)) { $record = $map[$wanted] }
    else { Fail 1 "unknown $Kind key '$Key' (known: $(($map.Keys | Sort-Object) -join ', '), or code:<linux code>)" }

    $name = Get-VirtualHidName $Kind
    if (-not (Test-VirtualHidPresent -Id $Id -Name $name)) {
        Fail 7 "'$name' is not attached on $Id - run hid-attach -Kind $Kind first"
    }
    $type, $code, $value = $record
    if ($type -eq 2) {
        $press = "{`"id`":1,`"command`":`"inject`",`"events`":[$type,$code,$value,0,0,0]}" +
            "{`"id`":1,`"command`":`"delay`",`"duration`":60}"
    } else {
        $hold = if ($LongPress) { 800 } else { 60 }
        $press = "{`"id`":1,`"command`":`"inject`",`"events`":[$type,$code,$value,0,0,0]}" +
            "{`"id`":1,`"command`":`"delay`",`"duration`":$hold}" +
            "{`"id`":1,`"command`":`"inject`",`"events`":[$type,$code,0,0,0,0]}" +
            "{`"id`":1,`"command`":`"delay`",`"duration`":60}"
    }
    $feed = Get-VirtualHidFeedPath $Kind
    foreach ($n in 1..$Repeat) { Invoke-Adb $Id @('shell', "echo '$press' >> $feed") | Out-Null }
}

function Get-DeviceKeyboardConfig {
    param([string]$Id)
    $line = "$(@(Invoke-Adb $Id @('shell', 'am', 'get-config') -AllowFail) | Select-Object -First 1)"
    if ($line -match '-(nokeys|qwerty|12key)-') { return $Matches[1] }
    return 'unknown'
}

function Wait-DeviceKeyboardConfig {
    param([string]$Id, [string]$Expected)
    foreach ($attempt in 1..30) {
        if ((Get-DeviceKeyboardConfig $Id) -eq $Expected) { return $true }
        Wait-FmsFileDoDuration -Seconds 1
    }
    return $false
}

function Wait-DeviceBoot {
    <#
    .SYNOPSIS
        Waits until sys.boot_completed reads 1; with -PreviousBootId, only on a boot other than that one.
    #>
    param([string]$Id, [string]$PreviousBootId, [int]$TimeoutSeconds = 180)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        Wait-FmsFileDoDuration -Seconds 2
        $state = Invoke-AdbBounded -Id $Id -TimeoutMs 5000 -AdbArgs @(
            'shell', 'getprop sys.boot_completed; cat /proc/sys/kernel/random/boot_id')
        $parts = @("$state" -split "`r?`n" | Where-Object { $_ })
        if ($parts.Count -ge 2 -and $parts[0].Trim() -eq '1' -and $parts[1].Trim() -ne $PreviousBootId) { return $true }
    }
    return $false
}

function Hide-BuiltInKeyboard {
    param([string]$Id)
    if ($Id -notlike 'emulator-*') { Fail 11 "hid-builtin-off removes input device nodes and runs on an emulator only" }
    Invoke-AdbBounded -Id $Id -AdbArgs @('root') -TimeoutMs 30000 | Out-Null
    Invoke-AdbBounded -Id $Id -AdbArgs @('wait-for-device') -TimeoutMs 60000 | Out-Null
    $uid = (@(Invoke-Adb $Id @('shell', 'id', '-u') -AllowFail) -join '').Trim()
    if ($uid -ne '0') { Fail 7 "adbd on $Id is not root - this verb needs a userdebug image, not a Play Store one" }
    $remove = 'for n in /sys/class/input/event*; do case "$(cat $n/device/name)" in ' +
        'qwerty2|"AT Translated Set 2 keyboard") rm -f /dev/input/${n##*/};; esac; done'
    Invoke-Adb $Id @('shell', $remove) | Out-Null
    Invoke-Adb $Id @('shell', 'setprop sys.boot_completed 0; stop; start') | Out-Null
    if (-not (Wait-DeviceBoot -Id $Id)) { Fail 7 "the framework on $Id did not come back after the restart" }
    if (-not (Wait-DeviceKeyboardConfig -Id $Id -Expected 'nokeys')) {
        Fail 7 "$Id still reports keyboard '$(Get-DeviceKeyboardConfig $Id)' after hiding the built-in keyboards"
    }
    # Right after the restart the framework can hold a configuration update back for tens of seconds, so
    # one full attach / detach cycle is proven here before the caller's own detach is judged by it.
    Connect-VirtualHid -Id $Id -Kind keyboard | Out-Null
    $attached = Wait-DeviceKeyboardConfig -Id $Id -Expected 'qwerty'
    Disconnect-VirtualHid -Id $Id -Kind keyboard | Out-Null
    if (-not ($attached -and (Wait-DeviceKeyboardConfig -Id $Id -Expected 'nokeys'))) {
        Fail 7 "an attach / detach cycle on $Id did not move the keyboard configuration to qwerty and back"
    }
}

function Restore-BuiltInKeyboard {
    param([string]$Id)
    if ($Id -notlike 'emulator-*') { Fail 11 "hid-builtin-on reboots the device and runs on an emulator only" }
    $bootId = (@(Invoke-Adb $Id @('shell', 'cat', '/proc/sys/kernel/random/boot_id')) -join '').Trim()
    Invoke-AdbBounded -Id $Id -AdbArgs @('reboot') -TimeoutMs 30000 | Out-Null
    if (-not (Wait-DeviceBoot -Id $Id -PreviousBootId $bootId)) { Fail 7 "$Id did not finish rebooting" }
    if (-not (Wait-DeviceKeyboardConfig -Id $Id -Expected 'qwerty')) {
        Fail 7 "$Id reports keyboard '$(Get-DeviceKeyboardConfig $Id)' after the reboot, expected qwerty"
    }
}

function Invoke-VirtualHidVerb {
    <#
    .SYNOPSIS
        Runs one hid-* verb and returns the JSON payload and the human verdict line.
    #>
    param(
        [string]$Verb, [string]$Id, [string]$Kind, [string]$Key,
        [int]$Repeat = 1, [switch]$LongPress, [switch]$Confirmed
    )
    if ($Verb -in 'hid-attach', 'hid-press' -and -not $Kind) { Fail 1 "$Verb needs -Kind gamepad|keyboard|mouse" }
    switch ($Verb) {
        'hid-attach' {
            if ($Id -notlike 'emulator-*' -and -not $Confirmed) {
                Fail 11 ("refusing to add an input device to a physical device without -Yes. " +
                    "Whether THIS device may be changed at all is docs/DEVICE_FLEET.md")
            }
            $name = Connect-VirtualHid -Id $Id -Kind $Kind
            $config = Get-DeviceKeyboardConfig $Id
            return @{ data = @{ id = $Id; kind = $Kind; name = $name; keyboard = $config }
                line = "HID ATTACHED '$name' on $Id (keyboard config: $config)" }
        }
        'hid-detach' {
            $kinds = if ($Kind) { @($Kind) } else { @('gamepad', 'keyboard', 'mouse') }
            $names = @($kinds | ForEach-Object { Disconnect-VirtualHid -Id $Id -Kind $_ })
            # The configuration follows a keyboard removal a moment after the device leaves the input list.
            if ($kinds -contains 'keyboard') { Wait-FmsFileDoDuration -Seconds 2 }
            $config = Get-DeviceKeyboardConfig $Id
            return @{ data = @{ id = $Id; detached = $names; keyboard = $config }
                line = "HID DETACHED $($names -join ', ') on $Id (keyboard config: $config)" }
        }
        'hid-press' {
            if (-not $Key) { Fail 1 "hid-press needs -Key <name> (gamepad: A, B, L1, START, DPAD_UP ..; keyboard: A, 1, ENTER ..; mouse: LEFT, RIGHT, WHEEL_DOWN ..)" }
            if ($Repeat -lt 1) { Fail 1 "hid-press needs -Repeat >= 1" }
            Send-VirtualHidKey -Id $Id -Kind $Kind -Key $Key -Repeat $Repeat -LongPress:$LongPress
            return @{ data = @{ id = $Id; kind = $Kind; key = $Key; repeat = $Repeat; longPress = [bool]$LongPress }
                line = "HID PRESS $Kind $Key x$Repeat on $Id" }
        }
        'hid-builtin-off' {
            Hide-BuiltInKeyboard -Id $Id
            return @{ data = @{ id = $Id; keyboard = 'nokeys' }
                line = "HID BUILT-IN KEYBOARDS HIDDEN on $Id (keyboard config: nokeys; hid-builtin-on restores)" }
        }
        'hid-builtin-on' {
            Restore-BuiltInKeyboard -Id $Id
            return @{ data = @{ id = $Id; keyboard = 'qwerty' }
                line = "HID BUILT-IN KEYBOARDS RESTORED on $Id (rebooted; keyboard config: qwerty)" }
        }
    }
}
