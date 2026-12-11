# Stub `adb` for scripts/devtest/adb.tests/Run-Tests.ps1 (S2088).
#
# Reached only through the sibling adb.cmd, which `Find-Adb` picks off PATH once the suite has
# blanked ANDROID_HOME and ANDROID_SDK_ROOT. Answers the calls adb.ps1 makes from recorded device
# output, so every verb runs to its -Json branch with no device attached.
#
# DELIBERATELY NO param() BLOCK. With one, PowerShell tries to bind adb's own `-s <id>` as a
# parameter name and the call dies on argument binding before reaching the table below; with none,
# the whole command line lands in $args verbatim.
#
# Per-case input comes from the environment, set by the suite before each child process:
#   FMS_STUB_HOME      directory holding the fixtures and the miss report (required)
#   FMS_STUB_DEVICES   comma-separated online device ids (default emulator-5554; empty = none)
#   FMS_STUB_PACKAGES  comma-separated installed package ids (default the debug id)
#   FMS_STUB_TREE      fixture file `pull` returns for /sdcard/_fms_tree.xml
#   FMS_STUB_WM_SIZE   what `wm size` reports (default 1080x2400)
#   FMS_STUB_RADIUS    rounded-corner radius reported by dumpsys (default 0 = no rounded-corner data)
#   FMS_STUB_SECURE    1 = the focused window carries FLAG_SECURE
#   FMS_STUB_WATCH     1 = ro.build.characteristics reports a watch
#   FMS_STUB_HANG      comma-separated device ids whose `devices` probe never answers (S3486)
#   FMS_STUB_AVD_NAMES comma-separated target=avdname pairs `emu avd name` answers from; a target with
#                      no pair answers nothing, like a console that names no AVD (S4304)
#   FMS_STUB_SERIALNO  what `getprop ro.serialno` reports (default EMULATOR35X1) (S4304)
#   FMS_STUB_TREE_PROBED  tree served between the set-text probe `input text 0` and the next `input text`
#   FMS_STUB_IDLE      1 = `uiautomator dump` refuses with 'could not get idle state' (S4922)
#   FMS_STUB_INPUT_DEVICES  comma-separated input device names `dumpsys input` lists (S5391)
#   FMS_STUB_KEYBOARD  the keyboard qualifier `am get-config` reports (default qwerty) (S5391)
#
# Exit codes:
#   0  - the call matched the table
#   99 - the call matched nothing; the signature is appended to $FMS_STUB_HOME/stub-misses.txt
#        and the suite fails on it. An unknown call must never answer with silence: a stub that
#        does turns any change in adb.ps1 into a silently green test, which is the defect class
#        this whole suite exists for (S2088 ADR-3).

$ErrorActionPreference = 'Stop'

$home_ = $env:FMS_STUB_HOME
if (-not $home_) { Write-Error 'adb-stub: FMS_STUB_HOME is not set'; exit 99 }

$call = @($args)
$target = if ($call.Count -ge 2 -and $call[0] -eq '-s') { $call[1] } else { '' }
# adb's own device selector is uniform across every call adb.ps1 makes; drop it so the table
# below matches on what the call actually asks for.
if ($call.Count -ge 2 -and $call[0] -eq '-s') { $call = $call[2..($call.Count - 1)] }
$sig = ($call -join ' ')
$dataStoreDir = Join-Path $home_ 'datastore'
if (Test-Path -LiteralPath $dataStoreDir) {
    Add-Content -LiteralPath (Join-Path $home_ 'datastore-calls.txt') -Value $sig
}

function Get-Fixture {
    param([string]$Name)
    Get-Content -LiteralPath (Join-Path $home_ "fixtures/$Name") -Raw -Encoding UTF8
}

$devices = if ($null -ne $env:FMS_STUB_DEVICES) { @($env:FMS_STUB_DEVICES -split ',' | Where-Object { $_ }) }
           else { @('emulator-5554') }
$packages = if ($null -ne $env:FMS_STUB_PACKAGES) { @($env:FMS_STUB_PACKAGES -split ',' | Where-Object { $_ }) }
            else { @('com.sza.fastmediasorter.debug') }
$wmSize = if ($env:FMS_STUB_WM_SIZE) { $env:FMS_STUB_WM_SIZE } else { '1080x2400' }
$radius = if ($env:FMS_STUB_RADIUS) { [int]$env:FMS_STUB_RADIUS } else { 0 }

switch -Regex ($sig) {

    # ---- device enumeration ----
    '^devices$' {
        Write-Output 'List of devices attached'
        foreach ($d in $devices) { Write-Output "$d`tdevice" }
        exit 0
    }

    # ---- getprop ----
    # S3486: the `devices` verb asks for all three in one bounded shell call.
    '^shell getprop ro\.product\.model; getprop ro\.build\.version\.release; getprop ro\.build\.version\.sdk$' {
        if (@("$env:FMS_STUB_HANG" -split ',') -contains $target) { Start-Sleep -Seconds 60 }
        Write-Output 'Pixel 7'; Write-Output '14'; Write-Output '34'; exit 0
    }
    '^shell getprop ro\.product\.model$'          { Write-Output 'Pixel 7'; exit 0 }
    '^shell getprop ro\.serialno$'                {
        Write-Output $(if ($env:FMS_STUB_SERIALNO) { $env:FMS_STUB_SERIALNO } else { 'EMULATOR35X1' })
        exit 0
    }
    # S4304: the emulator console names the running AVD, then OK. A target with no pair stays silent.
    '^emu avd name$' {
        $pair = @("$env:FMS_STUB_AVD_NAMES" -split ',' | Where-Object { $_ -like "$target=*" }) | Select-Object -First 1
        if ($pair) { Write-Output $pair.Substring($target.Length + 1); Write-Output 'OK' }
        exit 0
    }
    '^shell getprop ro\.build\.version\.release$' { Write-Output '14'; exit 0 }
    '^shell getprop ro\.build\.version\.sdk$'     { Write-Output '34'; exit 0 }
    '^shell getprop ro\.build\.characteristics$'  {
        Write-Output $(if ($env:FMS_STUB_WATCH -eq '1') { 'nosdcard,watch' } else { 'emulator' })
        exit 0
    }
    '^shell getprop ro\.product\.cpu\.abilist$'   { Write-Output 'x86_64,arm64-v8a'; exit 0 }
    '^shell getprop ro\.product\.cpu\.abi$'       { Write-Output 'x86_64'; exit 0 }

    # ---- window manager ----
    # S3201: density is stateful so a case can change it and watch the journal put it back. The marker
    # file under FMS_STUB_HOME is the override; `wm density <n>` writes it and `wm density reset` removes it.
    '^shell wm density$' {
        Write-Output 'Physical density: 420'
        $marker = Join-Path $home_ 'wm-density-override.txt'
        if (Test-Path -LiteralPath $marker) { Write-Output "Override density: $((Get-Content -LiteralPath $marker -Raw).Trim())" }
        exit 0
    }
    '^shell wm density reset$' { Remove-Item -LiteralPath (Join-Path $home_ 'wm-density-override.txt') -ErrorAction SilentlyContinue; exit 0 }
    '^shell wm density (?<d>\d+)$' { Set-Content -LiteralPath (Join-Path $home_ 'wm-density-override.txt') -Value $Matches['d']; exit 0 }
    '^shell wm size$'    { Write-Output "Physical size: $wmSize"; exit 0 }

    # ---- dumpsys ----
    '^shell dumpsys activity activities$' {
        Write-Output '  topResumedActivity=ActivityRecord{1a2b3c4 u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity t42}'
        exit 0
    }
    '^shell dumpsys window displays$' {
        if ($radius -gt 0) {
            $c = @(1..4 | ForEach-Object { "RoundedCorner{position=P$_, radius=$radius, center=Point($($radius), $($radius))}" }) -join ', '
            Write-Output "  mRoundedCorners=RoundedCorners{[$c]}"
        } else {
            Write-Output '  mDisplayInfo=DisplayInfo{"Built-in Screen"}'
        }
        exit 0
    }
    '^shell dumpsys window windows$' {
        Write-Output '  mCurrentFocus=Window{abc1234 u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity}'
        exit 0
    }
    '^shell dumpsys window$' {
        Write-Output '  mCurrentFocus=Window{abc1234 u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity}'
        Write-Output '  Window #1 Window{abc1234 u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.ui.main.MainActivity}:'
        Write-Output $(if ($env:FMS_STUB_SECURE -eq '1') { '    fl=00002000' } else { '    fl=81810100' })
        exit 0
    }
    '^shell dumpsys SurfaceFlinger --display-id$' { Write-Output 'Display 4619827259835644672 (HWC display 0)'; exit 0 }
    # The hid-* verbs (S5391) judge attach and detach by the device list of `dumpsys input`: the
    # names in FMS_STUB_INPUT_DEVICES plus every virtual device a `uinput` start below registered.
    '^shell dumpsys input$' {
        Write-Output 'INPUT MANAGER (dumpsys input)'
        Write-Output 'Event Hub State:'
        $names = @("$env:FMS_STUB_INPUT_DEVICES" -split ',' | Where-Object { $_ })
        $names += @(Get-ChildItem -LiteralPath $home_ -Filter 'hid-*.attached' -File -ErrorAction SilentlyContinue |
            ForEach-Object { (Get-Content -LiteralPath $_.FullName -Raw).Trim() })
        $n = 1
        foreach ($name in $names) {
            Write-Output "  Device ${n}: $name"
            $n++
        }
        exit 0
    }
    '^shell am get-config$' {
        $keyboard = if ($env:FMS_STUB_KEYBOARD) { $env:FMS_STUB_KEYBOARD } else { 'qwerty' }
        Write-Output "config: mcc0-mnc0-en-rUS-ldltr-sw411dp-w411dp-h842dp-normal-notlong-notround-lowdr-nowidecg-port-notnight-420dpi-finger-keysexposed-$keyboard-navhidden-nonav-v34"
        exit 0
    }

    # ---- package metadata (S2855) ----
    # The install verb's recording hook reads the version back through dumpsys. The body comes from
    # FMS_STUB_DUMPSYS_PACKAGE verbatim so the case controls versionName and lastUpdateTime; without
    # the variable the call falls through to the passthrough below, exactly as before this hook.
    '^shell dumpsys package \S+$' {
        $body = $env:FMS_STUB_DUMPSYS_PACKAGE
        if ([string]::IsNullOrWhiteSpace($body)) { Write-Output "stub shell: $($call[1..($call.Count - 1)] -join ' ')"; exit 0 }
        Write-Output $body
        exit 0
    }

    # ---- package resolution ----
    '^shell pm list packages (?<p>\S+)$' {
        $wanted = $Matches['p']
        foreach ($p in $packages) { if ($p -eq $wanted) { Write-Output "package:$p" } }
        exit 0
    }
    '^shell pm clear \S+$' { Write-Output 'Success'; exit 0 }

    # ---- app lifecycle ----
    '^shell am start (-a \S+ -c \S+ )?-n \S+$'    { Write-Output 'Starting: Intent { cmp=com.sza.fastmediasorter.debug/.ui.main.MainActivity }'; exit 0 }
    # S3201: the watch test parameters ride on the same start, after the component.
    '^shell am start (-a \S+ -c \S+ )?-n \S+( --es fms_test_geometry (ORIGINAL|STORE))?( --ei fms_test_screen_dp \d+)?$' {
        Write-Output 'Starting: Intent { cmp=com.sza.fastmediasorter.debug/com.sza.fastmediasorter.wear.MainActivity (has extras) }'
        exit 0
    }
    '^shell am force-stop \S+$'  { exit 0 }
    '^logcat -c$'                { exit 0 }
    '^install -r -d .+$'         { Write-Output 'Success'; exit 0 }
    '^uninstall \S+$'            { Write-Output 'Success'; exit 0 }

    # ---- input ----
    # set-text types a '0' probe first; until its next `input text`, a case may serve another tree.
    '^shell input text 0$' { Set-Content -LiteralPath (Join-Path $home_ 'probe-typed.txt') -Value '1'; exit 0 }
    '^shell input text .+$' { Remove-Item -LiteralPath (Join-Path $home_ 'probe-typed.txt') -ErrorAction SilentlyContinue; exit 0 }
    '^shell input (tap|swipe|text|keyevent|keycombination) .+$' { exit 0 }

    # ---- log harvesting ----
    '^logcat -d -v threadtime -t \d+$' { Write-Output (Get-Fixture 'logcat_threadtime.txt').TrimEnd(); exit 0 }
    '^shell pidof \S+$'                { Write-Output '4711'; exit 0 }
    '^shell ps -A -o PID,NAME$'        { Write-Output (Get-Fixture 'ps_a.txt').TrimEnd(); exit 0 }

    # ---- ui tree / screenshot plumbing ----
    '^exec-out uiautomator dump /dev/tty$' {
        if ($env:FMS_STUB_IDLE -eq '1') { Write-Output 'ERROR: could not get idle state.'; exit 0 }
        $tree = $env:FMS_STUB_TREE
        if ($env:FMS_STUB_TREE_PROBED -and (Test-Path -LiteralPath (Join-Path $home_ 'probe-typed.txt'))) { $tree = $env:FMS_STUB_TREE_PROBED }
        if (-not $tree) { Add-Content -LiteralPath (Join-Path $home_ 'stub-misses.txt') -Value "exec-out tree with no FMS_STUB_TREE: $sig"; exit 99 }
        $content = Get-Content -LiteralPath $tree -Raw -Encoding UTF8
        Write-Output "$content`nUI hierchary dumped to: /dev/tty"
        exit 0
    }
    '^shell rm -f \S+$'                   { exit 0 }
    '^shell uiautomator dump \S+$'        { Write-Output 'UI hierchary dumped to: /sdcard/_fms_tree.xml'; exit 0 }
    '^shell screencap -p( -d \d+)? \S+$'  { exit 0 }
    '^shell stat -c %s /sdcard/_fms_shot\.png$' { Write-Output '48211'; exit 0 }

    # ---- system settings (font-scale) ----
    # FMS_STUB_FONT_SCALE lets a case choose between an untouched device, which answers 'null', and
    # one that already carries a value.
    '^shell settings get system font_scale$' {
        $v = $env:FMS_STUB_FONT_SCALE
        if ([string]::IsNullOrWhiteSpace($v)) { $v = 'null' }
        Write-Output $v; exit 0
    }
    '^shell settings put system font_scale \S+$' { exit 0 }
    '^shell settings delete system font_scale$' { exit 0 }

    # ---- system rotation settings (S5321) ----
    '^shell settings get system (?<k>accelerometer_rotation|user_rotation)$' {
        $marker = Join-Path $home_ "system-$($Matches['k']).txt"
        if (Test-Path -LiteralPath $marker) { Write-Output (Get-Content -LiteralPath $marker -Raw).Trim() } else { Write-Output '1' }
        exit 0
    }
    '^shell settings put system (?<k>accelerometer_rotation|user_rotation) (?<v>\S+)$' { Set-Content -LiteralPath (Join-Path $home_ "system-$($Matches['k']).txt") -Value $Matches['v']; exit 0 }
    '^shell settings delete system (?<k>accelerometer_rotation|user_rotation)$' { Remove-Item -LiteralPath (Join-Path $home_ "system-$($Matches['k']).txt") -ErrorAction SilentlyContinue; exit 0 }

    # ---- animation scales (S4922) ----
    # Stateful like `wm density`, so a case can write 0 and watch the journal put the original back.
    '^shell settings get global (?<k>\w+_scale)$' {
        $marker = Join-Path $home_ "global-$($Matches['k']).txt"
        if (Test-Path -LiteralPath $marker) { Write-Output (Get-Content -LiteralPath $marker -Raw).Trim() } else { Write-Output '1.0' }
        exit 0
    }
    '^shell settings put global (?<k>\w+_scale) (?<v>\S+)$' { Set-Content -LiteralPath (Join-Path $home_ "global-$($Matches['k']).txt") -Value $Matches['v']; exit 0 }
    '^shell settings delete global (?<k>\w+_scale)$' { Remove-Item -LiteralPath (Join-Path $home_ "global-$($Matches['k']).txt") -ErrorAction SilentlyContinue; exit 0 }

    # ---- run-as DataStore (S3201 state journal) ----
    '^shell run-as \S+ ls files/datastore$' {
        if (Test-Path -LiteralPath $dataStoreDir) { Get-ChildItem -LiteralPath $dataStoreDir -File | ForEach-Object Name }
        else { Write-Output 'wear_settings.preferences_pb' }
        exit 0
    }
    '^shell run-as \S+ base64 files/datastore/(?<name>[\w.\-]+)$' {
        if (Test-Path -LiteralPath $dataStoreDir) {
            Write-Output ([Convert]::ToBase64String([System.IO.File]::ReadAllBytes((Join-Path $dataStoreDir $Matches['name']))))
        } else { Write-Output 'AAECAwQ=' }
        exit 0
    }
    '^shell run-as \S+ cp /data/local/tmp/(?<tmp>fms_state_[\w.\-]+) files/datastore/(?<name>[\w.\-]+)$' {
        Copy-Item -LiteralPath (Join-Path $home_ $Matches['tmp']) -Destination (Join-Path $dataStoreDir $Matches['name']) -Force
        exit 0
    }
    '^shell run-as \S+ rm -f files/datastore/(?<name>[\w.\-]+)$' {
        Remove-Item -LiteralPath (Join-Path $dataStoreDir $Matches['name']) -ErrorAction SilentlyContinue
        exit 0
    }
    '^shell rm -f /data/local/tmp/(?<tmp>fms_state_[\w.\-]+)$' {
        Remove-Item -LiteralPath (Join-Path $home_ $Matches['tmp']) -ErrorAction SilentlyContinue
        exit 0
    }

    # ---- run-as (prefs) ----
    '^shell run-as \S+ base64 .+settings\.preferences_pb$' { Write-Output 'c2V0dGluZ3MtcHJlZnMtZml4dHVyZQ=='; exit 0 }

    # ---- pull / push ----
    '^shell ls -1pt .+$' {
        Write-Output 'newest.png'
        Write-Output 'older.png'
        exit 0
    }
    "^shell stat -c '%F\|%s' .+$" { Write-Output 'regular file|48211'; exit 0 }
    '^pull \S+ .+$' {
        # The destination is everything after the remote path: adb.ps1 hands a single local path,
        # which may contain spaces once -OutDir points at a temp directory.
        $remote = $call[1]
        $local  = ($call[2..($call.Count - 1)] -join ' ')
        switch -Regex ($remote) {
            '_fms_tree\.xml$' {
                $tree = $env:FMS_STUB_TREE
                if ($env:FMS_STUB_TREE_PROBED -and (Test-Path -LiteralPath (Join-Path $home_ 'probe-typed.txt'))) { $tree = $env:FMS_STUB_TREE_PROBED }
                if (-not $tree) { Add-Content -LiteralPath (Join-Path $home_ 'stub-misses.txt') -Value "pull tree with no FMS_STUB_TREE: $sig"; exit 99 }
                Copy-Item -LiteralPath $tree -Destination $local -Force
            }
            '_fms_shot\.png$' {
                # A PNG signature and nothing else: `shot` only ever asks whether the file exists.
                [System.IO.File]::WriteAllBytes($local, [byte[]]@(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            }
            default { Set-Content -LiteralPath $local -Value 'pulled fixture' -Encoding UTF8 }
        }
        Write-Output "1 file pulled, 0 skipped."
        exit 0
    }
    # ---- virtual input devices (S5391) ----
    # A device-side state machine in files under FMS_STUB_HOME: the pushed descriptor is the feed,
    # the `uinput` start registers the descriptor's name, an appended key press is counted, and
    # `pkill` unregisters the device again.
    '^push \S+ /data/local/tmp/fms-hid-(?<kind>\w+)\.feed$' {
        Copy-Item -LiteralPath $call[1] -Destination (Join-Path $home_ "hid-$($Matches['kind']).feed") -Force
        Write-Output '1 file pushed, 0 skipped.'; exit 0
    }
    '^shell nohup sh -c .*fms-hid-(?<kind>\w+)\.feed \| uinput -.*$' {
        $feed = Join-Path $home_ "hid-$($Matches['kind']).feed"
        $name = (Get-Content -LiteralPath $feed -Raw | ConvertFrom-Json).name
        Set-Content -LiteralPath (Join-Path $home_ "hid-$($Matches['kind']).attached") -Value $name -Encoding UTF8
        exit 0
    }
    '^shell echo .*fms-hid-(?<kind>\w+)\.feed$' {
        Add-Content -LiteralPath (Join-Path $home_ "hid-$($Matches['kind']).presses") -Value 'press' -Encoding UTF8
        exit 0
    }
    '^shell pkill -f .*fms-hid-(?<kind>\w+)\[\.\]feed.*$' {
        Remove-Item -LiteralPath (Join-Path $home_ "hid-$($Matches['kind']).attached") -ErrorAction SilentlyContinue
        exit 0
    }

    '^push .+$' {
        if ((Test-Path -LiteralPath $dataStoreDir) -and $call[-1] -match '^/data/local/tmp/(?<tmp>fms_state_[\w.\-]+)$') {
            Copy-Item -LiteralPath $call[1] -Destination (Join-Path $home_ $Matches['tmp']) -Force
        }
        Write-Output '1 file pushed, 0 skipped.'; exit 0
    }

    # ---- passthrough shell (the `shell` verb) ----
    '^shell .+$' { Write-Output "stub shell: $($call[1..($call.Count - 1)] -join ' ')"; exit 0 }
}

Add-Content -LiteralPath (Join-Path $home_ 'stub-misses.txt') -Value $sig
Write-Error "adb-stub: no table entry for '$sig'"
exit 99
